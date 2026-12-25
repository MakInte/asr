/* Joins Wi-Fi, sets the clock, and uploads finished recordings, to Google Drive or to the
 * Mac depending on the "Upload recordings to" setting.
 *
 * A recording is only moved off the upload queue after the destination confirms it has the
 * complete file.
 *
 * The Mac is reached only over TLS, trusting nothing but the receiver certificate compiled in as
 * CONFIG_VREC_SERVER_CERT (from `vrec cert`). The Mac is found by an mDNS name that anyone on the
 * same Wi-Fi can answer; such an impostor can't complete the handshake, so it never receives the
 * upload token or a recording, and can't send the reply that lets the board delete its copy.
 */
#include <dirent.h>
#include <stdio.h>
#include <string.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#include "cJSON.h"
#include "esp_http_client.h"
#include "esp_log.h"
#include "esp_netif.h"
#include "esp_netif_sntp.h"
#include "esp_wifi.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "mdns.h"
#include "mbedtls/base64.h"
#include "mbedtls/sha256.h"

#include "app.h"

static const char *TAG = "uploader";

#define SCAN_EVERY_MS 15000
#define CONNECT_WAIT_MS 8000   /* per attempt */
#define CONNECT_ATTEMPTS 3

/* ---- Wi-Fi --------------------------------------------------------------------------- */

typedef struct {
    char ssid[33], password[65];
} network_t;

/* Saved networks, read from encrypted NVS (secrets.c) at start; never compiled in. */
static network_t s_networks[3];

static void load_networks(void)
{
    static const int ids[3][2] = {{SECRET_WIFI1_SSID, SECRET_WIFI1_PASSWORD},
                                  {SECRET_WIFI2_SSID, SECRET_WIFI2_PASSWORD},
                                  {SECRET_WIFI3_SSID, SECRET_WIFI3_PASSWORD}};
    for (int i = 0; i < 3; i++) {
        secret_get(ids[i][0], s_networks[i].ssid, sizeof(s_networks[i].ssid));
        secret_get(ids[i][1], s_networks[i].password, sizeof(s_networks[i].password));
    }
}

static atomic_int s_disconnect_reason;  /* last reason the router gave, 0 = none yet */

static void wifi_event(void *arg, esp_event_base_t base, int32_t id, void *data)
{
    if (base == WIFI_EVENT && id == WIFI_EVENT_STA_DISCONNECTED) {
        atomic_store(&s_disconnect_reason, ((wifi_event_sta_disconnected_t *)data)->reason);
        atomic_store(&g_app.wifi_ok, false);
        atomic_store(&g_app.server_ok, false);
        g_app.wifi_name[0] = '\0';
    } else if (base == IP_EVENT && id == IP_EVENT_STA_GOT_IP) {
        atomic_store(&g_app.wifi_ok, true);
    }
}

/* Internet time arrived: keep the clock chip in step so the time is right after power-off. */
static void on_time_synced(struct timeval *tv)
{
    rtc_save();
}

static bool wifi_start(void)
{
    load_networks();
    bool any = false;
    for (size_t i = 0; i < sizeof(s_networks) / sizeof(s_networks[0]); i++) {
        any |= s_networks[i].ssid[0] != '\0';
    }
    if (!any) {
        app_message("No Wi-Fi saved - see README (secret set)");
        return false;
    }
    esp_netif_create_default_wifi_sta();
    wifi_init_config_t init = WIFI_INIT_CONFIG_DEFAULT();
    ESP_ERROR_CHECK(esp_wifi_init(&init));
    ESP_ERROR_CHECK(esp_event_handler_register(WIFI_EVENT, WIFI_EVENT_STA_DISCONNECTED, wifi_event, NULL));
    ESP_ERROR_CHECK(esp_event_handler_register(IP_EVENT, IP_EVENT_STA_GOT_IP, wifi_event, NULL));
    ESP_ERROR_CHECK(esp_wifi_set_storage(WIFI_STORAGE_RAM));
    ESP_ERROR_CHECK(esp_wifi_set_mode(WIFI_MODE_STA));
    ESP_ERROR_CHECK(esp_wifi_start());

    esp_sntp_config_t sntp = ESP_NETIF_SNTP_DEFAULT_CONFIG("pool.ntp.org");
    sntp.sync_cb = on_time_synced;
    esp_netif_sntp_init(&sntp);
#if CONFIG_VREC_UPLOAD_MAC
    if (mdns_init() == ESP_OK) {
        mdns_hostname_set(CONFIG_VREC_DEVICE_NAME);
    }
#endif
    return true;
}

