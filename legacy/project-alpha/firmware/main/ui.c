/* Round touchscreen with pages side by side (swipe between them):
 *   Power (swipe right from Record): switch the board off.
 *   Record (the start page): big record/stop button, level ring, Play last, status lines.
 *   Recordings: list of recordings on the card; tap to play, hold to delete.
 *   Settings.
 */
#include <dirent.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#include "bsp/display.h"
#include "bsp/esp-bsp.h"
#include "bsp/touch.h"
#include "esp_lv_adapter.h"
#include "esp_heap_caps.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "lvgl.h"

#include "app.h"

#define RED lv_color_hex(0xE53935)
#define DARK lv_color_hex(0x2A2A2A)
#define GREEN lv_color_hex(0x43A047)
#define GREY lv_color_hex(0x8A8A8A)
#define AMBER lv_color_hex(0xFFB300)
#define MESSAGE_SHOW_MS 15000
#define MAX_LISTED 100
#define SPLASH_MS 1500

LV_IMAGE_DECLARE(app_logo);

static lv_obj_t *s_tiles, *s_list_tile;
static lv_obj_t *s_ring, *s_button, *s_button_label, *s_clock, *s_elapsed, *s_rec_dot, *s_play_last;
static lv_obj_t *s_main_vol_down, *s_main_vol_up, *s_main_volume;
static lv_obj_t *s_wifi, *s_mac, *s_gps, *s_queue, *s_footer;
static lv_obj_t *s_list, *s_play_bar, *s_play_time, *s_stop_button, *s_msgbox;
static lv_obj_t *s_sign_in, *s_sign_in_url, *s_sign_in_code;

#if CONFIG_VREC_UPLOAD_DRIVE
#define DESTINATION LV_SYMBOL_UPLOAD " Drive"
#else
#define DESTINATION LV_SYMBOL_UPLOAD " Mac"
#endif
static char s_delete_path[96];
static bool s_screen_on = true;

static bool sign_in_showing(void);

/* ---- screen power -------------------------------------------------------------------- */

static void set_screen(bool on)
{
    if (on == s_screen_on) {
        return;
    }
    s_screen_on = on;
    if (on) {
        bsp_display_backlight_on();
    } else {
        bsp_display_backlight_off();
    }
}

/* A tap on a dark screen only wakes it. Returns true if the tap should be ignored. */
static bool tap_woke_screen(void)
{
    if (s_screen_on) {
        return false;
    }
    set_screen(true);
    return true;
}

static lv_obj_t *label(lv_obj_t *parent, const lv_font_t *font, lv_color_t color, lv_coord_t y)
{
    lv_obj_t *l = lv_label_create(parent);
    lv_obj_set_style_text_font(l, font, 0);
    lv_obj_set_style_text_color(l, color, 0);
    lv_obj_set_style_text_align(l, LV_TEXT_ALIGN_CENTER, 0);
    lv_obj_align(l, LV_ALIGN_CENTER, 0, y);
    lv_label_set_text(l, "");
    return l;
}

static lv_obj_t *round_button(lv_obj_t *parent, const char *text, lv_coord_t w, lv_coord_t h)
{
    lv_obj_t *b = lv_button_create(parent);
    lv_obj_set_size(b, w, h);
    lv_obj_set_style_radius(b, LV_RADIUS_CIRCLE, 0);
    lv_obj_set_style_shadow_width(b, 0, 0);
    lv_obj_set_style_bg_color(b, DARK, 0);
    lv_obj_t *l = lv_label_create(b);
    lv_obj_set_style_text_font(l, &lv_font_montserrat_20, 0);
    lv_label_set_text(l, text);
    lv_obj_center(l);
    return b;
}

/* ---- recordings list ----------------------------------------------------------------- */

typedef struct {
    char path[96];
    time_t mtime;
    long bytes;
    bool sent;
} entry_t;

static int newest_first(const void *a, const void *b)
{
    const entry_t *x = a, *y = b;
    if (x->mtime != y->mtime) {
        return x->mtime < y->mtime ? 1 : -1;
    }
    return -strcmp(x->path, y->path);
}

static int scan_dir(const char *dir_path, bool sent, entry_t *out, int count)
{
    DIR *dir = opendir(dir_path);
    if (!dir) {
        return count;
    }
    struct dirent *e;
    while (count < MAX_LISTED && (e = readdir(dir)) != NULL) {
        size_t len = strlen(e->d_name);
        if (e->d_type != DT_REG || len < 5 || strcasecmp(e->d_name + len - 4, ".wav") != 0) {
            continue;
        }
        entry_t *it = &out[count];
        if (snprintf(it->path, sizeof(it->path), "%s/%s", dir_path, e->d_name) >= (int)sizeof(it->path)) {
            continue;
        }
        struct stat st;
        if (stat(it->path, &st) != 0) {
            continue;
        }
        it->mtime = st.st_mtime;
        it->bytes = st.st_size;
        it->sent = sent;
        count++;
    }
    closedir(dir);
    return count;
}

/* "REC-20261115-145300.wav" -> "15 Nov 14:53"; undated files show their number. */
static void display_name(const char *path, char *out, size_t size)
{
    static const char *months[] = {"Jan", "Feb", "Mar", "Apr", "May", "Jun",
                                   "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"};
    const char *name = strrchr(path, '/') ? strrchr(path, '/') + 1 : path;
    int y, mo, d, h, mi, s, boot, seq;
    if (sscanf(name, "REC-%4d%2d%2d-%2d%2d%2d", &y, &mo, &d, &h, &mi, &s) == 6 && mo >= 1 && mo <= 12) {
        snprintf(out, size, "%d %s %02d:%02d", d, months[mo - 1], h, mi);
    } else if (sscanf(name, "REC-B%d-%d", &boot, &seq) == 2) {
        snprintf(out, size, "No date #%d-%d", boot, seq);
    } else {
        snprintf(out, size, "%.30s", name);
    }
}

