/* Settings that can be changed on the device or over USB without rebuilding. Values are
 * kept in flash; the firmware's menuconfig values are only the starting defaults. */
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <time.h>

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
    /* Seconds between GPS log lines; 1 = continuous, 0 = off. Logged even when not recording. */
    [SET_GPS_LOG] = {"gps-log", "GPS log every", "s", 0, 300, 10, 60},
    /* Index into s_zones; the starting value comes from menuconfig (see settings_load). */
    [SET_TIMEZONE] = {"timezone", "Time zone", "", 0, 0, 1, 1},
    /* Seconds between live position reports to the device tracker over Wi-Fi; 0 = off. */
    [SET_LIVE_REPORT] = {"live-report", "Live position every", "s", 0, 600, 30, 60},
};

/* POSIX rules include daylight saving: US zones change on the 2nd Sunday of March and the 1st
 * Sunday of November. Arizona and Hawaii don't change. */
static const timezone_t s_zones[] = {
    {"hawaii", "Hawaii", "HST10", "Pacific/Honolulu"},
    {"alaska", "Alaska", "AKST9AKDT,M3.2.0,M11.1.0", "America/Anchorage"},
    {"pacific", "Pacific", "PST8PDT,M3.2.0,M11.1.0", "America/Los_Angeles"},
    {"arizona", "Arizona", "MST7", "America/Phoenix"},
    {"mountain", "Mountain", "MST7MDT,M3.2.0,M11.1.0", "America/Denver"},
    {"central", "Central", "CST6CDT,M3.2.0,M11.1.0", "America/Chicago"},
    {"eastern", "Eastern", "EST5EDT,M3.2.0,M11.1.0", "America/New_York"},
    {"utc", "UTC", "UTC0", "UTC"},
    {"uk", "UK", "GMT0BST,M3.5.0/1,M10.5.0", "Europe/London"},
    {"central-europe", "C. Europe", "CET-1CEST,M3.5.0,M10.5.0/3", "Europe/Berlin"},
    {"india", "India", "IST-5:30", "Asia/Kolkata"},
    {"japan", "Japan", "JST-9", "Asia/Tokyo"},
    {"sydney", "Sydney", "AEST-10AEDT,M10.1.0,M4.1.0/3", "Australia/Sydney"},
};
#define ZONES (int)(sizeof(s_zones) / sizeof(s_zones[0]))

int timezone_count(void)
{
    return ZONES;
}

const timezone_t *timezone_get(int index)
{
    return &s_zones[index < 0 || index >= ZONES ? 0 : index];
}

int timezone_find(const char *text)
{
    for (int i = 0; i < ZONES; i++) {
        if (strcasecmp(text, s_zones[i].name) == 0 || strcasecmp(text, s_zones[i].label) == 0 ||
            strcasecmp(text, s_zones[i].iana) == 0 || strcmp(text, s_zones[i].posix) == 0) {
            return i;
        }
    }
    char *end;
    long n = strtol(text, &end, 10);
    return *text && !*end && n >= 0 && n < ZONES ? (int)n : -1;
}

const timezone_t *timezone_current(void)
{
    return timezone_get(setting_get(SET_TIMEZONE));
}

void timezone_apply(void)
{
    setenv("TZ", timezone_current()->posix, 1);
    tzset();
}

/* NVS keys are limited to 15 characters, so they're stored by number. */
static void nvs_key(int id, char *out)
{
    out[0] = 's';
    out[1] = (char)('0' + id);
    out[2] = '\0';
}

void settings_load(void)
{
    s_settings[SET_TIMEZONE].max = ZONES - 1;
    int zone = timezone_find(CONFIG_VREC_TIMEZONE);
    s_settings[SET_TIMEZONE].fallback = zone >= 0 ? zone : timezone_find("mountain");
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
    timezone_apply();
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
    if (id == SET_TIMEZONE) {
        timezone_apply();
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
