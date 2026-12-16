#pragma once

#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>

#include "esp_codec_dev.h"

/* Project Alpha keeps everything under /sdcard/alpha, so a card moved from another
 * recorder keeps that recorder's files (in /sdcard/rec) untouched and separate. */
#define REC_DIR "/sdcard/alpha"
#define SENT_DIR "/sdcard/alpha/sent"
#define GPS_DIR "/sdcard/alpha/gps"
#define GPS_SENT_DIR "/sdcard/alpha/gps/sent"
/* A day's GPS log, named by the local date and zone: GPS-20261207-MST.csv. Each file is
 * named by the zone in force when it was started (MST, MDT, PST, IST...), so a daylight-saving
 * change or a new time zone setting starts a new file; each row carries its own offset. */
#define GPS_LOG_NAME "GPS-%Y%m%d-%Z.csv"
#define SAMPLE_RATE 16000
#define WAV_HEADER_BYTES 44

enum { VOICE_IDLE, VOICE_WAITING, VOICE_SAVING };

/* Live status shared between the recorder, player, uploader and screen. */
typedef struct {
    atomic_bool sd_ok;
    atomic_bool recording;
    atomic_int rec_seconds;      /* length of the current recording session */
    atomic_int level;            /* microphone level 0-100 */
    atomic_int mic_dbfs;         /* raw microphone loudness, last few seconds (dBFS) */
    atomic_int speech_dbfs;      /* loudness of saved speech after processing (dBFS) */
    atomic_int voice_state;      /* VOICE_IDLE / VOICE_WAITING / VOICE_SAVING */
    atomic_int saved_seconds;    /* audio actually saved this session (silences skipped) */
    atomic_bool playing;
    atomic_int play_ms;          /* position in the file being played */
    atomic_int play_total_ms;
    atomic_bool wifi_ok;
    atomic_bool server_ok;       /* upload destination (Drive or Mac) reachable and ready */
    char wifi_name[33];          /* network currently joined */
    char auth_url[48];           /* Google sign-in in progress: where to go ... */
    char auth_code[24];          /* ... and the code to enter there (empty = not signing in) */
    char drive_account[64];      /* Google account uploads go to */
    atomic_int pending;          /* finished files waiting to upload */
    atomic_int uploaded;         /* files uploaded since power-on */
    atomic_int sd_free_mb;
    atomic_int battery_pct;      /* 0-100, or -1 with no battery */
    atomic_int battery_mv;
    atomic_bool charging;
    atomic_bool usb_power;
    char last_recording[96];     /* path of the newest finished recording */
    char playing_path[96];
    char message[64];            /* last error or notice, shown on screen for a while */
    atomic_llong message_ms;     /* when the message was set */
} app_state_t;

extern app_state_t g_app;

void app_message(const char *fmt, ...);

/* The speaker and microphones share one audio bus, so only one of recording and
 * playback can hold it. audio_acquire returns false if the hardware failed to start. */
void audio_init(void);
bool audio_acquire(esp_codec_dev_handle_t *mic, esp_codec_dev_handle_t *speaker);
void audio_release(void);

void recorder_start_task(void);
void recorder_toggle(void);
void recorder_stop_wait(void);  /* stop recording and wait until the file is closed */

void player_start_task(void);
void player_play(const char *path);
void player_stop(void);       /* stops and waits up to half a second */
void player_stop_soon(void);  /* asks playback to stop without waiting */

void uploader_start_task(void);

/* Google Drive (drive.c). drive_tick advances sign-in and returns true once uploads can
 * start. drive_upload returns true when Drive has the complete file. */
bool drive_tick(void);
bool drive_upload(const char *path, const char *name, const char *recorded_at);
/* Disconnect Google Drive so a different account can sign in; optionally upload the
 * recordings already sent again, to the new account. */
void drive_sign_out(bool reupload);
/* Queue every recording already uploaded to be uploaded again. */
void uploads_requeue_all(void);

/* Device secrets in encrypted NVS, never compiled in (secrets.c). Set over USB with
 * "secret set NAME VALUE"; values are never printed. */
