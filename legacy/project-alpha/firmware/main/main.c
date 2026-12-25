/* Voice recorder for the Waveshare ESP32-S3-Touch-AMOLED-1.75 / -1.75-B.
 *
 * Tap the screen (or press BOOT) to start and stop; swipe left to play recordings back.
 * Recordings go to the SD card and are uploaded to Google Drive (or the Mac) whenever
 * Wi-Fi is available.
 *
 * Commands can also be typed over USB (see console_task), so settings that are awkward on
 * the small screen can be changed from a computer.
 */
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include "bsp/esp-bsp.h"
#include "driver/gpio.h"
#include "driver/usb_serial_jtag.h"
#include "driver/usb_serial_jtag_vfs.h"
#include "esp_event.h"
#include "esp_flash_encrypt.h"
#include "esp_log.h"
#include "esp_netif.h"
#include "esp_system.h"
#include "esp_timer.h"
#include "esp_vfs_fat.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "nvs_flash.h"

#include "app.h"

static const char *TAG = "main";

#define BOOT_BUTTON GPIO_NUM_0

app_state_t g_app;

void app_message(const char *fmt, ...)
{
    va_list args;
    va_start(args, fmt);
    vsnprintf(g_app.message, sizeof(g_app.message), fmt, args);
    va_end(args);
    atomic_store(&g_app.message_ms, esp_timer_get_time() / 1000);
    ESP_LOGW(TAG, "%s", g_app.message);
}

static void update_sd(void)
{
    if (!atomic_load(&g_app.sd_ok) && !atomic_load(&g_app.recording)) {
        esp_err_t err = bsp_sdcard_mount();
        atomic_store(&g_app.sd_ok, err == ESP_OK);
        /* A card that answers but has no FAT filesystem (often exFAT) fails with ESP_FAIL;
         * an empty slot times out. The card is never formatted automatically. */
        if (err == ESP_FAIL) {
            app_message("SD card must be formatted as FAT32");
        }
        if (err == ESP_OK) {
            uint64_t total = 0, free_bytes = 0;
            esp_vfs_fat_info(BSP_SD_MOUNT_POINT, &total, &free_bytes);
            ESP_LOGI(TAG, "SD card ready: %llu MB, %llu MB free",
                     total / (1024 * 1024), free_bytes / (1024 * 1024));
        }
    }
    uint64_t total = 0, free_bytes = 0;
    if (atomic_load(&g_app.sd_ok) && esp_vfs_fat_info(BSP_SD_MOUNT_POINT, &total, &free_bytes) == ESP_OK) {
        atomic_store(&g_app.sd_free_mb, (int)(free_bytes / (1024 * 1024)));
    }
}

/* USB commands, one per line:
 *   status               print Wi-Fi, Google account, upload queue and card space
 *   drive-switch         disconnect Google Drive so another account can sign in
 *   drive-switch-resend  the same, and upload every recording again to the new account
 *   resend-all           upload every recording on the card again to the current account
 *   record               start or stop recording (like tapping the button)
 *   battery              charger and fuel-gauge settings
 *   gps dump [YYYYMMDD]  print a day's GPS log (today if no date)
 *   gps                  GPS state: fix, position, satellites; "gps raw" adds the last NMEA
 *   poweroff             stop recording and switch the board off (PWR switches it on)
 *   settings             list settings and their values
 *   set NAME VALUE       change a setting, e.g. "set file-minutes 20" or "set boost 6"
 *   secrets              which device secrets (Wi-Fi, tokens, Google client) are set; never their values
 *   secret set NAME VALUE  store a secret in encrypted NVS (VALUE is the rest of the line)
 *   secret clear NAME    remove a secret
 *   restart              restart, e.g. to join Wi-Fi with newly set secrets
 */
void app_power_off(void)
{
    recorder_stop_wait();
    player_stop();
    bsp_display_backlight_off();
    vTaskDelay(pdMS_TO_TICKS(300));  /* let the SD card finish writing */
    power_off();
}

/* "secret set NAME VALUE" / "secret clear NAME". Never echoes a value. */
static void handle_secret(const char *args)
{
    bool clear = strncmp(args, "clear ", 6) == 0;
    if (!clear && strncmp(args, "set ", 4) != 0) {
        ESP_LOGW(TAG, "Usage: secret set NAME VALUE | secret clear NAME (see \"secrets\" for names)");
        return;
    }
    const char *name = args + (clear ? 6 : 4);
    const char *value = clear ? "" : strchr(name, ' ');
    char key[32];
    size_t len = value && !clear ? (size_t)(value - name) : strlen(name);
    if (!value || len == 0 || len >= sizeof(key)) {
        ESP_LOGW(TAG, "Usage: secret set NAME VALUE | secret clear NAME (see \"secrets\" for names)");
        return;
    }
    memcpy(key, name, len);
    key[len] = '\0';
    if (!clear) {
        value++;  /* skip the space; the value may itself contain spaces (Wi-Fi names) */
    }
    int id = secret_find(key);
    if (id < 0) {
        ESP_LOGW(TAG, "Unknown secret \"%s\" (see \"secrets\")", key);
    } else if (!clear && !value[0]) {
        ESP_LOGW(TAG, "No value given for %s (use \"secret clear %s\" to remove it)", key, key);
    } else if (secret_set(id, value)) {
        ESP_LOGI(TAG, "OK: secret %s %s%s", key, clear ? "removed" : "stored",
                 clear ? "" : "; \"restart\" to use it");
    } else {
        ESP_LOGE(TAG, "Couldn't store secret %s", key);
    }
}