static void free_user_data(lv_event_t *e)
{
    free(lv_event_get_user_data(e));
}

static void on_entry_clicked(lv_event_t *e)
{
    if (!tap_woke_screen()) {
        player_play(lv_event_get_user_data(e));
    }
}

/* ---- dialogs ------------------------------------------------------------------------- */

/* A full-screen question laid out for the round display: title and text near the top,
 * up to three large buttons stacked in the middle, all kept inside the circle. */
typedef void (*dialog_cb_t)(int choice);
static dialog_cb_t s_dialog_cb;

static void on_dialog_button(lv_event_t *e)
{
    int choice = (int)(intptr_t)lv_event_get_user_data(e);
    dialog_cb_t cb = s_dialog_cb;
    lv_obj_delete_async(s_msgbox);
    s_msgbox = NULL;
    s_dialog_cb = NULL;
    if (cb) {
        cb(choice);
    }
}

static void show_dialog(const char *title, const char *text, const char *const *buttons,
                        const lv_color_t *colors, int count, dialog_cb_t cb)
{
    s_dialog_cb = cb;
    s_msgbox = lv_obj_create(lv_layer_top());
    lv_obj_set_size(s_msgbox, lv_pct(100), lv_pct(100));
    lv_obj_set_style_bg_color(s_msgbox, lv_color_black(), 0);
    lv_obj_set_style_border_width(s_msgbox, 0, 0);
    lv_obj_set_style_radius(s_msgbox, 0, 0);
    lv_obj_set_scrollable(s_msgbox, false);

    lv_obj_t *t = label(s_msgbox, &lv_font_montserrat_28, lv_color_white(), -150);
    lv_label_set_text(t, title);
    lv_obj_t *body = label(s_msgbox, &lv_font_montserrat_20, GREY, -95);
    lv_obj_set_width(body, 320);
    lv_label_set_long_mode(body, LV_LABEL_LONG_WRAP);
    lv_label_set_text(body, text);
    lv_obj_align(body, LV_ALIGN_CENTER, 0, -95);

    for (int i = 0; i < count; i++) {
        lv_obj_t *b = lv_button_create(s_msgbox);
        lv_obj_set_size(b, 270, 58);
        lv_obj_align(b, LV_ALIGN_CENTER, 0, -10 + i * 70);
        lv_obj_set_style_radius(b, 29, 0);
        lv_obj_set_style_shadow_width(b, 0, 0);
        lv_obj_set_style_bg_color(b, colors[i], 0);
        lv_obj_t *l = lv_label_create(b);
        lv_obj_set_style_text_font(l, &lv_font_montserrat_20, 0);
        lv_label_set_text(l, buttons[i]);
        lv_obj_center(l);
        lv_obj_add_event_cb(b, on_dialog_button, LV_EVENT_CLICKED, (void *)(intptr_t)i);
    }
}

/* ---- deleting a recording ------------------------------------------------------------ */

static void rebuild_list(void);

static void on_delete_answer(int choice)
{
    if (choice == 0) {
        if (strcmp(g_app.playing_path, s_delete_path) == 0) {
            player_stop();
        }
        if (unlink(s_delete_path) != 0) {
            app_message("Couldn't delete - try again");
        }
        if (strcmp(g_app.last_recording, s_delete_path) == 0) {
            g_app.last_recording[0] = '\0';
        }
    }
    rebuild_list();
}

static void on_entry_long_pressed(lv_event_t *e)
{
    if (tap_woke_screen() || s_msgbox) {
        return;
    }
    strlcpy(s_delete_path, lv_event_get_user_data(e), sizeof(s_delete_path));
    char name[40];
    display_name(s_delete_path, name, sizeof(name));
    static const char *const buttons[] = {LV_SYMBOL_TRASH " Delete", "Cancel"};
    const lv_color_t colors[] = {RED, DARK};
    show_dialog("Delete recording?", name, buttons, colors, 2, on_delete_answer);
}

static void list_note(const char *text)
{
    lv_obj_t *l = lv_label_create(s_list);
    lv_obj_set_style_text_font(l, &lv_font_montserrat_20, 0);
    lv_obj_set_style_text_color(l, GREY, 0);
    lv_label_set_text(l, text);
}

static lv_obj_t *list_entry(const char *icon, const char *text)
{
    lv_obj_t *b = lv_button_create(s_list);
    lv_obj_set_width(b, lv_pct(100));
    lv_obj_set_height(b, LV_SIZE_CONTENT);
    lv_obj_set_style_bg_color(b, DARK, 0);
    lv_obj_set_style_shadow_width(b, 0, 0);
    lv_obj_set_style_pad_ver(b, 12, 0);
    lv_obj_t *l = lv_label_create(b);
    lv_obj_set_style_text_font(l, &lv_font_montserrat_20, 0);
    lv_label_set_text_fmt(l, "%s  %s", icon, text);
    return b;
}

