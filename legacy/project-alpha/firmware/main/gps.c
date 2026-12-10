/* GPS: the Quectel LC76G on the ESP32-S3-Touch-AMOLED-1.75-G.
 *
 * The LC76G sits on the shared I2C bus (GPIO14/15) and is read with Quectel's I2C protocol
 * (as in Waveshare's 09_LC76G_I2C example):
 *   1. write {0x08,0x00,0x51,0xAA, 0x04,0,0,0} to 0x50, read 4 bytes from 0x54:
 *      the number of NMEA bytes waiting (little-endian)
 *   2. write {0x00,0x20,0x51,0xAA, <that length>} to 0x50, read that many bytes from 0x54
 * The NMEA sentences are decoded here (RMC: time, date, position; GGA: fix quality,
 * satellites used, accuracy, altitude; GSV: satellites in view and signal strength).
 *
 * Every SET_GPS_LOG seconds (default 60, 1 = continuous) one line goes to
 * /sdcard/alpha/gps/GPS-YYYYMMDD-ZONE.csv (local date and zone, e.g. GPS-20261206-MST.csv), whether or not a recording is running and whether
 * or not there is a fix, so the log also shows when and why there wasn't one.
 * The clock is set from GPS time whenever there is a fix, so file names are right even
 * without Wi-Fi.
 */
#include <math.h>
#include <dirent.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <time.h>

#include "bsp/esp-bsp.h"
#include "driver/i2c_master.h"
#include "esp_io_expander.h"
#include "esp_log.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "freertos/task.h"

#include "app.h"

static const char *TAG = "gps";

#define GPS_ADDR_W 0x50
#define GPS_ADDR_R 0x54
#define STEP_MS 50         /* pause between the steps of one read */
#define MAX_READ 2048
#define GSV_STALE_MS 5000  /* satellites-in-view counts older than this are dropped */

static i2c_master_dev_handle_t s_w, s_r;
static SemaphoreHandle_t s_lock;
static gps_info_t s_info;          /* guarded by s_lock */
static char s_line[128];
static size_t s_line_len;
static char s_last_raw[3][100];    /* last few sentences, for the `gps raw` command */
static int s_raw_next;

/* Satellites in view per constellation (GP, GL, GA, GB/BD, GQ), from GSV. */
static struct { char talker[3]; int count; int best_snr; int64_t at_ms; } s_view[6];

static int64_t now_ms(void) { return esp_log_timestamp(); }

/* ---- NMEA ---------------------------------------------------------------------------- */

static bool checksum_ok(const char *s)
{
    const char *star = strchr(s, '*');
    if (s[0] != '$' || !star || strlen(star) < 3) {
        return false;
    }
    uint8_t sum = 0;
    for (const char *p = s + 1; p < star; p++) {
        sum ^= (uint8_t)*p;
    }
    return sum == (uint8_t)strtol(star + 1, NULL, 16);
}

/* Split a sentence into comma fields (in place); returns the count. */
static int split(char *s, char **f, int max)
{
    char *star = strchr(s, '*');
    if (star) {
        *star = '\0';
    }
    int n = 0;
    f[n++] = s;
    for (char *p = s; *p && n < max; p++) {
        if (*p == ',') {
            *p = '\0';
            f[n++] = p + 1;
        }
    }
    return n;
}

/* "1258.4567","N" -> 12.974278 degrees */
static double degrees(const char *v, const char *hemi)
{
    if (!v[0]) {
        return NAN;
    }
    double raw = atof(v);
    int deg = (int)(raw / 100);
    double d = deg + (raw - deg * 100) / 60.0;
    return (hemi[0] == 'S' || hemi[0] == 'W') ? -d : d;
}