enum { SECRET_WIFI1_SSID, SECRET_WIFI1_PASSWORD, SECRET_WIFI2_SSID, SECRET_WIFI2_PASSWORD,
       SECRET_WIFI3_SSID, SECRET_WIFI3_PASSWORD, SECRET_UPLOAD_TOKEN, SECRET_GOOGLE_CLIENT_ID,
       SECRET_GOOGLE_CLIENT_SECRET, SECRET_TRACKER_TOKEN, SECRET_COUNT };
bool secret_get(int id, char *out, size_t size);  /* false (and out empty) if not set */
bool secret_set(int id, const char *value);       /* an empty value removes it */
int secret_find(const char *name);                /* -1 if unknown */
void secret_report(void);                         /* which are set, never the values */

/* Settings changeable without rebuilding (settings.c). */
enum { SET_FILE_MINUTES, SET_MIC_GAIN, SET_SCREEN_TIMEOUT, SET_VOLUME, SET_BOOST,
       SET_NOISE_SUPPRESSION, SET_AUTO_GAIN, SET_SKIP_SILENCE, SET_AUTO_GAIN_MAX, SET_GPS_LOG, SET_TIMEZONE, SET_LIVE_REPORT, SET_COUNT };
typedef struct {
    const char *name;   /* used in USB commands */
    const char *label;  /* shown on screen */
    const char *unit;
    int min, max, step;
    int fallback;       /* starting value until changed */
    atomic_int value;
} setting_t;
void settings_load(void);
int setting_get(int id);
int setting_set(int id, int value);   /* clamps to the allowed range; returns the stored value */
const setting_t *setting_info(int id);
int setting_find(const char *name);   /* -1 if unknown */

/* Time zones the device can be set to (setting "timezone", value = index). The clock chip keeps
 * UTC; this decides the local time used for file names, the screen and the GPS log. */
typedef struct {
    const char *name;   /* USB: set timezone mountain */
    const char *label;  /* on screen */
    const char *posix;  /* TZ rules, including daylight saving */
    const char *iana;   /* told to the Mac with each upload, e.g. America/Denver */
} timezone_t;
int timezone_count(void);
const timezone_t *timezone_get(int index);
int timezone_find(const char *name_or_number);  /* -1 if unknown */
const timezone_t *timezone_current(void);
void timezone_apply(void);                       /* set the system time zone from the setting */
void volume_step(int direction);      /* +1/-1: volume to 100%, then boost */

/* Battery and real-time clock (power.c). */
void power_init(void);   /* also sets the clock from the clock chip */
void power_update(void); /* refresh battery readings */
void rtc_save(void);     /* store the current time in the clock chip */
void power_report(void); /* log charger and fuel-gauge settings */
void power_off(void);    /* switch the board off through the power chip; PWR switches it on */
void app_power_off(void); /* stop recording and playback cleanly, then power_off() */

/* GPS (gps.c): the LC76G, read over I2C. */
typedef struct {
    bool module_ok;       /* the module is answering */
    bool fix;             /* position valid now */
    double lat, lon;      /* last valid position, degrees */
    double alt_m, hdop, speed_kmh;
    int quality, sats_used, sats_view, best_snr;
    int64_t fix_ms;       /* when the last valid position came (ms since start), 0 = never */
    int first_fix_s;      /* seconds after start of the first fix */
    char utc[12];
    uint32_t bytes, sentences;
    uint32_t i2c_errors, empty_reads;  /* diagnostics: no answer / answered with nothing */
    uint8_t last_len[4];
} gps_info_t;
void gps_start(void);
void tracker_start(void);  /* live position reports to the Mac's device tracker (tracker.c) */
void gps_get(gps_info_t *out);
void gps_report(bool raw);
void gps_reset(void);
void gps_dump(const char *day);  /* print a day's log over USB */        /* pulse the module's reset line */  /* log the current state (and the last NMEA sentences) */

void ui_start(void);
void ui_wake(void);