static void rebuild_list(void)
{
    lv_obj_clean(s_list);
    if (!atomic_load(&g_app.sd_ok)) {
        list_note("No SD card");
        return;
    }
    entry_t *entries = heap_caps_malloc(sizeof(entry_t) * MAX_LISTED, MALLOC_CAP_SPIRAM);
    if (!entries) {
        return;
    }
    int n = scan_dir(REC_DIR, false, entries, 0);
    n = scan_dir(SENT_DIR, true, entries, n);
    qsort(entries, n, sizeof(entry_t), newest_first);
    if (n == 0) {
        list_note("No recordings yet");
    }
    for (int i = 0; i < n; i++) {
        char name[40], text[64];
        display_name(entries[i].path, name, sizeof(name));
        int secs = (int)((entries[i].bytes - WAV_HEADER_BYTES) / (2 * SAMPLE_RATE));
        snprintf(text, sizeof(text), "%s   %d:%02d", name, secs / 60, secs % 60);
        /* Tick = already on the Mac; up arrow = waiting to upload. */
        lv_obj_t *b = list_entry(entries[i].sent ? LV_SYMBOL_OK : LV_SYMBOL_UPLOAD, text);
        char *path = strdup(entries[i].path);
        lv_obj_add_event_cb(b, on_entry_clicked, LV_EVENT_SHORT_CLICKED, path);
        lv_obj_add_event_cb(b, on_entry_long_pressed, LV_EVENT_LONG_PRESSED, path);
        lv_obj_add_event_cb(b, free_user_data, LV_EVENT_DELETE, path);
    }
    free(entries);
}

static void on_page_changed(lv_event_t *e)
{
    /* Changing page stops playback, without making the swipe wait for it. */
    player_stop_soon();
    if (lv_tileview_get_tile_active(s_tiles) == s_list_tile) {
        rebuild_list();
    }
    /* Redraw the whole page so nothing from the previous one is left on screen. */
    lv_obj_invalidate(lv_screen_active());
}

/* ---- Google account ------------------------------------------------------------------ */

#if CONFIG_VREC_UPLOAD_DRIVE
static void on_account_answer(int choice)
{
    if (choice < 2) {  /* 0 switch + re-upload, 1 switch, 2 cancel */
        drive_sign_out(choice == 0);
    }
}

/* Hold "Drive" on the record page: show the connected account and offer to switch. */
static void on_account_long_pressed(lv_event_t *e)
{
    if (tap_woke_screen() || s_msgbox) {
        return;
    }
    char text[128];
    if (g_app.drive_account[0]) {
        snprintf(text, sizeof(text), "Uploading to %s", g_app.drive_account);
    } else {
        snprintf(text, sizeof(text), "Not connected yet");
    }
    static const char *const buttons[] = {"Switch + resend all", "Switch account", "Cancel"};
    const lv_color_t colors[] = {RED, DARK, DARK};
    show_dialog("Google Drive", text, buttons, colors, 3, on_account_answer);
}
#endif

/* ---- buttons ------------------------------------------------------------------------- */

static void on_record(lv_event_t *e)
{
    if (!tap_woke_screen()) {
        recorder_toggle();
    }
}

static void on_play_last(lv_event_t *e)
{
    if (tap_woke_screen()) {
        return;
    }
    if (atomic_load(&g_app.playing)) {
        player_stop();
    } else if (g_app.last_recording[0]) {
        player_play(g_app.last_recording);
    }
}

static void on_stop(lv_event_t *e)
{
    if (!tap_woke_screen()) {
        player_stop();
    }
}

static void on_volume(lv_event_t *e)
{
    if (!tap_woke_screen()) {
        volume_step((int)(intptr_t)lv_event_get_user_data(e));
    }
}

/* "Vol 80%" or, above full volume, "Vol 100% +6 dB". */
static void volume_text(char *out, size_t size)
{
    int boost = setting_get(SET_BOOST);
    if (boost > 0) {
        snprintf(out, size, "Vol 100%% +%d dB", boost);
    } else {
        snprintf(out, size, "Vol %d%%", setting_get(SET_VOLUME));
    }
}

/* ---- settings page ------------------------------------------------------------------- */

static const int s_page_settings[] = {SET_NOISE_SUPPRESSION, SET_AUTO_GAIN, SET_AUTO_GAIN_MAX, SET_GPS_LOG, SET_SKIP_SILENCE, SET_VOLUME,
                                     SET_BOOST, SET_MIC_GAIN, SET_FILE_MINUTES, SET_SCREEN_TIMEOUT, SET_TIMEZONE, SET_LIVE_REPORT};
#define SETTINGS_SHOWN (sizeof(s_page_settings) / sizeof(s_page_settings[0]))
static lv_obj_t *s_setting_values[SETTINGS_SHOWN];

static void on_setting_step(lv_event_t *e)
{
    if (tap_woke_screen()) {
        return;
    }
    int packed = (int)(intptr_t)lv_event_get_user_data(e);  /* setting id * 2 + (1 = up) */
    int id = packed / 2;
    const setting_t *s = setting_info(id);
    if (s->max == 1) {
        setting_set(id, !setting_get(id));  /* on/off: either button toggles */
    } else {
        setting_set(id, setting_get(id) + (packed % 2 ? s->step : -s->step));
    }
}

