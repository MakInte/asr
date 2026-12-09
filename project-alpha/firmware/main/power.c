/* Battery status from the AXP2101 power chip, and the PCF85063 real-time clock that keeps
 * the time while the recorder is off or away from Wi-Fi.
 *
 * Register layouts follow Waveshare's XPowersLib and SensorLib examples for this board.
 */
#include <string.h>

#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include <sys/time.h>
#include <time.h>

#include "bsp/esp-bsp.h"
#include "driver/i2c_master.h"
#include "esp_log.h"

#include "app.h"

static const char *TAG = "power";

#define AXP2101_ADDR 0x34
#define AXP_STATUS1 0x00        /* bit 5: USB power present, bit 3: battery connected */
#define AXP_STATUS2 0x01        /* bits 7-5: 1 = charging, 2 = discharging, 0 = idle */
#define AXP_COMMON_CFG 0x10     /* bit 0: write 1 to switch the board off */
#define AXP_PWRKEY_LEVEL 0x27   /* bits 3-2: hold time to switch off; bits 1-0: press to switch on */
#define AXP_GAUGE_CTRL 0x18     /* bit 3: fuel gauge on */
#define AXP_ADC_CTRL 0x30       /* bit 0: battery voltage measurement on */
#define AXP_BATT_MV_H 0x34      /* battery voltage, 13 bits in mV */
#define AXP_BATT_PERCENT 0xA4

#define PCF85063_ADDR 0x51
#define RTC_SECONDS 0x04        /* seconds..years, BCD; bit 7 of seconds = clock was stopped */

static i2c_master_dev_handle_t s_axp, s_rtc;

static bool read_regs(i2c_master_dev_handle_t dev, uint8_t reg, uint8_t *out, size_t len)
{
    return dev && i2c_master_transmit_receive(dev, &reg, 1, out, len, 100) == ESP_OK;
}

static bool write_regs(i2c_master_dev_handle_t dev, uint8_t reg, const uint8_t *data, size_t len)
{
    uint8_t buf[8];
    if (!dev || len + 1 > sizeof(buf)) {
        return false;
    }
    buf[0] = reg;
    memcpy(buf + 1, data, len);
    return i2c_master_transmit(dev, buf, len + 1, 100) == ESP_OK;
}

static void set_bit(i2c_master_dev_handle_t dev, uint8_t reg, int bit)
{
    uint8_t v;
    if (read_regs(dev, reg, &v, 1) && !(v & (1 << bit))) {
        v |= 1 << bit;
        write_regs(dev, reg, &v, 1);
    }
}

static i2c_master_dev_handle_t add_device(uint16_t addr)
{
    i2c_device_config_t cfg = {
        .dev_addr_length = I2C_ADDR_BIT_LEN_7,
        .device_address = addr,
        .scl_speed_hz = 400000,
    };
    i2c_master_dev_handle_t dev = NULL;
    if (i2c_master_bus_add_device(bsp_i2c_get_handle(), &cfg, &dev) != ESP_OK) {
        ESP_LOGW(TAG, "I2C device 0x%02x not available", addr);
    }
    return dev;
}

/* ---- battery ------------------------------------------------------------------------- */

void power_update(void)
{
    uint8_t s1, s2, pct, mv[2];
    if (!read_regs(s_axp, AXP_STATUS1, &s1, 1) || !read_regs(s_axp, AXP_STATUS2, &s2, 1)) {
        return;
    }
    bool battery = s1 & (1 << 3);
    atomic_store(&g_app.usb_power, (s1 & (1 << 5)) != 0);
    atomic_store(&g_app.charging, battery && (s2 >> 5) == 1);
    if (battery && read_regs(s_axp, AXP_BATT_PERCENT, &pct, 1) && read_regs(s_axp, AXP_BATT_MV_H, mv, 2)) {
        atomic_store(&g_app.battery_pct, pct > 100 ? 100 : pct);
        atomic_store(&g_app.battery_mv, ((mv[0] & 0x1F) << 8) | mv[1]);
    } else {
        atomic_store(&g_app.battery_pct, -1);
        atomic_store(&g_app.battery_mv, 0);
    }
}

/* ---- real-time clock ----------------------------------------------------------------- */

static uint8_t bcd(int v) { return (uint8_t)(((v / 10) << 4) | (v % 10)); }
static int dec(uint8_t v) { return (v >> 4) * 10 + (v & 0x0F); }

/* Seconds since 1970 for a UTC date (no time zone involved). */
static time_t utc_seconds(int y, int mo, int d, int h, int mi, int s)
{
    y -= mo <= 2;
    int era = y / 400, yoe = y - era * 400;
    int doy = (153 * (mo + (mo > 2 ? -3 : 9)) + 2) / 5 + d - 1;
    int doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    long days = era * 146097L + doe - 719468;
    return (time_t)days * 86400 + h * 3600 + mi * 60 + s;
}

/* Set the system clock from the RTC (which keeps UTC). False if the RTC has no valid time. */
static bool rtc_load(void)
{
    uint8_t r[7];
    if (!read_regs(s_rtc, RTC_SECONDS, r, sizeof(r)) || (r[0] & 0x80)) {
        return false;  /* not readable, or it lost power and stopped */
    }
    int year = 2000 + dec(r[6]);
    if (year < 2025) {
        return false;
    }
    struct timeval tv = {.tv_sec = utc_seconds(year, dec(r[5] & 0x1F), dec(r[3] & 0x3F),
                                               dec(r[2] & 0x3F), dec(r[1] & 0x7F), dec(r[0] & 0x7F))};
    settimeofday(&tv, NULL);
    return true;
}

