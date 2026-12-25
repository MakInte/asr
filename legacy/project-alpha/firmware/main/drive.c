/* Uploads recordings straight to Google Drive.
 *
 * Sign-in uses Google's flow for devices without a keyboard: the screen shows a short code,
 * you enter it at google.com/device on your phone, and the recorder receives a refresh
 * token that it keeps in flash. It never sees your Google password.
 *
 * The recorder only asks for the "drive.file" permission, so it can see the files and
 * folder it creates and nothing else in your Drive.
 */
#include <dirent.h>
#include <stdio.h>
#include <string.h>
#include <strings.h>
#include <sys/stat.h>
#include <time.h>

#include "cJSON.h"
#include "esp_crt_bundle.h"
#include "esp_http_client.h"
#include "esp_log.h"
#include "esp_timer.h"
#include "nvs.h"

#include "app.h"

#if CONFIG_VREC_UPLOAD_DRIVE

static const char *TAG = "drive";

#define DEVICE_CODE_URL "https://oauth2.googleapis.com/device/code"
#define TOKEN_URL "https://oauth2.googleapis.com/token"
#define FILES_URL "https://www.googleapis.com/drive/v3/files"
#define UPLOAD_URL "https://www.googleapis.com/upload/drive/v3/files?uploadType=resumable&fields=id"
#define SCOPE "https%3A%2F%2Fwww.googleapis.com%2Fauth%2Fdrive.file"  /* drive.file, URL-encoded */
#define CHUNK 8192

/* The Google client, from encrypted NVS (secrets.c); never compiled in. */
static char s_client_id[160];
static char s_client_secret[96];
static char s_refresh[512];
static char s_access[2048];
static int64_t s_access_expires_us;
static char s_folder[128];

/* Sign-in in progress */
static char s_device_code[256];
static int64_t s_device_expires_us, s_next_poll_us;
static int s_poll_interval_s;

static char s_response[2048];
static uint8_t s_chunk[CHUNK];

static int64_t now_us(void)
{
    return esp_timer_get_time();
}

/* ---- storage ------------------------------------------------------------------------- */

static void nvs_load(const char *key, char *out, size_t size)
{
    nvs_handle_t nvs;
    out[0] = '\0';
    if (nvs_open("drive", NVS_READONLY, &nvs) == ESP_OK) {
        nvs_get_str(nvs, key, out, &size);
        nvs_close(nvs);
    }
}

static void nvs_save(const char *key, const char *value)
{
    nvs_handle_t nvs;
    if (nvs_open("drive", NVS_READWRITE, &nvs) == ESP_OK) {
        if (value[0]) {
            nvs_set_str(nvs, key, value);
        } else {
            nvs_erase_key(nvs, key);
        }
        nvs_commit(nvs);
        nvs_close(nvs);
    }
}

/* ---- HTTPS --------------------------------------------------------------------------- */

typedef struct {
    const char *method_name;  /* for logs only */
    esp_http_client_method_t method;
    const char *url;
    const char *content_type;
    const char *body;         /* in-memory body, or NULL */
    FILE *file;               /* or stream this file */
    long file_bytes;
    const char *extra_header_name, *extra_header_value;
    const char *extra_header2_name, *extra_header2_value;
    bool auth;
    char *location;           /* if set, receives the Location response header */
    size_t location_size;
} request_t;

/* Response headers only arrive through the event callback; keep the Location header. */
static esp_err_t on_http_event(esp_http_client_event_t *evt)
{
    const request_t *r = evt->user_data;
    if (evt->event_id == HTTP_EVENT_ON_HEADER && r->location && strcasecmp(evt->header_key, "Location") == 0) {
        strlcpy(r->location, evt->header_value, r->location_size);
    }
    return ESP_OK;
}