/* One row: [-]  label / value  [+], sized to fit inside the circle. */
static void settings_row(lv_obj_t *list, size_t i)
{
    int id = s_page_settings[i];
    lv_obj_t *row = lv_obj_create(list);
    lv_obj_set_size(row, 310, 64);
    lv_obj_set_style_bg_opa(row, LV_OPA_TRANSP, 0);
    lv_obj_set_style_border_width(row, 0, 0);
    lv_obj_set_style_pad_all(row, 0, 0);
    lv_obj_set_scrollable(row, false);

    lv_obj_t *name = lv_label_create(row);
    lv_obj_set_style_text_font(name, &lv_font_montserrat_14, 0);
    lv_obj_set_style_text_color(name, GREY, 0);
    lv_label_set_text(name, setting_info(id)->label);
    lv_obj_align(name, LV_ALIGN_CENTER, 0, -13);
    s_setting_values[i] = lv_label_create(row);
    lv_obj_set_style_text_font(s_setting_values[i], &lv_font_montserrat_20, 0);
    lv_obj_set_style_text_color(s_setting_values[i], lv_color_white(), 0);
    lv_obj_align(s_setting_values[i], LV_ALIGN_CENTER, 0, 12);

    lv_obj_t *down = round_button(row, LV_SYMBOL_MINUS, 58, 50);
    lv_obj_align(down, LV_ALIGN_LEFT_MID, 0, 0);
    lv_obj_add_event_cb(down, on_setting_step, LV_EVENT_CLICKED, (void *)(intptr_t)(id * 2));
    lv_obj_t *up = round_button(row, LV_SYMBOL_PLUS, 58, 50);
    lv_obj_align(up, LV_ALIGN_RIGHT_MID, 0, 0);
    lv_obj_add_event_cb(up, on_setting_step, LV_EVENT_CLICKED, (void *)(intptr_t)(id * 2 + 1));
}