static void set_clock_from_gps(const char *hhmmss, const char *ddmmyy)
{
    if (strlen(hhmmss) < 6 || strlen(ddmmyy) < 6) {
        return;
    }
    struct tm t = {0};
    t.tm_hour = (hhmmss[0] - '0') * 10 + hhmmss[1] - '0';
    t.tm_min = (hhmmss[2] - '0') * 10 + hhmmss[3] - '0';
    t.tm_sec = (hhmmss[4] - '0') * 10 + hhmmss[5] - '0';
    t.tm_mday = (ddmmyy[0] - '0') * 10 + ddmmyy[1] - '0';
    t.tm_mon = (ddmmyy[2] - '0') * 10 + ddmmyy[3] - '0' - 1;
    t.tm_year = 100 + (ddmmyy[4] - '0') * 10 + ddmmyy[5] - '0';
    /* UTC -> seconds since 1970 without touching the TZ setting. */
    int y = t.tm_year + 1900, mo = t.tm_mon + 1;
    y -= mo <= 2;
    int era = y / 400, yoe = y - era * 400;
    int doy = (153 * (mo + (mo > 2 ? -3 : 9)) + 2) / 5 + t.tm_mday - 1;
    long days = era * 146097L + yoe * 365 + yoe / 4 - yoe / 100 + doy - 719468;
    time_t gps = (time_t)days * 86400 + t.tm_hour * 3600 + t.tm_min * 60 + t.tm_sec;

    /* NMEA is read up to a couple of seconds after it was produced, and internet time is
     * more exact when there is Wi-Fi, so GPS only corrects a clock that is clearly wrong. */
    time_t now = time(NULL);
    if (llabs((long long)(gps - now)) >= 5) {
        struct timeval tv = {.tv_sec = gps};
        settimeofday(&tv, NULL);
        rtc_save();
        ESP_LOGI(TAG, "Clock set from GPS");
    }
}

static void on_sentence(char *s)
{
    strlcpy(s_last_raw[s_raw_next], s, sizeof(s_last_raw[0]));
    s_raw_next = (s_raw_next + 1) % 3;
    if (!checksum_ok(s)) {
        return;
    }
    char *f[24];
    int n = split(s, f, 24);
    const char *type = f[0] + 3;  /* "$GNRMC" -> "RMC" */
    if (strlen(f[0]) != 6) {
        return;
    }

    xSemaphoreTake(s_lock, portMAX_DELAY);
    if (strcmp(type, "RMC") == 0 && n >= 10) {
        bool valid = f[2][0] == 'A';
        s_info.fix = valid;
        if (valid) {
            s_info.lat = degrees(f[3], f[4]);
            s_info.lon = degrees(f[5], f[6]);
            s_info.speed_kmh = f[7][0] ? atof(f[7]) * 1.852 : 0;
            s_info.fix_ms = now_ms();
            if (!s_info.first_fix_s) {
                s_info.first_fix_s = (int)(now_ms() / 1000);
            }
        }
        strlcpy(s_info.utc, f[1], sizeof(s_info.utc));
        s_info.sentences++;
        xSemaphoreGive(s_lock);
        if (valid) {
            set_clock_from_gps(f[1], f[9]);
        }
        return;
    }
    if (strcmp(type, "GGA") == 0 && n >= 10) {
        s_info.quality = atoi(f[6]);
        s_info.sats_used = atoi(f[7]);
        s_info.hdop = f[8][0] ? atof(f[8]) : 0;
        s_info.alt_m = f[9][0] ? atof(f[9]) : NAN;
    } else if (strcmp(type, "GSV") == 0 && n >= 4) {
        char talker[3] = {f[0][1], f[0][2], 0};
        int slot = -1;
        for (int i = 0; i < 6; i++) {
            if (strcmp(s_view[i].talker, talker) == 0 || (slot < 0 && !s_view[i].talker[0])) {
                slot = i;
                if (strcmp(s_view[i].talker, talker) == 0) {
                    break;
                }
            }
        }
        if (slot >= 0) {
            if (atoi(f[2]) == 1) {  /* first message of a GSV group: start counting afresh */
                s_view[slot].best_snr = 0;
            }
            strlcpy(s_view[slot].talker, talker, 3);
            s_view[slot].count = atoi(f[3]);
            s_view[slot].at_ms = now_ms();
            for (int i = 7; i < n; i += 4) {  /* SNR is every 4th field from 7 */
                int snr = f[i][0] ? atoi(f[i]) : 0;
                if (snr > s_view[slot].best_snr) {
                    s_view[slot].best_snr = snr;
                }
            }
        }
        int total = 0, best = 0;
        for (int i = 0; i < 6; i++) {
            if (s_view[i].talker[0] && now_ms() - s_view[i].at_ms < GSV_STALE_MS) {
                total += s_view[i].count;
                best = s_view[i].best_snr > best ? s_view[i].best_snr : best;
            }
        }
        s_info.sats_view = total;
        s_info.best_snr = best;
    }
    xSemaphoreGive(s_lock);
}