/* Performs a request and returns the HTTP status (or -1). The body is left in s_response. */
static int https(const request_t *r)
{
    if (r->location) {
        r->location[0] = '\0';
    }
    esp_http_client_config_t cfg = {
        .event_handler = on_http_event,
        .user_data = (void *)r,
        .url = r->url,
        .method = r->method,
        .timeout_ms = 30000,
        .buffer_size = 4096,
        .buffer_size_tx = 4096,
        .crt_bundle_attach = esp_crt_bundle_attach,
        .disable_auto_redirect = true,
    };
    s_response[0] = '\0';
    esp_http_client_handle_t c = esp_http_client_init(&cfg);
    if (!c) {
        return -1;
    }
    if (r->content_type) {
        esp_http_client_set_header(c, "Content-Type", r->content_type);
    }
    if (r->auth) {
        static char bearer[sizeof(s_access) + 8];
        snprintf(bearer, sizeof(bearer), "Bearer %s", s_access);
        esp_http_client_set_header(c, "Authorization", bearer);
    }
    if (r->extra_header_name) {
        esp_http_client_set_header(c, r->extra_header_name, r->extra_header_value);
    }
    if (r->extra_header2_name) {
        esp_http_client_set_header(c, r->extra_header2_name, r->extra_header2_value);
    }

    long length = r->file ? r->file_bytes : (r->body ? (long)strlen(r->body) : 0);
    int status = -1;
    if (esp_http_client_open(c, length) == ESP_OK) {
        bool ok = true;
        if (r->body) {
            ok = esp_http_client_write(c, r->body, length) == length;
        } else if (r->file) {
            size_t n;
            while (ok && (n = fread(s_chunk, 1, CHUNK, r->file)) > 0) {
                size_t sent = 0;
                while (ok && sent < n) {
                    int w = esp_http_client_write(c, (const char *)s_chunk + sent, n - sent);
                    ok = w > 0;
                    sent += ok ? w : 0;
                }
            }
        }
        if (ok && esp_http_client_fetch_headers(c) >= 0) {
            status = esp_http_client_get_status_code(c);
            int n = esp_http_client_read_response(c, s_response, sizeof(s_response) - 1);
            s_response[n > 0 ? n : 0] = '\0';
        }
    }
    esp_http_client_close(c);
    esp_http_client_cleanup(c);
    if (status != 200 && status != 201) {
        ESP_LOGW(TAG, "%s failed: HTTP %d %.200s", r->method_name, status, s_response);
    }
    return status;
}

static int post_form(const char *what, const char *url, const char *body)
{
    request_t r = {.method_name = what, .method = HTTP_METHOD_POST, .url = url,
                   .content_type = "application/x-www-form-urlencoded", .body = body};
    return https(&r);
}

static const char *json_str(const cJSON *json, const char *key)
{
    const cJSON *item = cJSON_GetObjectItemCaseSensitive(json, key);
    return cJSON_IsString(item) ? item->valuestring : NULL;
}

/* ---- sign-in ------------------------------------------------------------------------- */

static void clear_sign_in(void)
{
    s_device_code[0] = '\0';
    g_app.auth_code[0] = '\0';
    g_app.auth_url[0] = '\0';
}

static void start_sign_in(void)
{
    char body[sizeof(s_client_id) + 128];
    snprintf(body, sizeof(body), "client_id=%s&scope=%s", s_client_id, SCOPE);
    if (post_form("device code", DEVICE_CODE_URL, body) != 200) {
        app_message("Google sign-in failed - check client ID");
        return;
    }
    cJSON *json = cJSON_Parse(s_response);
    const char *device_code = json_str(json, "device_code");
    const char *user_code = json_str(json, "user_code");
    const char *url = json_str(json, "verification_url");
    if (device_code && user_code) {
        strlcpy(s_device_code, device_code, sizeof(s_device_code));
        strlcpy(g_app.auth_url, url ? url : "google.com/device", sizeof(g_app.auth_url));
        strlcpy(g_app.auth_code, user_code, sizeof(g_app.auth_code));
        cJSON *interval = cJSON_GetObjectItem(json, "interval");
        cJSON *expires = cJSON_GetObjectItem(json, "expires_in");
        s_poll_interval_s = cJSON_IsNumber(interval) ? interval->valueint : 5;
        s_device_expires_us = now_us() + (cJSON_IsNumber(expires) ? expires->valueint : 1800) * 1000000LL;
        s_next_poll_us = now_us() + s_poll_interval_s * 1000000LL;
        ESP_LOGI(TAG, "Sign in at %s with code %s", g_app.auth_url, g_app.auth_code);
    }
    cJSON_Delete(json);
}