void rtc_save(void)
{
    time_t now = time(NULL);
    struct tm t;
    gmtime_r(&now, &t);
    if (t.tm_year + 1900 < 2025) {
        return;
    }
    uint8_t r[7] = {bcd(t.tm_sec), bcd(t.tm_min), bcd(t.tm_hour), bcd(t.tm_mday),
                    (uint8_t)t.tm_wday, bcd(t.tm_mon + 1), bcd(t.tm_year % 100)};
    if (write_regs(s_rtc, RTC_SECONDS, r, sizeof(r))) {
        ESP_LOGI(TAG, "Clock chip set from internet time");
    }
}

/* Charge current and full voltage to suit the fitted battery, instead of the chip's defaults. */
static void set_charging(void)
{
    int ma = CONFIG_VREC_CHARGE_MA;
    uint8_t cur = ma <= 200 ? ma / 25 : 8 + (ma - 200) / 100;
    int mv = CONFIG_VREC_CHARGE_FULL_MV;
    uint8_t full = mv >= 4400 ? 5 : mv >= 4350 ? 4 : mv >= 4200 ? 3 : mv >= 4100 ? 2 : 1;
    uint8_t r;
    if (read_regs(s_axp, 0x62, &r, 1)) {
        r = (r & ~0x1F) | cur;
        write_regs(s_axp, 0x62, &r, 1);
    }
    if (read_regs(s_axp, 0x64, &r, 1)) {
        r = (r & ~0x07) | full;
        write_regs(s_axp, 0x64, &r, 1);
    }
}

void power_init(void)
{
    s_axp = add_device(AXP2101_ADDR);
    s_rtc = add_device(PCF85063_ADDR);
    set_bit(s_axp, AXP_GAUGE_CTRL, 3);
    set_bit(s_axp, AXP_ADC_CTRL, 0);
    set_charging();
    power_update();
    uint8_t key;
    if (read_regs(s_axp, AXP_PWRKEY_LEVEL, &key, 1)) {
        static const int off_s[] = {4, 6, 8, 10};
        ESP_LOGI(TAG, "PWR button: hold %d s to switch off", off_s[(key >> 2) & 3]);
    }
    if (rtc_load()) {
        char buf[40];
        time_t now = time(NULL);
        struct tm t;
        localtime_r(&now, &t);
        strftime(buf, sizeof(buf), "%d %b %Y %H:%M:%S %Z", &t);
        ESP_LOGI(TAG, "Clock set from clock chip: %s", buf);
    } else {
        ESP_LOGW(TAG, "Clock chip has no valid time yet; waiting for Wi-Fi");
    }
}

void power_off(void)
{
    rtc_save();
    ESP_LOGI(TAG, "Switching off. Press PWR to switch on again.");
    vTaskDelay(pdMS_TO_TICKS(100));  /* let the log line out */
    set_bit(s_axp, AXP_COMMON_CFG, 0);
    vTaskDelay(pdMS_TO_TICKS(2000));
    ESP_LOGW(TAG, "Still on: the power chip didn't switch off");
}

/* Charger and fuel-gauge settings, for checking them against the battery fitted. */
void power_report(void)
{
    uint8_t r[4] = {0}, s1 = 0, s2 = 0, pct = 0, mv[2] = {0}, gauge = 0;
    read_regs(s_axp, 0x61, r, 4);  /* precharge, charge current, end current, charge voltage */
    read_regs(s_axp, AXP_STATUS1, &s1, 1);
    read_regs(s_axp, AXP_STATUS2, &s2, 1);
    read_regs(s_axp, AXP_BATT_PERCENT, &pct, 1);
    read_regs(s_axp, AXP_BATT_MV_H, mv, 2);
    read_regs(s_axp, AXP_GAUGE_CTRL, &gauge, 1);
    int code = r[1] & 0x1F;
    int charge_ma = code <= 8 ? code * 25 : 200 + (code - 8) * 100;
    static const char *const cv[] = {"?", "4.00", "4.10", "4.20", "4.35", "4.40", "?", "?"};
    static const char *const state[] = {"trickle", "precharge", "constant current", "constant voltage",
                                        "done", "not charging", "?", "?"};
    ESP_LOGI(TAG, "BATTERY %d%% %d mV, %s, %s", pct, ((mv[0] & 0x1F) << 8) | mv[1],
             (s1 & (1 << 3)) ? "battery connected" : "NO BATTERY", state[s2 & 7]);
    ESP_LOGI(TAG, "BATTERY charge current %d mA, precharge %d mA, stops below %d mA, full at %s V, gauge %s",
             charge_ma, (r[0] & 0x0F) * 25, (r[2] & 0x0F) * 25, cv[r[3] & 7], (gauge & (1 << 3)) ? "on" : "off");
    ESP_LOGI(TAG, "BATTERY raw 0x61-0x64: %02x %02x %02x %02x", r[0], r[1], r[2], r[3]);
}