/* Scan and join the strongest saved network in range. */
static void wifi_connect_best(void)
{
    if (esp_wifi_scan_start(NULL, true) != ESP_OK) {
        return;
    }
    uint16_t count = 20;
    static wifi_ap_record_t aps[20];
    if (esp_wifi_scan_get_ap_records(&count, aps) != ESP_OK) {
        return;
    }
    const network_t *best = NULL;
    const wifi_ap_record_t *best_ap = NULL;
    for (int i = 0; i < count; i++) {
        for (size_t n = 0; n < sizeof(s_networks) / sizeof(s_networks[0]); n++) {
            if (s_networks[n].ssid[0] && strcmp((char *)aps[i].ssid, s_networks[n].ssid) == 0 &&
                (!best_ap || aps[i].rssi > best_ap->rssi)) {
                best = &s_networks[n];
                best_ap = &aps[i];
            }
        }
    }
    if (!best) {
        return;
    }
    /* Aim straight at the router found in the scan, so the first attempt doesn't search
     * other channels. */
    wifi_config_t cfg = {0};
    strlcpy((char *)cfg.sta.ssid, best->ssid, sizeof(cfg.sta.ssid));
    strlcpy((char *)cfg.sta.password, best->password, sizeof(cfg.sta.password));
    memcpy(cfg.sta.bssid, best_ap->bssid, sizeof(cfg.sta.bssid));
    cfg.sta.bssid_set = true;
    cfg.sta.channel = best_ap->primary;
    esp_wifi_set_config(WIFI_IF_STA, &cfg);
    ESP_LOGI(TAG, "Joining %s (%d dBm)", best->ssid, best_ap->rssi);

    /* Routers often ignore the very first attempt right after a scan, so retry at once
     * instead of waiting for the next scan. */
    for (int attempt = 1; attempt <= CONNECT_ATTEMPTS && !atomic_load(&g_app.wifi_ok); attempt++) {
        atomic_store(&s_disconnect_reason, 0);
        esp_wifi_connect();
        for (int waited = 0; waited < CONNECT_WAIT_MS && !atomic_load(&g_app.wifi_ok) &&
                             !atomic_load(&s_disconnect_reason); waited += 100) {
            vTaskDelay(pdMS_TO_TICKS(100));
        }
        if (!atomic_load(&g_app.wifi_ok) && attempt < CONNECT_ATTEMPTS) {
            ESP_LOGI(TAG, "Attempt %d didn't connect (reason %d), retrying", attempt,
                     atomic_load(&s_disconnect_reason));
            vTaskDelay(pdMS_TO_TICKS(500));
        }
    }
    if (atomic_load(&g_app.wifi_ok)) {
        strlcpy(g_app.wifi_name, best->ssid, sizeof(g_app.wifi_name));
        return;
    }
    esp_wifi_disconnect();
    int reason = atomic_load(&s_disconnect_reason);
    bool wrong_password = reason == WIFI_REASON_4WAY_HANDSHAKE_TIMEOUT || reason == WIFI_REASON_AUTH_FAIL ||
                          reason == WIFI_REASON_HANDSHAKE_TIMEOUT || reason == WIFI_REASON_MIC_FAILURE;
    app_message(wrong_password ? "Couldn't join %s - check password" : "Couldn't join %s - will retry",
                best->ssid);
}

/* ---- Mac destination ----------------------------------------------------------------- */

#if CONFIG_VREC_UPLOAD_MAC
#define CHUNK 8192
#define STATUS_EVERY_MS 15000
/* The name in the receiver's certificate (SERVER_NAME in the server's vrec/tls.py). The board
 * connects by IP address, so it checks for this name rather than the address. */
#define RECEIVER_NAME "vrec-receiver"

static char s_server_ip[48];
static char s_token[129];  /* the upload token, from encrypted NVS */
static uint8_t s_chunk[CHUNK];
static uint8_t s_cert[1024];  /* the pinned receiver certificate (DER) */
static size_t s_cert_len;

/* Read the upload token and decode the pinned receiver certificate, once. Without both,
 * nothing is sent to the Mac. */