static bool store_tokens(cJSON *json)
{
    const char *access = json_str(json, "access_token");
    const char *refresh = json_str(json, "refresh_token");
    cJSON *expires = cJSON_GetObjectItem(json, "expires_in");
    if (!access) {
        return false;
    }
    strlcpy(s_access, access, sizeof(s_access));
    /* Renew a minute early so an upload never starts with a nearly expired token. */
    s_access_expires_us = now_us() + ((cJSON_IsNumber(expires) ? expires->valueint : 3600) - 60) * 1000000LL;
    if (refresh) {
        strlcpy(s_refresh, refresh, sizeof(s_refresh));
        nvs_save("refresh", s_refresh);
    }
    return true;
}

static void poll_sign_in(void)
{
    if (now_us() < s_next_poll_us) {
        return;
    }
    if (now_us() > s_device_expires_us) {
        clear_sign_in();  /* code expired; a new one is requested next time */
        return;
    }
    char body[sizeof(s_client_id) + sizeof(s_client_secret) + sizeof(s_device_code) + 128];
    snprintf(body, sizeof(body),
             "client_id=%s&client_secret=%s&device_code=%s"
             "&grant_type=urn%%3Aietf%%3Aparams%%3Aoauth%%3Agrant-type%%3Adevice_code",
             s_client_id, s_client_secret, s_device_code);
    post_form("sign-in poll", TOKEN_URL, body);
    cJSON *json = cJSON_Parse(s_response);
    const char *error = json_str(json, "error");
    if (store_tokens(json)) {
        clear_sign_in();
        app_message("Google Drive connected");
        ESP_LOGI(TAG, "Signed in");
    } else if (error && strcmp(error, "slow_down") == 0) {
        s_poll_interval_s += 5;
    } else if (error && strcmp(error, "authorization_pending") != 0) {
        app_message("Google sign-in: %s", error);
        clear_sign_in();
    }
    cJSON_Delete(json);
    s_next_poll_us = now_us() + s_poll_interval_s * 1000000LL;
}

static bool refresh_access(void)
{
    char body[sizeof(s_client_id) + sizeof(s_client_secret) + sizeof(s_refresh) + 128];
    snprintf(body, sizeof(body), "client_id=%s&client_secret=%s&refresh_token=%s&grant_type=refresh_token",
             s_client_id, s_client_secret, s_refresh);
    int status = post_form("token refresh", TOKEN_URL, body);
    cJSON *json = cJSON_Parse(s_response);
    bool ok = status == 200 && store_tokens(json);
    const char *error = json_str(json, "error");
    if (!ok && error && strcmp(error, "invalid_grant") == 0) {
        /* Access was removed in the Google account, or expired: sign in again. */
        s_refresh[0] = '\0';
        nvs_save("refresh", "");
        app_message("Google sign-in expired - sign in again");
    }
    cJSON_Delete(json);
    return ok;
}

/* ---- folder -------------------------------------------------------------------------- */

static bool find_or_create_folder(void)
{
    if (s_folder[0]) {
        return true;
    }
    nvs_load("folder", s_folder, sizeof(s_folder));
    if (s_folder[0]) {
        /* Make sure it still exists and wasn't moved to the bin. */
        char url[256];
        snprintf(url, sizeof(url), FILES_URL "/%s?fields=trashed", s_folder);
        request_t r = {.method_name = "folder check", .method = HTTP_METHOD_GET, .url = url, .auth = true};
        int status = https(&r);
        if (status == 200) {
            cJSON *json = cJSON_Parse(s_response);
            bool trashed = cJSON_IsTrue(cJSON_GetObjectItem(json, "trashed"));
            cJSON_Delete(json);
            if (!trashed) {
                return true;
            }
        }
        if (status < 400 || status >= 500) {
            s_folder[0] = '\0';
            return false;  /* network or server trouble; try again later */
        }
        /* 4xx: deleted, or belongs to a different account after switching: make a new one. */
        s_folder[0] = '\0';
    }

    cJSON *meta = cJSON_CreateObject();
    cJSON_AddStringToObject(meta, "name", CONFIG_VREC_DRIVE_FOLDER);
    cJSON_AddStringToObject(meta, "mimeType", "application/vnd.google-apps.folder");
    char *body = cJSON_PrintUnformatted(meta);
    cJSON_Delete(meta);
    request_t r = {.method_name = "create folder", .method = HTTP_METHOD_POST, .url = FILES_URL "?fields=id",
                   .content_type = "application/json; charset=UTF-8", .body = body, .auth = true};
    int status = https(&r);
    cJSON_free(body);
    if (status != 200) {
        return false;
    }
    cJSON *json = cJSON_Parse(s_response);
    const char *id = json_str(json, "id");
    if (id) {
        strlcpy(s_folder, id, sizeof(s_folder));
        nvs_save("folder", s_folder);
        ESP_LOGI(TAG, "Created Drive folder \"%s\"", CONFIG_VREC_DRIVE_FOLDER);
    }
    cJSON_Delete(json);
    return s_folder[0] != '\0';
}