static void handle_command(const char *cmd)
{
    if (strncmp(cmd, "secret ", 7) == 0) {
        handle_secret(cmd + 7);
    } else if (strcmp(cmd, "secrets") == 0) {
        secret_report();
    } else if (strcmp(cmd, "restart") == 0) {
        ESP_LOGI(TAG, "OK: restarting");
        recorder_stop_wait();
        vTaskDelay(pdMS_TO_TICKS(300));  /* let the SD card finish writing */
        esp_restart();
    } else if (strcmp(cmd, "status") == 0) {
        char clock[40];
        time_t now = time(NULL);
        struct tm tm;
        localtime_r(&now, &tm);
        strftime(clock, sizeof(clock), "%Y-%m-%d %H:%M:%S %Z", &tm);
        ESP_LOGI(TAG, "STATUS time=\"%s\" battery=%d%% (%d mV)%s%s", clock, atomic_load(&g_app.battery_pct),
                 atomic_load(&g_app.battery_mv), atomic_load(&g_app.charging) ? " charging" : "",
                 atomic_load(&g_app.usb_power) ? " usb" : "");
        ESP_LOGI(TAG, "STATUS wifi=%s drive=%s account=%s waiting=%d sent=%d free_mb=%d recording=%d",
                 atomic_load(&g_app.wifi_ok) ? "yes" : "no", atomic_load(&g_app.server_ok) ? "ready" : "not-ready",
                 g_app.drive_account[0] ? g_app.drive_account : "-", atomic_load(&g_app.pending),
                 atomic_load(&g_app.uploaded), atomic_load(&g_app.sd_free_mb), atomic_load(&g_app.recording));
        ESP_LOGI(TAG, "STATUS mic=%d dBFS speech=%d dBFS (last recording; aim for speech around -20)",
                 atomic_load(&g_app.mic_dbfs), atomic_load(&g_app.speech_dbfs));
#if CONFIG_VREC_UPLOAD_DRIVE
    } else if (strcmp(cmd, "drive-switch") == 0 || strcmp(cmd, "drive-switch-resend") == 0) {
        bool resend = strcmp(cmd, "drive-switch-resend") == 0;
        drive_sign_out(resend);
        ESP_LOGI(TAG, "OK: disconnecting Google Drive%s; a new sign-in code follows",
                 resend ? " and re-sending all recordings" : "");
    } else if (strcmp(cmd, "resend-all") == 0) {
        uploads_requeue_all();
#endif
    } else if (strcmp(cmd, "record") == 0) {
        recorder_toggle();
        ESP_LOGI(TAG, "OK: recording %s", atomic_load(&g_app.recording) ? "stopping" : "starting");
    } else if (strncmp(cmd, "gps dump", 8) == 0) {
        gps_dump(cmd[8] == ' ' ? cmd + 9 : NULL);
    } else if (strcmp(cmd, "gps reset") == 0) {
        gps_reset();
        ESP_LOGI(TAG, "OK: GPS reset");
    } else if (strcmp(cmd, "gps") == 0 || strcmp(cmd, "gps raw") == 0) {
        gps_report(strcmp(cmd, "gps raw") == 0);
    } else if (strcmp(cmd, "battery") == 0) {
        power_report();
    } else if (strcmp(cmd, "poweroff") == 0) {
        ESP_LOGI(TAG, "OK: switching off");
        app_power_off();
    } else if (strcmp(cmd, "settings") == 0) {
        for (int id = 0; id < SET_COUNT; id++) {
            const setting_t *s = setting_info(id);
            if (id == SET_TIMEZONE) {
                const timezone_t *z = timezone_current();
                ESP_LOGI(TAG, "SETTING timezone = %s (%s, %s)", z->name, z->iana, z->posix);
            } else {
                ESP_LOGI(TAG, "SETTING %s = %d %s (%d-%d)", s->name, setting_get(id), s->unit, s->min, s->max);
            }
        }
        char names[300] = "";
        for (int i = 0; i < timezone_count(); i++) {
            strlcat(names, i ? ", " : "", sizeof(names));
            strlcat(names, timezone_get(i)->name, sizeof(names));
        }
        ESP_LOGI(TAG, "SETTING time zones: %s", names);
    } else if (strncmp(cmd, "set ", 4) == 0) {
        char name[32], text[48];
        int value = 0;
        int id = -1;
        if (sscanf(cmd + 4, "%31s %47s", name, text) == 2) {
            id = setting_find(name);
            if (id == SET_TIMEZONE) {
                value = timezone_find(text);
                if (value < 0) {
                    ESP_LOGW(TAG, "Unknown time zone \"%s\" (see \"settings\" for the list)", text);
                    return;
                }
            } else if (sscanf(text, "%d", &value) != 1) {
                id = -1;
            }
        }
        if (id == SET_TIMEZONE) {
            setting_set(id, value);
            time_t now = time(NULL);
            struct tm t;
            localtime_r(&now, &t);
            char clock[40];
            strftime(clock, sizeof(clock), "%Y-%m-%d %H:%M:%S %Z", &t);
            ESP_LOGI(TAG, "OK: timezone = %s (%s); local time now %s", timezone_current()->name,
                     timezone_current()->iana, clock);
        } else if (id < 0) {
            ESP_LOGW(TAG, "Usage: set NAME VALUE (see \"settings\" for names)");
        } else {
            ESP_LOGI(TAG, "OK: %s = %d %s", name, setting_set(id, value), setting_info(id)->unit);
        }
    } else if (cmd[0]) {
        /* Only the first word: a mistyped "secret" line must not put its value in the log. */
        ESP_LOGW(TAG, "Unknown command \"%.*s\" (try: status, settings, set, secrets, resend-all, drive-switch)",
                 (int)strcspn(cmd, " "), cmd);
    }
}