static bool load_pinned_cert(void)
{
    if (s_cert_len && s_token[0]) {
        return true;
    }
    if (!secret_get(SECRET_UPLOAD_TOKEN, s_token, sizeof(s_token))) {
        static bool warned_token;
        if (!warned_token) {
            app_message("Upload token not set - see README (secret set)");
            warned_token = true;
        }
        return false;
    }
    const char *b64 = CONFIG_VREC_SERVER_CERT;
    size_t len = 0;
    if (!b64[0] || mbedtls_base64_decode(s_cert, sizeof(s_cert), &len, (const unsigned char *)b64,
                                         strlen(b64)) != 0 || len == 0) {
        static bool warned;
        if (!warned) {
            app_message(b64[0] ? "Mac certificate in firmware is damaged" : "Mac certificate not set in firmware");
            warned = true;
        }
        return false;
    }
    s_cert_len = len;
    uint8_t hash[32];
    char hex[sizeof(hash) * 3 + 1];  /* "AB:" per byte, plus the terminator */
    mbedtls_sha256(s_cert, len, hash, 0);
    for (int i = 0; i < sizeof(hash); i++) {
        snprintf(hex + i * 3, 4, "%02X:", hash[i]);
    }
    hex[sizeof(hash) * 3 - 1] = '\0';  /* drop the last colon */
    ESP_LOGI(TAG, "Uploads only to the Mac whose certificate has SHA-256 %s", hex);
    return true;
}

/* Find the Mac's IP address. Names ending in .local are looked up with mDNS. */
static bool resolve_server(void)
{
    if (s_server_ip[0]) {
        return true;
    }
    const char *host = CONFIG_VREC_SERVER_HOST;
    size_t len = strlen(host);
    if (len > 6 && strcasecmp(host + len - 6, ".local") == 0) {
        char name[64];
        snprintf(name, sizeof(name), "%.*s", (int)(len - 6), host);
        esp_ip4_addr_t addr = {0};
        if (mdns_query_a(name, 3000, &addr) != ESP_OK) {
            return false;
        }
        snprintf(s_server_ip, sizeof(s_server_ip), IPSTR, IP2STR(&addr));
    } else {
        strlcpy(s_server_ip, host, sizeof(s_server_ip));
    }
    ESP_LOGI(TAG, "Server is %s", s_server_ip);
    return true;
}

static esp_http_client_handle_t new_request(const char *path, const char *query, esp_http_client_method_t method)
{
    esp_http_client_config_t cfg = {
        .host = s_server_ip,
        .port = CONFIG_VREC_SERVER_PORT,
        .path = path,
        .query = query,
        .method = method,
        .timeout_ms = 20000,
        /* TLS only, trusting only the pinned certificate (no CA bundle), checked for its name. */
        .transport_type = HTTP_TRANSPORT_OVER_SSL,
        .cert_pem = (const char *)s_cert,
        .cert_len = s_cert_len,
        .common_name = RECEIVER_NAME,
        .disable_auto_redirect = true,
    };
    esp_http_client_handle_t c = esp_http_client_init(&cfg);
    if (!c) {
        return NULL;
    }
    esp_http_client_set_header(c, "X-Token", s_token);
    esp_http_client_set_header(c, "X-Device", CONFIG_VREC_DEVICE_NAME);
    return c;
}

static bool check_server(void)
{
    if (!load_pinned_cert() || !resolve_server()) {
        return false;
    }
    esp_http_client_handle_t c = new_request("/status", NULL, HTTP_METHOD_GET);
    if (!c) {
        return false;
    }
    esp_err_t err = esp_http_client_perform(c);
    int status = esp_http_client_get_status_code(c);
    esp_http_client_cleanup(c);
    if (err != ESP_OK) {
        s_server_ip[0] = '\0';
        return false;
    }
    if (status == 401) {
        app_message("Upload token doesn't match the Mac");
    }
    return status == 200;
}

static bool mac_upload(const char *path, const char *name, const char *when)
{
    char query[200];
    snprintf(query, sizeof(query), "name=%s", name);
    struct stat st;
    if (stat(path, &st) != 0) {
        return false;
    }
    FILE *f = fopen(path, "rb");
    if (!f) {
        return false;
    }

    esp_http_client_handle_t c = load_pinned_cert() ? new_request("/upload", query, HTTP_METHOD_PUT) : NULL;
    if (!c) {
        fclose(f);
        return false;
    }
    esp_http_client_set_header(c, "Content-Type", "audio/wav");
    if (when[0]) {
        esp_http_client_set_header(c, "X-Recorded-At", when);
    }

    bool ok = esp_http_client_open(c, st.st_size) == ESP_OK;
    size_t n;
    while (ok && (n = fread(s_chunk, 1, CHUNK, f)) > 0) {
        size_t sent = 0;
        while (ok && sent < n) {
            int w = esp_http_client_write(c, (const char *)s_chunk + sent, n - sent);
            ok = w > 0;
            sent += ok ? w : 0;
        }
    }
    fclose(f);
    int status = 0;
    char reply[128] = "";
    if (ok && esp_http_client_fetch_headers(c) >= 0) {
        status = esp_http_client_get_status_code(c);
        int n = esp_http_client_read_response(c, reply, sizeof(reply) - 1);
        reply[n > 0 ? n : 0] = '\0';
    }
    esp_http_client_close(c);
    esp_http_client_cleanup(c);
    /* Only the pinned receiver can have answered (the handshake proved it). It must also say it
     * stored every byte, since the board may delete its copy next. */
    cJSON *json = status == 200 ? cJSON_Parse(reply) : NULL;
    const cJSON *bytes = cJSON_GetObjectItem(json, "bytes");
    bool stored = cJSON_IsTrue(cJSON_GetObjectItem(json, "ok")) && cJSON_IsNumber(bytes) &&
                  (long)bytes->valuedouble == (long)st.st_size;
    cJSON_Delete(json);
    if (!stored) {
        ESP_LOGW(TAG, "Upload of %s not confirmed (HTTP %d %.80s)", name, status, reply);
    }
    return stored;
}
#endif