static void feed(const uint8_t *data, size_t len)
{
    for (size_t i = 0; i < len; i++) {
        char c = (char)data[i];
        if (c == '$') {
            s_line_len = 0;
        }
        if (c == '\r' || c == '\n') {
            if (s_line_len > 6) {
                s_line[s_line_len] = '\0';
                on_sentence(s_line);
            }
            s_line_len = 0;
        } else if (s_line_len < sizeof(s_line) - 1 && c >= 0x20 && c < 0x7F) {
            s_line[s_line_len++] = c;
        }
    }
}

/* ---- I2C ----------------------------------------------------------------------------- */

static i2c_master_dev_handle_t add(uint16_t addr)
{
    i2c_device_config_t cfg = {
        .dev_addr_length = I2C_ADDR_BIT_LEN_7,
        .device_address = addr,
        .scl_speed_hz = 100000,
    };
    i2c_master_dev_handle_t dev = NULL;
    i2c_master_bus_add_device(bsp_i2c_get_handle(), &cfg, &dev);
    return dev;
}

/* Reads whatever NMEA the module has waiting. Returns bytes read, or -1 if it didn't answer. */
static int read_once(uint8_t *buf, size_t size)
{
    static const uint8_t ask_len[8] = {0x08, 0x00, 0x51, 0xAA, 0x04, 0x00, 0x00, 0x00};
    uint8_t len_bytes[4];
    if (i2c_master_transmit(s_w, ask_len, sizeof(ask_len), 200) != ESP_OK) {
        return -1;
    }
    vTaskDelay(pdMS_TO_TICKS(STEP_MS));
    if (i2c_master_receive(s_r, len_bytes, 4, 200) != ESP_OK) {
        return -1;
    }
    memcpy(s_info.last_len, len_bytes, 4);
    uint32_t len = len_bytes[0] | len_bytes[1] << 8 | len_bytes[2] << 16 | (uint32_t)len_bytes[3] << 24;
    if (len == 0) {
        return 0;
    }
    if (len > size) {
        len = size;  /* the rest is fetched next time */
    }
    uint8_t ask_data[8] = {0x00, 0x20, 0x51, 0xAA, len & 0xFF, (len >> 8) & 0xFF, 0, 0};
    vTaskDelay(pdMS_TO_TICKS(STEP_MS));
    if (i2c_master_transmit(s_w, ask_data, sizeof(ask_data), 200) != ESP_OK) {
        return -1;
    }
    vTaskDelay(pdMS_TO_TICKS(STEP_MS));
    if (i2c_master_receive(s_r, buf, len, 1000) != ESP_OK) {
        return -1;
    }
    return (int)len;
}

/* The LC76G's reset line is on the I/O expander (EXIO7). The expander starts with the pin as
 * an input, which leaves the module held in reset: it acknowledges on I2C but never has any
 * NMEA waiting. Pulsing the line low then driving it high starts it (tested on the board). */
static void kick_reset(int attempt)
{
    esp_io_expander_handle_t io = bsp_io_expander_init();
    if (!io) {
        return;
    }
    esp_io_expander_set_dir(io, IO_EXPANDER_PIN_NUM_7, IO_EXPANDER_OUTPUT);
    ESP_LOGI(TAG, "%s the GPS (reset line pulsed)", attempt ? "Restarting" : "Starting");
    esp_io_expander_set_level(io, IO_EXPANDER_PIN_NUM_7, 0);
    vTaskDelay(pdMS_TO_TICKS(100));
    esp_io_expander_set_level(io, IO_EXPANDER_PIN_NUM_7, 1);
    vTaskDelay(pdMS_TO_TICKS(1500));
}

/* ---- log ----------------------------------------------------------------------------- */