static void console_task(void *arg)
{
    usb_serial_jtag_driver_config_t cfg = USB_SERIAL_JTAG_DRIVER_CONFIG_DEFAULT();
    if (usb_serial_jtag_driver_install(&cfg) != ESP_OK) {
        vTaskDelete(NULL);
    }
    usb_serial_jtag_vfs_use_driver();
    static char line[256];  /* long enough for "secret set google-client-id ..." */
    size_t len = 0;
    for (;;) {
        char c;
        if (usb_serial_jtag_read_bytes(&c, 1, portMAX_DELAY) != 1) {
            continue;
        }
        if (c == '\r' || c == '\n') {
            line[len] = '\0';
            handle_command(line);
            memset(line, 0, sizeof(line));  /* don't leave a typed secret lying in RAM */
            len = 0;
        } else if (len < sizeof(line) - 1) {
            line[len++] = c;
        }
    }
}

/* Warn when the battery is low, and stop recording before it runs flat so the last file
 * is closed properly instead of cut off. */
static void check_battery(void)
{
    int pct = atomic_load(&g_app.battery_pct);
    if (pct < 0 || atomic_load(&g_app.charging) || atomic_load(&g_app.usb_power)) {
        return;
    }
    if (pct <= 3 && atomic_load(&g_app.recording)) {
        recorder_toggle();
        app_message("Battery empty - recording saved");
    } else if (pct <= 10) {
        app_message("Battery low (%d%%)", pct);
    }
}

/* BOOT button: press to start or stop recording. */
static void button_task(void *arg)
{
    gpio_config_t io = {.pin_bit_mask = 1ULL << BOOT_BUTTON, .mode = GPIO_MODE_INPUT, .pull_up_en = 1};
    gpio_config(&io);
    bool was_down = false;
    for (;;) {
        bool down = gpio_get_level(BOOT_BUTTON) == 0;
        if (down && !was_down) {
            ui_wake();
            recorder_toggle();
        }
        was_down = down;
        vTaskDelay(pdMS_TO_TICKS(40));
    }
}

void app_main(void)
{
    esp_err_t err = nvs_flash_init();
    if (err == ESP_ERR_NVS_NO_FREE_PAGES || err == ESP_ERR_NVS_NEW_VERSION_FOUND) {
        ESP_ERROR_CHECK(nvs_flash_erase());
        err = nvs_flash_init();
    }
    ESP_ERROR_CHECK(err);
    if (!esp_flash_encryption_enabled()) {
        ESP_LOGW(TAG, "Flash encryption is off: secrets on this board can be read from its flash chip");
    } else if (esp_get_flash_encryption_mode() != ESP_FLASH_ENC_MODE_RELEASE) {
        ESP_LOGW(TAG, "Flash encryption is in development mode (bench only; see README)");
    }
    ESP_ERROR_CHECK(esp_netif_init());
    ESP_ERROR_CHECK(esp_event_loop_create_default());
    settings_load();  /* also sets the time zone */
    ESP_ERROR_CHECK(bsp_i2c_init());
    power_init();
    audio_init();
    update_sd();
    gps_start();
    tracker_start();
    player_start_task();
    ui_start();
    recorder_start_task();
    uploader_start_task();
    xTaskCreate(button_task, "button", 3 * 1024, NULL, 5, NULL);
    xTaskCreate(console_task, "console", 6 * 1024, NULL, 3, NULL);  /* commands keep text buffers on the stack */

    for (;;) {
        update_sd();
        power_update();
        check_battery();
        vTaskDelay(pdMS_TO_TICKS(5000));
    }
}