/* ---- upload queue -------------------------------------------------------------------- */

/* "REC-20261116-143205-MST" -> "2026-11-16T14:32:05-07:00" (local time with its offset);
 * empty if the clock wasn't set. */
static void recorded_at(const char *name, char *out, size_t size)
{
    struct tm t = {0};
    out[0] = '\0';
    if (sscanf(name, "REC-%4d%2d%2d-%2d%2d%2d", &t.tm_year, &t.tm_mon, &t.tm_mday,
               &t.tm_hour, &t.tm_min, &t.tm_sec) != 6 &&
        sscanf(name, "GPS-%4d%2d%2d", &t.tm_year, &t.tm_mon, &t.tm_mday) != 3) {  /* a day's GPS log */
        return;
    }
    t.tm_year -= 1900;
    t.tm_mon -= 1;
    t.tm_isdst = -1;
    char stamp[24], zone[8];
    if (strstr(name, "-IST")) {
        strlcpy(zone, "+0530", sizeof(zone));  /* named in India time */
    } else {
        mktime(&t);  /* fills in the time zone for that moment */
        strftime(zone, sizeof(zone), "%z", &t);
    }
    strftime(stamp, sizeof(stamp), "%Y-%m-%dT%H:%M:%S", &t);
    snprintf(out, size, "%s%.3s:%.2s", stamp, zone, zone + 3);
}

/* Uploads one finished file (a recording, or a finished day's GPS log) and moves it into the
 * "sent" folder next to it. */
static bool upload(const char *path)
{
    char when[32];
    const char *name = strrchr(path, '/') + 1;
    bool gps = strncmp(name, "GPS-", 4) == 0;
    recorded_at(name, when, sizeof(when));
#if CONFIG_VREC_UPLOAD_DRIVE
    bool ok = drive_upload(path, name, when);
#else
    bool ok = mac_upload(path, name, when);
#endif
    if (!ok) {
        return false;
    }
#if CONFIG_VREC_KEEP_UPLOADED
    char sent_path[300];
    mkdir(gps ? GPS_SENT_DIR : SENT_DIR, 0775);
    snprintf(sent_path, sizeof(sent_path), "%s/%s", gps ? GPS_SENT_DIR : SENT_DIR, name);
    rename(path, sent_path);
    if (strcmp(g_app.last_recording, path) == 0) {
        strlcpy(g_app.last_recording, sent_path, sizeof(g_app.last_recording));
    }
#else
    if (gps) {
        mkdir(GPS_SENT_DIR, 0775);
        char sent_path[300];
        snprintf(sent_path, sizeof(sent_path), GPS_SENT_DIR "/%s", name);
        rename(path, sent_path);  /* GPS logs are small: always keep them */
    } else {
        unlink(path);
    }
#endif
    ESP_LOGI(TAG, "Uploaded %s", name);
    return true;
}

/* Finished GPS logs: every log except the one being written now. A log also stops being
 * written when daylight saving starts or ends or the time zone setting changes (the zone is in
 * its name), so those go too. */
static int scan_gps(char *oldest, size_t size)
{
    time_t now = time(NULL);
    struct tm t;
    localtime_r(&now, &t);
    if (t.tm_year + 1900 < 2025) {
        return 0;  /* can't tell which day is today */
    }
    char today[32];
    strftime(today, sizeof(today), GPS_LOG_NAME, &t);
    DIR *dir = opendir(GPS_DIR);
    if (!dir) {
        return 0;
    }
    int count = 0;
    struct dirent *e;
    while ((e = readdir(dir)) != NULL) {
        size_t len = strlen(e->d_name);
        if (e->d_type != DT_REG || strncmp(e->d_name, "GPS-", 4) != 0 || len < 5 ||
            strcasecmp(e->d_name + len - 4, ".csv") != 0 || strcmp(e->d_name, today) == 0) {
            continue;
        }
        if (!count++ || strcmp(e->d_name, strrchr(oldest, '/') + 1) < 0) {
            snprintf(oldest, size, GPS_DIR "/%s", e->d_name);
        }
    }
    closedir(dir);
    return count;
}