static void log_line(void)
{
    if (!atomic_load(&g_app.sd_ok)) {
        return;
    }
    time_t now = time(NULL);
    struct tm local;
    localtime_r(&now, &local);
    if (local.tm_year + 1900 < 2025) {
        return;  /* no clock yet: a line without a time is useless */
    }
    gps_info_t g;
    gps_get(&g);
    char path[64], when[32], utc[24];
    mkdir(GPS_DIR, 0775);
    char stamp[24], zone[8];
    strftime(path, sizeof(path), GPS_DIR "/" GPS_LOG_NAME, &local);
    strftime(stamp, sizeof(stamp), "%Y-%m-%dT%H:%M:%S", &local);
    strftime(zone, sizeof(zone), "%z", &local);  /* "-0700" in winter, "-0600" in summer */
    snprintf(when, sizeof(when), "%s%.3s:%.2s", stamp, zone, zone + 3);
    struct tm u;
    gmtime_r(&now, &u);
    strftime(utc, sizeof(utc), "%Y-%m-%dT%H:%M:%SZ", &u);

    struct stat st;
    bool fresh = stat(path, &st) != 0;
    FILE *f = fopen(path, "a");
    if (!f) {
        return;
    }
    if (fresh) {
        fputs("time_local,time_utc,fix,latitude,longitude,altitude_m,accuracy_hdop,sats_used,"
              "sats_in_view,best_signal_db,speed_kmh,fix_age_s,recording\n", f);
    }
    int age = g.fix_ms ? (int)((now_ms() - g.fix_ms) / 1000) : -1;
    if (g.fix && age <= 5) {
        fprintf(f, "%s,%s,1,%.7f,%.7f,%.1f,%.2f,%d,%d,%d,%.1f,%d,%d\n", when, utc, g.lat, g.lon,
                isnan(g.alt_m) ? 0.0 : g.alt_m, g.hdop, g.sats_used, g.sats_view, g.best_snr,
                g.speed_kmh, age, atomic_load(&g_app.recording));
    } else if (g.fix_ms) {  /* no fix now: keep the last known position, with its age */
        fprintf(f, "%s,%s,0,%.7f,%.7f,,,%d,%d,%d,,%d,%d\n", when, utc, g.lat, g.lon, g.sats_used,
                g.sats_view, g.best_snr, age, atomic_load(&g_app.recording));
    } else {
        fprintf(f, "%s,%s,0,,,,,%d,%d,%d,,,%d\n", when, utc, g.sats_used, g.sats_view, g.best_snr,
                atomic_load(&g_app.recording));
    }
    fclose(f);
}

/* ---- task and API -------------------------------------------------------------------- */

static void gps_task(void *arg)
{
    uint8_t *buf = malloc(MAX_READ);
    int silent = 0, attempts = 0;
    int64_t last_log = 0, last_data = now_ms();
    kick_reset(0);
    for (;;) {
        int got = read_once(buf, MAX_READ);
        xSemaphoreTake(s_lock, portMAX_DELAY);
        if (got < 0) {
            s_info.i2c_errors++;
        } else if (got == 0) {
            s_info.empty_reads++;
            s_info.module_ok = true;  /* it answers; nothing waiting yet */
        }
        xSemaphoreGive(s_lock);
        if (got > 0) {
            feed(buf, got);
            silent = 0;
            last_data = now_ms();
            xSemaphoreTake(s_lock, portMAX_DELAY);
            s_info.module_ok = true;
            s_info.bytes += got;
            xSemaphoreGive(s_lock);
        } else if (got < 0) {
            silent++;
        }
        /* The module sends NMEA every second; if nothing has come for 30 s, restart it
         * (at most every 30 s, a few times, then once every 10 minutes). */
        if (now_ms() - last_data > (attempts < 5 ? 30000 : 600000)) {
            kick_reset(++attempts);
            last_data = now_ms();
        }
        if (got < 0 && silent > 5) {
            xSemaphoreTake(s_lock, portMAX_DELAY);
            s_info.module_ok = false;
            xSemaphoreGive(s_lock);
        }

        int every = setting_get(SET_GPS_LOG);
        if (every > 0 && now_ms() - last_log >= every * 1000LL) {
            last_log = now_ms();
            log_line();
        }
        vTaskDelay(pdMS_TO_TICKS(got > 0 && got >= MAX_READ ? 50 : 1000));
    }
}

void gps_get(gps_info_t *out)
{
    xSemaphoreTake(s_lock, portMAX_DELAY);
    *out = s_info;
    xSemaphoreGive(s_lock);
}