/* ---- account ------------------------------------------------------------------------- */

/* Which Google account the recorder uploads to, for showing on screen. */
static void fetch_account(void)
{
    request_t r = {.method_name = "account", .method = HTTP_METHOD_GET,
                   .url = "https://www.googleapis.com/drive/v3/about?fields=user(emailAddress)", .auth = true};
    if (https(&r) != 200) {
        return;
    }
    cJSON *json = cJSON_Parse(s_response);
    const char *email = json_str(cJSON_GetObjectItem(json, "user"), "emailAddress");
    if (email) {
        strlcpy(g_app.drive_account, email, sizeof(g_app.drive_account));
        ESP_LOGI(TAG, "Uploading to the Google account %s", email);
    }
    cJSON_Delete(json);
}

static atomic_int s_sign_out_request;  /* 0 none, 1 sign out, 2 sign out and re-upload */

void drive_sign_out(bool reupload)
{
    atomic_store(&s_sign_out_request, reupload ? 2 : 1);
}

/* Put recordings that were already uploaded back in the upload queue. */
void uploads_requeue_all(void)
{
    DIR *dir = opendir(SENT_DIR);
    if (!dir) {
        return;
    }
    struct dirent *e;
    char from[300], to[300];
    int count = 0;
    while ((e = readdir(dir)) != NULL) {
        if (e->d_type != DT_REG) {
            continue;
        }
        snprintf(from, sizeof(from), SENT_DIR "/%s", e->d_name);
        snprintf(to, sizeof(to), REC_DIR "/%s", e->d_name);
        if (rename(from, to) == 0) {
            count++;
        }
    }
    closedir(dir);
    ESP_LOGI(TAG, "%d recordings queued to upload again", count);
}

static void do_sign_out(int request)
{
    if (s_refresh[0]) {
        /* Tell Google to forget this sign-in too; harmless if it fails. */
        char body[600];
        snprintf(body, sizeof(body), "token=%s", s_refresh);
        post_form("revoke", "https://oauth2.googleapis.com/revoke", body);
    }
    s_refresh[0] = s_access[0] = s_folder[0] = '\0';
    s_access_expires_us = 0;
    g_app.drive_account[0] = '\0';
    nvs_save("refresh", "");
    nvs_save("folder", "");
    clear_sign_in();
    if (request == 2) {
        uploads_requeue_all();
    }
    app_message("Google Drive disconnected");
}

/* ---- public -------------------------------------------------------------------------- */

bool drive_tick(void)
{
    static bool loaded;
    if (!loaded) {
        nvs_load("refresh", s_refresh, sizeof(s_refresh));
        secret_get(SECRET_GOOGLE_CLIENT_ID, s_client_id, sizeof(s_client_id));
        secret_get(SECRET_GOOGLE_CLIENT_SECRET, s_client_secret, sizeof(s_client_secret));
        loaded = true;
    }
    int request = atomic_exchange(&s_sign_out_request, 0);
    if (request) {
        do_sign_out(request);
    }
    if (!s_client_id[0] || !s_client_secret[0]) {
        static bool warned;
        if (!warned) {
            app_message("Google client not set - see README (secret set)");
            warned = true;
        }
        return false;
    }
    /* Certificates can't be checked until the clock has been set from the internet. */
    time_t now = time(NULL);
    struct tm tm;
    localtime_r(&now, &tm);
    if (tm.tm_year + 1900 < 2025) {
        return false;
    }

    if (!s_refresh[0]) {
        if (!s_device_code[0]) {
            start_sign_in();
        } else {
            poll_sign_in();
        }
        if (!s_refresh[0]) {
            return false;
        }
    }
    if (now_us() >= s_access_expires_us && !refresh_access()) {
        return false;
    }
    if (!g_app.drive_account[0]) {
        fetch_account();
    }
    return find_or_create_folder();
}

