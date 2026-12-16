/* Live position reports to the device tracker on the Mac (~/dockerapps/device-tracker).
 *
 * Every SET_LIVE_REPORT seconds (default 60, 0 = off), while on Wi-Fi, the device POSTs its
 * position, battery and recording state as JSON to https://<CONFIG_VREC_TRACKER_HOST>:<PORT>/v1/position
 * with "Authorization: Bearer <tracker token>" (kept in encrypted NVS, secrets.c). A host name ending in .local is
 * found with mDNS, so it keeps working when the Mac's address changes. Reports that can't be sent
 * are dropped: the day's GPS log, uploaded after midnight, fills in the track anyway.
 *
 * Reports go only over TLS to the certificate pinned as CONFIG_VREC_TRACKER_CERT. Anyone on the
 * same Wi-Fi can answer the mDNS lookup; without the tracker's key they can't finish the
 * handshake, so they never see the token or the live position. With no certificate set, live
 * reports are off.
 */
#include <math.h>
#include <stdio.h>
#include <string.h>
#include <strings.h>
#include <time.h>

#include "esp_http_client.h"
#include "esp_log.h"
#include "esp_netif_ip_addr.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "mbedtls/base64.h"
#include "mdns.h"

#include "app.h"

static const char *TAG = "tracker";
static char s_ip[48];
static bool s_ok_logged, s_fail_logged;

#if CONFIG_VREC_TRACKER_ENABLE

static char s_token[129];    /* from encrypted NVS; never compiled in */
static uint8_t s_cert[1024];  /* the pinned tracker certificate (DER) */
static size_t s_cert_len;

static bool load_pinned_cert(void)
{
    const char *b64 = CONFIG_VREC_TRACKER_CERT;
    return b64[0] && mbedtls_base64_decode(s_cert, sizeof(s_cert), &s_cert_len, (const unsigned char *)b64,
                                           strlen(b64)) == 0 && s_cert_len > 0;
}

static bool resolve(void)
{
    if (s_ip[0]) {
        return true;
    }
    const char *host = CONFIG_VREC_TRACKER_HOST;
    size_t len = strlen(host);
    if (len > 6 && strcasecmp(host + len - 6, ".local") == 0) {
        char name[64];
        snprintf(name, sizeof(name), "%.*s", (int)(len - 6), host);
        esp_ip4_addr_t addr = {0};
        if (mdns_query_a(name, 3000, &addr) != ESP_OK) {
            return false;
        }
        snprintf(s_ip, sizeof(s_ip), IPSTR, IP2STR(&addr));
        ESP_LOGI(TAG, "Tracker %s is %s", host, s_ip);
    } else {
        strlcpy(s_ip, host, sizeof(s_ip));
    }
    return true;
}

static int send_report(const char *body)
{
    char auth[sizeof(s_token) + 8];
    snprintf(auth, sizeof(auth), "Bearer %s", s_token);
    esp_http_client_config_t cfg = {
        .host = s_ip,
        .port = CONFIG_VREC_TRACKER_PORT,
        .path = "/v1/position",
        .method = HTTP_METHOD_POST,
        .timeout_ms = 8000,
        /* TLS only, trusting only the pinned certificate (no CA bundle), checked for its name. */
        .transport_type = HTTP_TRANSPORT_OVER_SSL,
        .cert_pem = (const char *)s_cert,
        .cert_len = s_cert_len,
        .common_name = CONFIG_VREC_TRACKER_CERT_NAME,
        .disable_auto_redirect = true,
    };
    esp_http_client_handle_t c = esp_http_client_init(&cfg);
    if (!c) {
        return -1;
    }
    esp_http_client_set_header(c, "Content-Type", "application/json");
    esp_http_client_set_header(c, "Authorization", auth);
    esp_http_client_set_post_field(c, body, strlen(body));
    esp_err_t err = esp_http_client_perform(c);
    int status = err == ESP_OK ? esp_http_client_get_status_code(c) : -1;
    esp_http_client_cleanup(c);
    return status;
}