static void build_settings_page(lv_obj_t *page)
{
    lv_obj_t *title = label(page, &lv_font_montserrat_20, lv_color_white(), -190);
    lv_label_set_text(title, LV_SYMBOL_LEFT " Settings");

    /* Scrolls up and down; the page itself still swipes sideways. */
    lv_obj_t *list = lv_obj_create(page);
    lv_obj_set_size(list, 320, 360);
    lv_obj_align(list, LV_ALIGN_CENTER, 0, 20);
    lv_obj_set_flex_flow(list, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_flex_align(list, LV_FLEX_ALIGN_START, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);
    lv_obj_set_style_pad_row(list, 6, 0);
    lv_obj_set_style_pad_bottom(list, 60, 0);
    lv_obj_set_style_bg_opa(list, LV_OPA_TRANSP, 0);
    lv_obj_set_style_border_width(list, 0, 0);
    lv_obj_set_scroll_dir(list, LV_DIR_VER);
    lv_obj_set_scrollbar_mode(list, LV_SCROLLBAR_MODE_OFF);
    for (size_t i = 0; i < SETTINGS_SHOWN; i++) {
        settings_row(list, i);
    }
}

static void refresh_settings_page(void)
{
    for (size_t i = 0; i < SETTINGS_SHOWN; i++) {
        int id = s_page_settings[i], value = setting_get(id);
        const setting_t *info = setting_info(id);
        if (id == SET_TIMEZONE) {
            lv_label_set_text(s_setting_values[i], timezone_current()->label);
        } else if (info->max == 1) {
            lv_label_set_text(s_setting_values[i], value ? "On" : "Off");
        } else if (value == 0 && id == SET_LIVE_REPORT) {
            lv_label_set_text(s_setting_values[i], "Off");
        } else if (value == 0 && (id == SET_SCREEN_TIMEOUT || id == SET_SKIP_SILENCE)) {
            lv_label_set_text(s_setting_values[i], "Never");
        } else {
            lv_label_set_text_fmt(s_setting_values[i], "%d %s", value, info->unit);
        }
    }
}

/* ---- battery ------------------------------------------------------------------------- */

static lv_obj_t *s_battery;

static void build_battery(void)
{
    /* On the top layer so it shows on every page. */
    s_battery = lv_label_create(lv_layer_top());
    lv_obj_set_style_text_font(s_battery, &lv_font_montserrat_20, 0);
    lv_obj_align(s_battery, LV_ALIGN_TOP_MID, 0, 14);
    lv_label_set_text(s_battery, "");
}

static void refresh_battery(void)
{
    int pct = atomic_load(&g_app.battery_pct);
    bool charging = atomic_load(&g_app.charging);
    if (pct < 0) {
        /* No battery fitted: running from USB. */
        lv_obj_set_style_text_color(s_battery, GREY, 0);
        lv_label_set_text(s_battery, atomic_load(&g_app.usb_power) ? LV_SYMBOL_USB : "");
        return;
    }
    const char *icon = pct > 80 ? LV_SYMBOL_BATTERY_FULL : pct > 55 ? LV_SYMBOL_BATTERY_3
                     : pct > 30 ? LV_SYMBOL_BATTERY_2 : pct > 10 ? LV_SYMBOL_BATTERY_1
                     : LV_SYMBOL_BATTERY_EMPTY;
    lv_color_t color = charging ? GREEN : pct <= 10 ? RED : pct <= 25 ? AMBER : lv_color_white();
    lv_obj_set_style_text_color(s_battery, color, 0);
    lv_label_set_text_fmt(s_battery, "%s%s %d%%", charging ? LV_SYMBOL_CHARGE " " : "", icon, pct);
}

/* ---- periodic refresh ---------------------------------------------------------------- */

static void refresh(lv_timer_t *t)
{
    bool recording = atomic_load(&g_app.recording);
    bool playing = atomic_load(&g_app.playing);

    int timeout_s = setting_get(SET_SCREEN_TIMEOUT);
    uint32_t idle_ms = lv_display_get_inactive_time(NULL);
    if (idle_ms < 300 || sign_in_showing() || timeout_s == 0) {
        set_screen(true);  /* also stay on while a sign-in code is shown */
    } else if (idle_ms > (uint32_t)timeout_s * 1000U && !playing) {
        set_screen(false);
    }
    if (!s_screen_on) {
        return;
    }

    /* Record page */
    lv_arc_set_value(s_ring, recording ? atomic_load(&g_app.level) : 0);
    lv_obj_set_style_bg_color(s_button, recording ? DARK : RED, 0);
    lv_obj_set_style_outline_width(s_button, recording ? 6 : 0, 0);
    lv_label_set_text(s_button_label, recording ? LV_SYMBOL_STOP "\nStop" : LV_SYMBOL_AUDIO "\nRecord");

    int secs = atomic_load(&g_app.rec_seconds);
    if (recording) {
        lv_label_set_text_fmt(s_elapsed, "REC  %02d:%02d:%02d", secs / 3600, secs / 60 % 60, secs % 60);
    } else {
        lv_label_set_text(s_elapsed, "");
    }
    /* Blinking red dot, like a camera's recording light. */
    lv_obj_set_hidden(s_rec_dot, !recording || (esp_timer_get_time() / 500000) % 2);
    lv_obj_align_to(s_rec_dot, s_elapsed, LV_ALIGN_OUT_LEFT_MID, -10, 0);
    lv_obj_set_hidden(s_play_last, recording || !g_app.last_recording[0]);
    lv_obj_set_hidden(s_main_vol_down, recording || !g_app.last_recording[0]);
    lv_obj_set_hidden(s_main_vol_up, recording || !g_app.last_recording[0]);
    if (!recording && g_app.last_recording[0]) {
        lv_label_set_text(lv_obj_get_child(s_play_last, 0),
                          playing ? LV_SYMBOL_STOP " Stop" : LV_SYMBOL_PLAY " Play last");
    }

    time_t now = time(NULL);
    struct tm tm;
    localtime_r(&now, &tm);
    if (tm.tm_year + 1900 >= 2025) {
        char buf[32];
        strftime(buf, sizeof(buf), "%d %b  %H:%M %Z", &tm);  /* e.g. "16 Nov  14:32 MST", in the time zone setting */
        lv_label_set_text(s_clock, buf);
    } else {
        lv_label_set_text(s_clock, "--:--");
    }
    refresh_battery();

    lv_label_set_text(s_wifi, LV_SYMBOL_WIFI " Wi-Fi");
    lv_obj_set_style_text_color(s_wifi, atomic_load(&g_app.wifi_ok) ? GREEN : GREY, 0);
    lv_label_set_text(s_mac, DESTINATION);
    lv_obj_set_style_text_color(s_mac, atomic_load(&g_app.server_ok) ? GREEN : GREY, 0);
    /* GPS: green with satellites used = position fixed; amber = searching; grey = no answer. */
    gps_info_t g;
    gps_get(&g);
    if (g.fix) {
        lv_label_set_text_fmt(s_gps, LV_SYMBOL_GPS " %d", g.sats_used);
    } else {
        lv_label_set_text(s_gps, LV_SYMBOL_GPS " GPS");
    }
    lv_obj_set_style_text_color(s_gps, g.fix ? GREEN : g.module_ok ? AMBER : GREY, 0);

    bool signing_in = sign_in_showing();
    lv_obj_set_hidden(s_sign_in, !signing_in);
    if (signing_in) {
        lv_label_set_text(s_sign_in_url, g_app.auth_url);
        lv_label_set_text(s_sign_in_code, g_app.auth_code);
    }
    lv_label_set_text_fmt(s_queue, "%d waiting  ·  %d sent", atomic_load(&g_app.pending), atomic_load(&g_app.uploaded));

    int64_t msg_age = esp_timer_get_time() / 1000 - atomic_load(&g_app.message_ms);
    if (g_app.message[0] && msg_age < MESSAGE_SHOW_MS) {
        lv_obj_set_style_text_color(s_footer, AMBER, 0);
        lv_label_set_text(s_footer, g_app.message);
    } else if (!atomic_load(&g_app.sd_ok)) {
        lv_obj_set_style_text_color(s_footer, RED, 0);
        lv_label_set_text(s_footer, LV_SYMBOL_SD_CARD " No SD card");
    } else {
        int mb = atomic_load(&g_app.sd_free_mb);
        lv_obj_set_style_text_color(s_footer, GREY, 0);
        lv_label_set_text_fmt(s_footer, LV_SYMBOL_SD_CARD " %d.%d GB free", mb / 1024, mb % 1024 * 10 / 1024);
    }

    /* Recordings page player bar */
    int pos = atomic_load(&g_app.play_ms) / 1000, total = atomic_load(&g_app.play_total_ms) / 1000;
    char vol[32];
    volume_text(vol, sizeof(vol));
    if (playing) {
        lv_bar_set_value(s_play_bar, total ? pos * 100 / total : 0, LV_ANIM_OFF);
        lv_label_set_text_fmt(s_play_time, "%d:%02d / %d:%02d   %s",
                              pos / 60, pos % 60, total / 60, total % 60, vol);
    } else {
        lv_bar_set_value(s_play_bar, 0, LV_ANIM_OFF);
        lv_label_set_text_fmt(s_play_time, "Tap to play · hold to delete   %s", vol);
    }
    if (recording) {
        /* Under the timer: how much has actually been saved, and whether it's hearing voice. */
        int saved = atomic_load(&g_app.saved_seconds);
        bool saving = atomic_load(&g_app.voice_state) == VOICE_SAVING;
        lv_obj_set_style_text_color(s_main_volume, saving ? GREEN : AMBER, 0);
        lv_label_set_text_fmt(s_main_volume, "%s  ·  saved %d:%02d",
                              saving ? "Voice" : "Waiting for voice", saved / 60, saved % 60);
    } else {
        lv_obj_set_style_text_color(s_main_volume, GREY, 0);
        lv_label_set_text(s_main_volume, vol);
    }
    lv_obj_set_hidden(s_main_volume, !recording && !playing);

    refresh_settings_page();
}

void ui_wake(void)
{
    if (bsp_display_lock(1000) == ESP_OK) {
        lv_display_trigger_activity(NULL);
        set_screen(true);
        bsp_display_unlock();
    }
}

/* ---- layout -------------------------------------------------------------------------- */

static void build_record_page(lv_obj_t *page)
{
    s_ring = lv_arc_create(page);
    lv_obj_set_size(s_ring, 450, 450);
    lv_obj_center(s_ring);
    lv_arc_set_rotation(s_ring, 270);
    lv_arc_set_bg_angles(s_ring, 0, 360);
    lv_arc_set_range(s_ring, 0, 100);
    lv_obj_remove_style(s_ring, NULL, LV_PART_KNOB);
    lv_obj_set_clickable(s_ring, false);
    lv_obj_set_style_arc_width(s_ring, 10, LV_PART_MAIN);
    lv_obj_set_style_arc_width(s_ring, 10, LV_PART_INDICATOR);
    lv_obj_set_style_arc_color(s_ring, lv_color_hex(0x1E1E1E), LV_PART_MAIN);
    lv_obj_set_style_arc_color(s_ring, GREEN, LV_PART_INDICATOR);

    s_clock = label(page, &lv_font_montserrat_20, GREY, -176);
    s_elapsed = label(page, &lv_font_montserrat_28, RED, -140);
    s_rec_dot = lv_obj_create(page);
    lv_obj_set_size(s_rec_dot, 16, 16);
    lv_obj_set_style_radius(s_rec_dot, LV_RADIUS_CIRCLE, 0);
    lv_obj_set_style_bg_color(s_rec_dot, RED, 0);
    lv_obj_set_style_border_width(s_rec_dot, 0, 0);
    lv_obj_set_hidden(s_rec_dot, true);

    s_play_last = round_button(page, LV_SYMBOL_PLAY " Play last", 170, 44);
    lv_obj_align(s_play_last, LV_ALIGN_CENTER, 0, -140);
    lv_obj_add_event_cb(s_play_last, on_play_last, LV_EVENT_CLICKED, NULL);
    /* Volume buttons either side of Play last, and the level while playing. */
    s_main_vol_down = round_button(page, LV_SYMBOL_MINUS, 52, 44);
    lv_obj_align(s_main_vol_down, LV_ALIGN_CENTER, -128, -140);
    lv_obj_add_event_cb(s_main_vol_down, on_volume, LV_EVENT_CLICKED, (void *)(intptr_t)-1);
    s_main_vol_up = round_button(page, LV_SYMBOL_PLUS, 52, 44);
    lv_obj_align(s_main_vol_up, LV_ALIGN_CENTER, 128, -140);
    lv_obj_add_event_cb(s_main_vol_up, on_volume, LV_EVENT_CLICKED, (void *)(intptr_t)1);
    /* Sits between the timer and the record button (whose ring reaches up to about -87). */
    s_main_volume = label(page, &lv_font_montserrat_14, GREY, -104);

    s_button = lv_button_create(page);
    lv_obj_set_size(s_button, 160, 160);
    lv_obj_align(s_button, LV_ALIGN_CENTER, 0, 5);
    lv_obj_set_style_radius(s_button, LV_RADIUS_CIRCLE, 0);
    lv_obj_set_style_shadow_width(s_button, 0, 0);
    lv_obj_set_style_outline_color(s_button, RED, 0);
    lv_obj_set_style_outline_pad(s_button, 6, 0);
    lv_obj_add_event_cb(s_button, on_record, LV_EVENT_CLICKED, NULL);
    s_button_label = lv_label_create(s_button);
    lv_obj_set_style_text_font(s_button_label, &lv_font_montserrat_28, 0);
    lv_obj_set_style_text_align(s_button_label, LV_TEXT_ALIGN_CENTER, 0);
    lv_obj_center(s_button_label);

    s_wifi = label(page, &lv_font_montserrat_20, GREY, 112);
    lv_obj_align(s_wifi, LV_ALIGN_CENTER, -105, 112);
    s_mac = label(page, &lv_font_montserrat_20, GREY, 112);
    lv_obj_align(s_mac, LV_ALIGN_CENTER, 0, 112);
    s_gps = label(page, &lv_font_montserrat_20, GREY, 112);
    lv_obj_align(s_gps, LV_ALIGN_CENTER, 105, 112);
#if CONFIG_VREC_UPLOAD_DRIVE
    lv_obj_set_clickable(s_mac, true);
    lv_obj_set_ext_click_area(s_mac, 15);
    lv_obj_add_event_cb(s_mac, on_account_long_pressed, LV_EVENT_LONG_PRESSED, NULL);
#endif
    s_queue = label(page, &lv_font_montserrat_20, lv_color_white(), 140);
    s_footer = label(page, &lv_font_montserrat_20, GREY, 168);
    lv_label_set_long_mode(s_footer, LV_LABEL_LONG_WRAP);
    lv_obj_set_width(s_footer, 300);
    lv_obj_t *hint = label(page, &lv_font_montserrat_14, GREY, 200);
    lv_label_set_text(hint, LV_SYMBOL_LEFT " power    recordings " LV_SYMBOL_RIGHT);
}

/* ---- power page ---------------------------------------------------------------------- */

static void power_off_task(void *arg)
{
    app_power_off();
    vTaskDelete(NULL);  /* only reached if the power chip didn't switch off */
}

static void on_power_answer(int choice)
{
    if (choice == 0) {
        app_message("Switching off...");
        xTaskCreate(power_off_task, "power_off", 4096, NULL, 5, NULL);
    }
}

static void on_power_off(lv_event_t *e)
{
    if (tap_woke_screen() || s_msgbox) {
        return;
    }
    char text[160];
    int pending = atomic_load(&g_app.pending);
    snprintf(text, sizeof(text), "%s%s Press PWR to switch on again.",
             atomic_load(&g_app.recording) ? "The recording will be stopped and saved. " : "",
             pending ? "Recordings not uploaded yet stay on the card and upload next time." : "");
    static const char *const buttons[] = {"Switch off", "Cancel"};
    const lv_color_t colors[] = {RED, DARK};
    show_dialog("Switch off?", text, buttons, colors, 2, on_power_answer);
}

static void build_power_page(lv_obj_t *page)
{
    lv_obj_t *title = label(page, &lv_font_montserrat_20, lv_color_white(), -190);
    lv_label_set_text(title, "Power");
    lv_obj_t *b = round_button(page, LV_SYMBOL_POWER "  Switch off", 220, 80);
    lv_obj_set_style_bg_color(b, RED, 0);
    lv_obj_center(b);
    lv_obj_add_event_cb(b, on_power_off, LV_EVENT_CLICKED, NULL);
    lv_obj_t *hint = label(page, &lv_font_montserrat_14, GREY, 90);
    lv_label_set_text(hint, "Saves battery. Press PWR\nto switch on again.");
    lv_obj_set_style_text_align(hint, LV_TEXT_ALIGN_CENTER, 0);
    lv_obj_t *swipe = label(page, &lv_font_montserrat_14, GREY, 200);
    lv_label_set_text(swipe, "record " LV_SYMBOL_RIGHT);
}

static void build_list_page(lv_obj_t *page)
{
    lv_obj_t *title = label(page, &lv_font_montserrat_20, lv_color_white(), -190);
    lv_label_set_text(title, LV_SYMBOL_LEFT " Recordings " LV_SYMBOL_RIGHT);

    s_list = lv_obj_create(page);
    lv_obj_set_size(s_list, 330, 250);
    lv_obj_align(s_list, LV_ALIGN_CENTER, 0, -35);
    lv_obj_set_flex_flow(s_list, LV_FLEX_FLOW_COLUMN);
    lv_obj_set_style_pad_row(s_list, 8, 0);
    lv_obj_set_style_bg_color(s_list, lv_color_black(), 0);
    lv_obj_set_style_border_width(s_list, 0, 0);
    lv_obj_set_scroll_dir(s_list, LV_DIR_VER);

    s_play_bar = lv_bar_create(page);
    lv_obj_set_size(s_play_bar, 260, 8);
    lv_obj_align(s_play_bar, LV_ALIGN_CENTER, 0, 105);
    lv_obj_set_style_bg_color(s_play_bar, GREEN, LV_PART_INDICATOR);
    s_play_time = label(page, &lv_font_montserrat_14, GREY, 125);

    lv_obj_t *down = round_button(page, LV_SYMBOL_VOLUME_MID, 64, 52);
    lv_obj_align(down, LV_ALIGN_CENTER, -80, 170);
    lv_obj_add_event_cb(down, on_volume, LV_EVENT_CLICKED, (void *)(intptr_t)-1);
    s_stop_button = round_button(page, LV_SYMBOL_STOP, 64, 52);
    lv_obj_align(s_stop_button, LV_ALIGN_CENTER, 0, 170);
    lv_obj_add_event_cb(s_stop_button, on_stop, LV_EVENT_CLICKED, NULL);
    lv_obj_t *up = round_button(page, LV_SYMBOL_VOLUME_MAX, 64, 52);
    lv_obj_align(up, LV_ALIGN_CENTER, 80, 170);
    lv_obj_add_event_cb(up, on_volume, LV_EVENT_CLICKED, (void *)(intptr_t)1);
}

#define SIGN_IN_SNOOZE_US (10 * 60 * 1000000LL)
static int64_t s_sign_in_hidden_until;

static void on_sign_in_tapped(lv_event_t *e)
{
    s_sign_in_hidden_until = esp_timer_get_time() + SIGN_IN_SNOOZE_US;
}

static bool sign_in_showing(void)
{
    return g_app.auth_code[0] != '\0' && esp_timer_get_time() >= s_sign_in_hidden_until;
}

/* Shown over everything while the recorder waits for you to approve Google Drive access. */
static void build_sign_in(void)
{
    s_sign_in = lv_obj_create(lv_layer_top());
    lv_obj_set_size(s_sign_in, lv_pct(100), lv_pct(100));
    lv_obj_set_style_bg_color(s_sign_in, lv_color_black(), 0);
    lv_obj_set_style_border_width(s_sign_in, 0, 0);
    lv_obj_set_style_radius(s_sign_in, 0, 0);
    lv_obj_set_scrollable(s_sign_in, false);

    lv_obj_t *title = label(s_sign_in, &lv_font_montserrat_28, lv_color_white(), -120);
    lv_label_set_text(title, "Connect Google Drive");
    lv_obj_t *step1 = label(s_sign_in, &lv_font_montserrat_20, GREY, -70);
    lv_label_set_text(step1, "On your phone or computer, open");
    s_sign_in_url = label(s_sign_in, &lv_font_montserrat_28, GREEN, -35);
    lv_obj_t *step2 = label(s_sign_in, &lv_font_montserrat_20, GREY, 10);
    lv_label_set_text(step2, "and enter this code:");
    s_sign_in_code = label(s_sign_in, &lv_font_montserrat_28, AMBER, 55);
    lv_obj_set_style_text_letter_space(s_sign_in_code, 4, 0);
    lv_obj_t *note = label(s_sign_in, &lv_font_montserrat_14, GREY, 115);
    lv_obj_set_width(note, 300);
    lv_label_set_long_mode(note, LV_LABEL_LONG_WRAP);
    lv_label_set_text(note, "Tap to hide for 10 minutes.\nThe recorder only sees files it uploads.");
    lv_obj_add_event_cb(s_sign_in, on_sign_in_tapped, LV_EVENT_CLICKED, NULL);
    lv_obj_set_hidden(s_sign_in, true);
}

/* Logo and name over everything for a moment at power-on, then fade away. */
static void show_splash(void)
{
    lv_obj_t *splash = lv_obj_create(lv_layer_top());
    lv_obj_set_size(splash, lv_pct(100), lv_pct(100));
    lv_obj_set_style_bg_color(splash, lv_color_black(), 0);
    lv_obj_set_style_border_width(splash, 0, 0);
    lv_obj_set_style_radius(splash, 0, 0);
    lv_obj_set_scrollable(splash, false);

    lv_obj_t *logo = lv_image_create(splash);
    lv_image_set_src(logo, &app_logo);
    lv_obj_align(logo, LV_ALIGN_CENTER, 0, -30);
    lv_obj_t *name = label(splash, &lv_font_montserrat_28, lv_color_white(), 105);
    lv_label_set_text(name, "Project Alpha");

    lv_obj_fade_out(splash, 400, SPLASH_MS);
    lv_obj_delete_delayed(splash, SPLASH_MS + 450);
}

/* The panel needs every drawn area to start on an even pixel and end on an odd one. */
static void round_to_even(lv_event_t *e)
{
    lv_area_t *area = lv_event_get_param(e);
    area->x1 &= ~1;
    area->y1 &= ~1;
    area->x2 |= 1;
    area->y2 |= 1;
}

/* Same as bsp_display_start(), except the drawing buffers live in fast internal memory,
 * reserved once at power-on. The board package puts them in PSRAM, which makes every screen
 * update borrow a temporary internal buffer; during uploads or playback that borrow can fail
 * and leave parts of the screen undrawn. */
#define DRAW_BUFFER_LINES 16

static void display_start(void)
{
    esp_lv_adapter_config_t adapter = ESP_LV_ADAPTER_DEFAULT_CONFIG();
    ESP_ERROR_CHECK(esp_lv_adapter_init(&adapter));

    esp_lcd_panel_handle_t panel;
    esp_lcd_panel_io_handle_t io;
    const bsp_display_config_t panel_cfg = {.max_transfer_sz = BSP_LCD_H_RES * BSP_LCD_V_RES * 2};
    ESP_ERROR_CHECK(bsp_display_new(&panel_cfg, &panel, &io));

    esp_lv_adapter_display_config_t disp_cfg = {
        .panel = panel,
        .panel_io = io,
        .profile = {
            .interface = ESP_LV_ADAPTER_PANEL_IF_OTHER,
            .rotation = ESP_LV_ADAPTER_ROTATE_0,
            .hor_res = BSP_LCD_H_RES,
            .ver_res = BSP_LCD_V_RES,
            .buffer_height = DRAW_BUFFER_LINES,
            .use_psram = false,
            .enable_ppa_accel = false,
            .require_double_buffer = true,
        },
        .tear_avoid_mode = ESP_LV_ADAPTER_TEAR_AVOID_MODE_NONE,
    };
    lv_display_t *disp = esp_lv_adapter_register_display(&disp_cfg);
    assert(disp);
    lv_display_add_event_cb(disp, round_to_even, LV_EVENT_INVALIDATE_AREA, NULL);

    bsp_display_cfg_t touch_cfg = {.touch_flags = {.swap_xy = 0, .mirror_x = 1, .mirror_y = 1}};
    esp_lcd_touch_handle_t touch;
    ESP_ERROR_CHECK(bsp_touch_new(&touch_cfg, &touch));
    const esp_lv_adapter_touch_config_t touch_adapter = ESP_LV_ADAPTER_TOUCH_DEFAULT_CONFIG(disp, touch);
    esp_lv_adapter_register_touch(&touch_adapter);

    ESP_ERROR_CHECK(bsp_display_brightness_init());
    ESP_ERROR_CHECK(esp_lv_adapter_start());
}

void ui_start(void)
{
    display_start();
    bsp_display_brightness_set(80);
    bsp_display_backlight_on();

    bsp_display_lock(-1);
    lv_obj_t *scr = lv_screen_active();
    lv_obj_set_style_bg_color(scr, lv_color_black(), 0);
    lv_obj_set_scrollable(scr, false);

    s_tiles = lv_tileview_create(scr);
    lv_obj_set_style_bg_color(s_tiles, lv_color_black(), 0);
    lv_obj_set_scrollbar_mode(s_tiles, LV_SCROLLBAR_MODE_OFF);
    lv_obj_add_event_cb(s_tiles, on_page_changed, LV_EVENT_VALUE_CHANGED, NULL);
    build_power_page(lv_tileview_add_tile(s_tiles, 0, 0, LV_DIR_RIGHT));
    build_record_page(lv_tileview_add_tile(s_tiles, 1, 0, LV_DIR_LEFT | LV_DIR_RIGHT));
    s_list_tile = lv_tileview_add_tile(s_tiles, 2, 0, LV_DIR_LEFT | LV_DIR_RIGHT);
    build_list_page(s_list_tile);
    build_settings_page(lv_tileview_add_tile(s_tiles, 3, 0, LV_DIR_LEFT));
    lv_tileview_set_tile_by_index(s_tiles, 1, 0, LV_ANIM_OFF);  /* start on Record */

    build_battery();
    build_sign_in();
    show_splash();
    lv_timer_create(refresh, 200, NULL);
    bsp_display_unlock();
}