/* Count files waiting to upload and put the path of the next one in `oldest`: recordings
 * first, oldest first, then finished GPS logs. */
static int scan_pending(char *oldest, size_t size)
{
    oldest[0] = '\0';
    char gps_next[256] = "";
    int gps = scan_gps(gps_next, sizeof(gps_next));
    DIR *dir = opendir(REC_DIR);
    if (!dir) {
        strlcpy(oldest, gps_next, size);
        return gps;
    }
    int count = 0;
    struct dirent *e;
    while ((e = readdir(dir)) != NULL) {
        size_t len = strlen(e->d_name);
        if (e->d_type != DT_REG || len < 5 || strcasecmp(e->d_name + len - 4, ".wav") != 0) {
            continue;
        }
        count++;
        if (!oldest[0] || strcmp(e->d_name, strrchr(oldest, '/') + 1) < 0) {
            snprintf(oldest, size, REC_DIR "/%s", e->d_name);
        }
    }
    closedir(dir);
    if (!oldest[0]) {
        strlcpy(oldest, gps_next, size);
    }
    return count + gps;
}

#if CONFIG_VREC_KEEP_UPLOADED
#define KEEP_FREE_MB 1024

/* Make room by deleting the oldest already-uploaded recording. Files not yet uploaded are
 * never touched. */
static void free_space_if_needed(void)
{
    int free_mb = atomic_load(&g_app.sd_free_mb);
    if (free_mb < 0 || free_mb >= KEEP_FREE_MB) {
        return;
    }
    DIR *dir = opendir(SENT_DIR);
    if (!dir) {
        return;
    }
    char oldest[300] = "", path[300];
    time_t oldest_time = 0;
    struct dirent *e;
    while ((e = readdir(dir)) != NULL) {
        struct stat st;
        snprintf(path, sizeof(path), SENT_DIR "/%s", e->d_name);
        if (e->d_type == DT_REG && stat(path, &st) == 0 &&
            (!oldest[0] || st.st_mtime < oldest_time ||
             (st.st_mtime == oldest_time && strcmp(path, oldest) < 0))) {
            oldest_time = st.st_mtime;
            strlcpy(oldest, path, sizeof(oldest));
        }
    }
    closedir(dir);
    if (oldest[0] && strcmp(oldest, g_app.playing_path) != 0 && unlink(oldest) == 0) {
        ESP_LOGI(TAG, "Card nearly full, removed uploaded %s", oldest);
    }
}
#endif

static void uploader_task(void *arg)
{
    bool wifi = wifi_start();
    int64_t last_scan = -SCAN_EVERY_MS;
#if CONFIG_VREC_UPLOAD_MAC
    int64_t last_status = -STATUS_EVERY_MS;
#endif
    char next[256];

    for (;;) {
        int pending = atomic_load(&g_app.sd_ok) ? scan_pending(next, sizeof(next)) : 0;
        atomic_store(&g_app.pending, pending);
#if CONFIG_VREC_KEEP_UPLOADED
        if (atomic_load(&g_app.sd_ok)) {
            free_space_if_needed();
        }
#endif
        int64_t now = esp_log_timestamp();
        if (wifi && !atomic_load(&g_app.wifi_ok) && now - last_scan >= SCAN_EVERY_MS) {
            wifi_connect_best();
            last_scan = esp_log_timestamp();
        }

        if (wifi && atomic_load(&g_app.wifi_ok)) {
#if CONFIG_VREC_UPLOAD_DRIVE
            atomic_store(&g_app.server_ok, drive_tick());
#else
            if (now - last_status >= STATUS_EVERY_MS || (pending && !atomic_load(&g_app.server_ok))) {
                atomic_store(&g_app.server_ok, check_server());
                last_status = now;
            }
#endif
            if (pending && atomic_load(&g_app.server_ok)) {
                if (upload(next)) {
                    atomic_fetch_add(&g_app.uploaded, 1);
                    continue;  /* go straight on to the next file */
                }
                atomic_store(&g_app.server_ok, false);
            }
        }
        vTaskDelay(pdMS_TO_TICKS(3000));
    }
}

void uploader_start_task(void)
{
    /* Secure connections to Google need a larger stack. */
    xTaskCreatePinnedToCore(uploader_task, "uploader", 16 * 1024, NULL, 4, NULL, 0);
}