void gps_report(bool raw)
{
    gps_info_t g;
    gps_get(&g);
    int age = g.fix_ms ? (int)((now_ms() - g.fix_ms) / 1000) : -1;
    ESP_LOGI(TAG, "GPS module=%s bytes=%lu sentences=%lu utc=%s", g.module_ok ? "answering" : "NOT ANSWERING",
             (unsigned long)g.bytes, (unsigned long)g.sentences, g.utc[0] ? g.utc : "-");
    ESP_LOGI(TAG, "GPS i2c_errors=%lu empty_reads=%lu last_length_bytes=%02x %02x %02x %02x",
             (unsigned long)g.i2c_errors, (unsigned long)g.empty_reads, g.last_len[0], g.last_len[1],
             g.last_len[2], g.last_len[3]);
    ESP_LOGI(TAG, "GPS fix=%s quality=%d sats_used=%d sats_in_view=%d best_signal=%d dB hdop=%.2f",
             g.fix ? "yes" : "no", g.quality, g.sats_used, g.sats_view, g.best_snr, g.hdop);
    if (g.fix_ms) {
        ESP_LOGI(TAG, "GPS position %.7f, %.7f alt %.1f m (%d s old) first fix %d s after start",
                 g.lat, g.lon, isnan(g.alt_m) ? 0.0 : g.alt_m, age, g.first_fix_s);
    } else {
        ESP_LOGI(TAG, "GPS position: none yet");
    }
    time_t now = time(NULL);
    struct tm local;
    localtime_r(&now, &local);
    char path[64], line[200] = "", last[200] = "";
    strftime(path, sizeof(path), GPS_DIR "/" GPS_LOG_NAME, &local);
    FILE *f = fopen(path, "r");
    int lines = 0;
    if (f) {
        while (fgets(line, sizeof(line), f)) {
            lines++;
            strlcpy(last, line, sizeof(last));
        }
        fclose(f);
        last[strcspn(last, "\n")] = '\0';
        ESP_LOGI(TAG, "GPS log %s: %d lines, every %d s; last: %s", path, lines - 1, setting_get(SET_GPS_LOG), last);
    } else {
        ESP_LOGI(TAG, "GPS log %s: not written yet", path);
    }
    if (raw) {
        for (int i = 0; i < 3; i++) {
            const char *s = s_last_raw[(s_raw_next + i) % 3];
            if (s[0]) {
                ESP_LOGI(TAG, "NMEA %s", s);
            }
        }
    }
}

/* Prints a day's GPS log over USB ("GPSLOG <line>"), so it can be read without taking the
 * SD card out. day: "YYYYMMDD", or NULL/empty for today. */
void gps_dump(const char *day)
{
    char prefix[16];
    if (day && day[0]) {
        snprintf(prefix, sizeof(prefix), "GPS-%.8s-", day);
    } else {
        time_t now = time(NULL);
        struct tm local;
        localtime_r(&now, &local);
        strftime(prefix, sizeof(prefix), "GPS-%Y%m%d-", &local);
    }
    /* A day can have several logs (one per time zone in force: GPS-20261206-MT.csv,
     * GPS-20261206-MST.csv...), on the card or already uploaded (sent/). One header is printed. */
    int n = 0, files = 0;
    static char line[200], path[300];  /* static: this runs on the small console task stack */
    for (int d = 0; d < 2; d++) {
        const char *folder = d ? GPS_SENT_DIR : GPS_DIR;
        DIR *dir = opendir(folder);
        if (!dir) {
            continue;
        }
        struct dirent *e;
        while ((e = readdir(dir)) != NULL) {
            if (strncmp(e->d_name, prefix, strlen(prefix)) != 0) {
                continue;
            }
            snprintf(path, sizeof(path), "%s/%s", folder, e->d_name);
            FILE *f = fopen(path, "r");
            if (!f) {
                continue;
            }
            printf("GPSLOG-FILE %s\n", path);
            bool first = true;
            while (fgets(line, sizeof(line), f)) {
                line[strcspn(line, "\r\n")] = '\0';
                bool header = first && strncmp(line, "time_", 5) == 0;
                first = false;
                if (header && n) {
                    continue;
                }
                printf("GPSLOG %s\n", line);
                if (++n % 50 == 0) {
                    vTaskDelay(pdMS_TO_TICKS(20));  /* let USB keep up */
                }
            }
            fclose(f);
            files++;
        }
        closedir(dir);
    }
    printf("GPSLOG-END %d lines from %d file(s) for %s*\n", n, files, prefix);
}

void gps_reset(void)
{
    kick_reset(2);
}

void gps_start(void)
{
    s_lock = xSemaphoreCreateMutex();
    s_info.alt_m = NAN;
    s_w = add(GPS_ADDR_W);
    s_r = add(GPS_ADDR_R);
    if (!s_w || !s_r) {
        ESP_LOGE(TAG, "Couldn't add the GPS to the I2C bus");
        return;
    }
    xTaskCreatePinnedToCore(gps_task, "gps", 6 * 1024, NULL, 3, NULL, 0);
}
