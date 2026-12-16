/* Device secrets: Wi-Fi networks and passwords, the Mac upload token, the Google client and
 * (Project Alpha) the tracker token.
 *
 * They are not compiled into the firmware image, where anyone who reads the flash chip would
 * find them. They live in NVS (namespace "secrets"), which is encrypted with a key kept in the
 * flash-encrypted nvs_keys partition (sdkconfig.defaults, README "Flash and NVS encryption").
 * They are set over USB with "secret set NAME VALUE" (tools/provision_secrets.py sends them from
 * secrets.defaults), and their values are never printed.
 */
#include <stdio.h>
#include <string.h>

#include "esp_log.h"
#include "nvs.h"

#include "app.h"

static const char *TAG = "secrets";

typedef struct {
    const char *name;  /* used in USB commands; NULL if this firmware doesn't use it */
    const char *key;   /* NVS key (at most 15 characters) */
    const char *kconfig;  /* where the value comes from in secrets.defaults */
    size_t max;        /* longest value the firmware can use */
} secret_def_t;

static const secret_def_t s_defs[SECRET_COUNT] = {
    [SECRET_WIFI1_SSID] = {"wifi1-ssid", "wifi1_ssid", "CONFIG_VREC_WIFI_SSID", 32},
    [SECRET_WIFI1_PASSWORD] = {"wifi1-password", "wifi1_pass", "CONFIG_VREC_WIFI_PASSWORD", 64},
    [SECRET_WIFI2_SSID] = {"wifi2-ssid", "wifi2_ssid", "CONFIG_VREC_WIFI2_SSID", 32},
    [SECRET_WIFI2_PASSWORD] = {"wifi2-password", "wifi2_pass", "CONFIG_VREC_WIFI2_PASSWORD", 64},
    [SECRET_WIFI3_SSID] = {"wifi3-ssid", "wifi3_ssid", "CONFIG_VREC_WIFI3_SSID", 32},
    [SECRET_WIFI3_PASSWORD] = {"wifi3-password", "wifi3_pass", "CONFIG_VREC_WIFI3_PASSWORD", 64},
    [SECRET_UPLOAD_TOKEN] = {"upload-token", "upload_token", "CONFIG_VREC_UPLOAD_TOKEN", 128},
    [SECRET_GOOGLE_CLIENT_ID] = {"google-client-id", "g_client_id", "CONFIG_VREC_GOOGLE_CLIENT_ID", 159},
    [SECRET_GOOGLE_CLIENT_SECRET] = {"google-client-secret", "g_client_sec", "CONFIG_VREC_GOOGLE_CLIENT_SECRET", 95},
#if CONFIG_VREC_TRACKER_ENABLE
    [SECRET_TRACKER_TOKEN] = {"tracker-token", "tracker_token", "CONFIG_VREC_TRACKER_TOKEN", 128},
#endif
};

bool secret_get(int id, char *out, size_t size)
{
    out[0] = '\0';
    nvs_handle_t nvs;
    if (id < 0 || id >= SECRET_COUNT || !s_defs[id].name || nvs_open("secrets", NVS_READONLY, &nvs) != ESP_OK) {
        return false;
    }
    size_t len = size;
    if (nvs_get_str(nvs, s_defs[id].key, out, &len) != ESP_OK) {
        out[0] = '\0';
    }
    nvs_close(nvs);
    return out[0] != '\0';
}

int secret_find(const char *name)
{
    for (int id = 0; id < SECRET_COUNT; id++) {
        if (s_defs[id].name && strcmp(name, s_defs[id].name) == 0) {
            return id;
        }
    }
    return -1;
}

bool secret_set(int id, const char *value)
{
    nvs_handle_t nvs;
    if (id < 0 || id >= SECRET_COUNT || !s_defs[id].name || nvs_open("secrets", NVS_READWRITE, &nvs) != ESP_OK) {
        return false;
    }
    if (strlen(value) > s_defs[id].max) {
        nvs_close(nvs);
        ESP_LOGW(TAG, "%s is too long (at most %u characters)", s_defs[id].name, (unsigned)s_defs[id].max);
        return false;
    }
    esp_err_t err;
    if (value[0]) {
        err = nvs_set_str(nvs, s_defs[id].key, value);
    } else {
        err = nvs_erase_key(nvs, s_defs[id].key);
        if (err == ESP_ERR_NVS_NOT_FOUND) {
            err = ESP_OK;
        }
    }
    if (err == ESP_OK) {
        err = nvs_commit(nvs);
    }
    nvs_close(nvs);
    return err == ESP_OK;
}

/* Lists which secrets are set, never their values. */
void secret_report(void)
{
#if !CONFIG_NVS_ENCRYPTION
    ESP_LOGW(TAG, "NVS encryption is off in this build: these secrets can be read from the flash chip");
#endif
    char value[160];
    for (int id = 0; id < SECRET_COUNT; id++) {
        if (!s_defs[id].name) {
            continue;  /* not used by this firmware */
        }
        bool set = secret_get(id, value, sizeof(value));
        ESP_LOGI(TAG, "SECRET %-20s %s (%s)", s_defs[id].name, set ? "set" : "not set", s_defs[id].kconfig);
    }
    memset(value, 0, sizeof(value));
}