bool drive_upload(const char *path, const char *name, const char *recorded_at)
{
    struct stat st;
    if (stat(path, &st) != 0) {
        return false;
    }
    char drive_name[160], size_text[24];
    size_t name_len = strlen(name);
    const char *type = name_len > 4 && strcasecmp(name + name_len - 4, ".csv") == 0 ? "text/csv" : "audio/wav";
    snprintf(drive_name, sizeof(drive_name), "%s_%s", CONFIG_VREC_DEVICE_NAME, name);
    snprintf(size_text, sizeof(size_text), "%ld", (long)st.st_size);

    /* 1. Start a resumable upload with the file's name and folder. */
    cJSON *meta = cJSON_CreateObject();
    cJSON_AddStringToObject(meta, "name", drive_name);
    cJSON_AddStringToObject(meta, "mimeType", type);
    cJSON_AddItemToObject(meta, "parents", cJSON_CreateStringArray((const char *[]){s_folder}, 1));
    if (recorded_at && recorded_at[0]) {
        /* Show the recording time (local, with its offset) as the file's date in Drive, and in its description. */
        cJSON_AddStringToObject(meta, "createdTime", recorded_at);
        cJSON_AddStringToObject(meta, "modifiedTime", recorded_at);
        struct tm t = {0};
        char description[128], zone[8];
        if (sscanf(recorded_at, "%4d-%2d-%2dT%2d:%2d:%2d", &t.tm_year, &t.tm_mon, &t.tm_mday,
                   &t.tm_hour, &t.tm_min, &t.tm_sec) == 6) {
            t.tm_year -= 1900;
            t.tm_mon -= 1;
            t.tm_isdst = -1;
            mktime(&t);
            strftime(zone, sizeof(zone), "%Z", &t);
            if (strstr(recorded_at, "+05:30")) {
                strlcpy(zone, "IST", sizeof(zone));  /* a file named before the switch to Mountain time */
            }
            strftime(description, sizeof(description), "Recorded %d %b %Y, %H:%M:%S ", &t);
            strlcat(description, zone, sizeof(description));
            /* The Mac files downloads by the device's time zone: it reads this. */
            strlcat(description, "; device time zone ", sizeof(description));
            strlcat(description, timezone_current()->iana, sizeof(description));
            cJSON_AddStringToObject(meta, "description", description);
        }
    }
    char *body = cJSON_PrintUnformatted(meta);
    cJSON_Delete(meta);
    static char session[1024];
    request_t start = {.method_name = "start upload", .method = HTTP_METHOD_POST, .url = UPLOAD_URL,
                       .content_type = "application/json; charset=UTF-8", .body = body, .auth = true,
                       .extra_header_name = "X-Upload-Content-Type", .extra_header_value = type,
                       .extra_header2_name = "X-Upload-Content-Length", .extra_header2_value = size_text,
                       .location = session, .location_size = sizeof(session)};
    int status = https(&start);
    cJSON_free(body);
    if (status == 401) {
        s_access_expires_us = 0;  /* token rejected; renew before the next try */
    }
    if (status != 200 || !session[0]) {
        if (status == 200) {
            ESP_LOGW(TAG, "Drive didn't return an upload address");
        }
        return false;
    }

    /* 2. Send the audio. */
    FILE *f = fopen(path, "rb");
    if (!f) {
        return false;
    }
    request_t send = {.method_name = "upload", .method = HTTP_METHOD_PUT, .url = session,
                      .content_type = type, .file = f, .file_bytes = st.st_size};
    status = https(&send);
    fclose(f);
    if (status == 200 || status == 201) {
        ESP_LOGI(TAG, "Uploaded %s to Drive (%ld bytes)", drive_name, (long)st.st_size);
        return true;
    }
    return false;
}

#endif
