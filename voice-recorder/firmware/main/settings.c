/* Settings that can be changed on the device or over USB without rebuilding. Values are
 * kept in flash; the firmware's menuconfig values are only the starting defaults. */
#include <string.h>

#include "nvs.h"

#include "app.h"

static setting_t s_settings[SET_COUNT] = {
    [SET_FILE_MINUTES] = {"file-minutes", "New file every", "min", 1, 120, 5, CONFIG_VREC_FILE_MINUTES},
    [SET_MIC_GAIN] = {"mic-gain", "Mic gain", "dB", 0, 37, 3, CONFIG_VREC_MIC_GAIN_DB},
    [SET_SCREEN_TIMEOUT] = {"screen-timeout", "Screen off after", "s", 0, 600, 15, CONFIG_VREC_SCREEN_TIMEOUT_S},
    [SET_VOLUME] = {"volume", "Speaker volume", "%", 0, 100, 10, 90},
    [SET_BOOST] = {"boost", "Speaker boost", "dB", 0, 12, 3, 0},
    [SET_NOISE_SUPPRESSION] = {"noise-suppression", "Noise suppression", "", 0, 1, 1, 1},
    [SET_AUTO_GAIN] = {"auto-gain", "Auto gain", "", 0, 1, 1, 1},
    /* Pauses longer than this aren't saved; 0 saves everything. */
    [SET_SKIP_SILENCE] = {"skip-silence", "Skip silence after", "s", 0, 60, 1, 5},
    /* How much auto gain may lift quiet speech. */
    [SET_AUTO_GAIN_MAX] = {"auto-gain-max", "Auto gain up to", "dB", 3, 30, 3, 18},
};

/* NVS keys are limited to 15 characters, so they're stored by number. */
static void nvs_key(int id, char *out)
{
    out[0] = 's';
    out[1] = (char)('0' + id);
    out[2] = '\0';
}

void settings_load(void)
{
    nvs_handle_t nvs;
    bool open = nvs_open("settings", NVS_READONLY, &nvs) == ESP_OK;
    for (int id = 0; id < SET_COUNT; id++) {
        int32_t value = s_settings[id].fallback;
        char key[4];
        nvs_key(id, key);
        if (open) {
            nvs_get_i32(nvs, key, &value);
        }
        atomic_store(&s_settings[id].value, value);
    }
    if (open) {
        nvs_close(nvs);
    }
}

int setting_get(int id)
{
    return atomic_load(&s_settings[id].value);
}

int setting_set(int id, int value)
{
    setting_t *s = &s_settings[id];
    value = value < s->min ? s->min : value > s->max ? s->max : value;
    atomic_store(&s->value, value);
    nvs_handle_t nvs;
    if (nvs_open("settings", NVS_READWRITE, &nvs) == ESP_OK) {
        char key[4];
        nvs_key(id, key);
        nvs_set_i32(nvs, key, value);
        nvs_commit(nvs);
        nvs_close(nvs);
    }
    return value;
}

const setting_t *setting_info(int id)
{
    return &s_settings[id];
}

int setting_find(const char *name)
{
    for (int id = 0; id < SET_COUNT; id++) {
        if (strcmp(s_settings[id].name, name) == 0) {
            return id;
        }
    }
    return -1;
}

/* One volume control covering both: volume up to 100%, then boost above that. */
void volume_step(int direction)
{
    int volume = setting_get(SET_VOLUME), boost = setting_get(SET_BOOST);
    if (direction > 0) {
        if (volume < 100) {
            setting_set(SET_VOLUME, volume + 10);
        } else {
            setting_set(SET_BOOST, boost + 3);
        }
    } else {
        if (boost > 0) {
            setting_set(SET_BOOST, boost - 3);
        } else {
            setting_set(SET_VOLUME, volume - 10);
        }
    }
}