static void build_report(char *out, size_t size)
{
    gps_info_t g;
    gps_get(&g);
    time_t now = time(NULL);
    struct tm u;
    gmtime_r(&now, &u);
    char t[24];
    strftime(t, sizeof(t), "%Y-%m-%dT%H:%M:%SZ", &u);
    int age = g.fix_ms ? (int)((esp_log_timestamp() - g.fix_ms) / 1000) : -1;
    int battery = atomic_load(&g_app.battery_pct);
    char battery_text[12] = "null";
    if (battery >= 0) {
        snprintf(battery_text, sizeof(battery_text), "%d", battery);
    }
    const char *flags = atomic_load(&g_app.charging) ? "true" : "false";
    const char *rec = atomic_load(&g_app.recording) ? "true" : "false";
    if (g.fix && age >= 0 && age <= 5) {
        snprintf(out, size,
                 "{\"t\":\"%s\",\"fix\":1,\"lat\":%.7f,\"lon\":%.7f,\"alt\":%.1f,\"hdop\":%.2f,\"sats\":%d,"
                 "\"view\":%d,\"speed\":%.1f,\"battery\":%s,\"charging\":%s,\"recording\":%s}",
                 t, g.lat, g.lon, isnan(g.alt_m) ? 0.0 : g.alt_m, g.hdop, g.sats_used, g.sats_view, g.speed_kmh,
                 battery_text, flags, rec);
    } else {  /* no fix: still say we're alive (battery, recording) */
        snprintf(out, size, "{\"t\":\"%s\",\"fix\":0,\"view\":%d,\"battery\":%s,\"charging\":%s,\"recording\":%s}",
                 t, g.sats_view, battery_text, flags, rec);
    }
}

static void tracker_task(void *arg)
{
    bool mdns_started = false;
    int64_t last = -1000000;
    static char body[320];
    for (;;) {
        vTaskDelay(pdMS_TO_TICKS(1000));
        int every_s = setting_get(SET_LIVE_REPORT);
        int64_t now = esp_log_timestamp();
        if (every_s <= 0 || now - last < every_s * 1000LL || !atomic_load(&g_app.wifi_ok) || time(NULL) < 1700000000) {
            continue;
        }
        last = now;
        if (!mdns_started) {
            esp_err_t e = mdns_init();
            mdns_started = e == ESP_OK || e == ESP_ERR_INVALID_STATE;  /* already started elsewhere */
        }
        if (!resolve()) {
            if (!s_fail_logged) {
                ESP_LOGW(TAG, "Can't find %s on this network; live reports paused", CONFIG_VREC_TRACKER_HOST);
                s_fail_logged = true;
            }
            continue;
        }
        build_report(body, sizeof(body));
        int status = send_report(body);
        if (status == 204 || status == 200) {
            if (!s_ok_logged) {
                ESP_LOGI(TAG, "Live reports reaching %s:%d", s_ip, CONFIG_VREC_TRACKER_PORT);
                s_ok_logged = true;
            }
            s_fail_logged = false;
        } else {
            if (status == 401) {
                app_message("Tracker token doesn't match");
            }
            if (!s_fail_logged) {
                ESP_LOGW(TAG, "Live report failed (%d); retrying quietly", status);
                s_fail_logged = true;
            }
            s_ok_logged = false;
            s_ip[0] = '\0';  /* the Mac may have a new address */
        }
    }
}

void tracker_start(void)
{
    if (!secret_get(SECRET_TRACKER_TOKEN, s_token, sizeof(s_token))) {
        ESP_LOGW(TAG, "No tracker token set; live position reports are off");
        return;
    }
    if (!load_pinned_cert()) {
        /* Never send the position or the token where it could be read or answered by anyone. */
        app_message("Tracker certificate not set - live position off");
        return;
    }
    xTaskCreatePinnedToCore(tracker_task, "tracker", 6 * 1024, NULL, 3, NULL, 0);
}

#else

void tracker_start(void) {}

#endif
