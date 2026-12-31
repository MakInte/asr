/*
 * Runs Pocket on this computer as the gadget would: its ui_ calls go to the
 * SDK's own muse_apps_ui.c over real LVGL, on a round 466 x 466 screen, and a
 * pretend finger taps it. The chat, clock and battery are pretend. Checks what
 * it shows and sends, and saves each page as a picture in the folder given.
 */
#undef NDEBUG
#include <assert.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include "muse_apps_ui.c"

#define SIDE 466
#define CHECK(x) do { if (!(x)) { fprintf(stderr, "FAILED line %d: %s\n", __LINE__, #x); exit(1); } } while (0)

/* The app. */
void on_start(void);
void on_event(int32_t type, int32_t a, int32_t b);

/* ---- What muse_apps_ui.c needs of the gadget ---- */

static lv_obj_t *s_root;
static uint16_t s_pixels[SIDE * SIDE];
void muse_app_view_lock(void) {}
void muse_app_view_unlock(void) {}
lv_obj_t *muse_app_view_root(void) { return s_root; }
void muse_app_view_size(int *w, int *h, bool *round) { *w = *h = SIDE; *round = true; }
unsigned muse_app_view_buttons_present(void) { return 1u << GADGET_BUTTON_PRIMARY; }
void muse_app_view_set_nav(muse_app_view_nav_fn fn) { (void)fn; }
muse_link_state_t muse_link_state(void) { return (muse_link_state_t)0; }
void muse_apps_ui_lock(void) {}
void muse_apps_log(const char *fmt, ...) { (void)fmt; }
int muse_apps_api_minor(void) { return 5; }
static struct { int type, a, b; } s_queue[64];
static int s_queued;
bool muse_apps_post(int type, int a, int b)
{
    CHECK(s_queued < 64);
    s_queue[s_queued].type = type;
    s_queue[s_queued].a = a;
    s_queue[s_queued++].b = b;
    return true;
}
int32_t muse_apps_vm_path(const char *p, char *o, size_t c) { (void)p; (void)o; (void)c; return GADGET_ERR_ARG; }
bool muse_apps_vm_file_read(const char *p, size_t m, int t, uint8_t **o, size_t *l, char *e, size_t n)
{
    (void)p; (void)m; (void)t; (void)o; (void)l; (void)e; (void)n;
    return false;
}
int32_t muse_apps_store_file_load(const char *n, size_t m, uint8_t **o, size_t *l)
{
    (void)n; (void)m; (void)o; (void)l;
    return GADGET_ERR_ARG;
}
int32_t muse_apps_gadget_path(const char *p, char *n, size_t c) { (void)p; (void)n; (void)c; return GADGET_ERR_ARG; }
void muse_apps_lvgl_release(lv_obj_t *r) { (void)r; }
void muse_apps_lvgl_object_gone(int32_t h) { (void)h; }
int32_t muse_apps_canvas_size(lv_obj_t *o, void **e, bool w, int32_t p) { (void)o; (void)e; (void)w; (void)p; return GADGET_ERR_ARG; }
int32_t muse_apps_canvas_resize(lv_obj_t *o, void **e, int32_t w, int32_t h) { (void)o; (void)e; (void)w; (void)h; return GADGET_ERR_ARG; }
int32_t muse_apps_canvas_get_size(void *e, bool w) { (void)e; (void)w; return 0; }
void muse_apps_canvas_free(void *e) { (void)e; }
esp_pthread_cfg_t esp_pthread_get_default_config(void) { return (esp_pthread_cfg_t){0}; }
esp_err_t esp_pthread_get_cfg(esp_pthread_cfg_t *c) { (void)c; return ESP_FAIL; }
esp_err_t esp_pthread_set_cfg(const esp_pthread_cfg_t *c) { (void)c; return ESP_OK; }
void *heap_caps_malloc(size_t n, uint32_t c) { (void)c; return malloc(n); }
void *heap_caps_calloc(size_t n, size_t s, uint32_t c) { (void)c; return calloc(n, s); }
void *heap_caps_aligned_alloc(size_t a, size_t n, uint32_t c) { (void)c; return aligned_alloc(a, (n + a - 1) / a * a); }
void heap_caps_free(void *p) { free(p); }
void esp_log_write(esp_log_level_t l, const char *t, const char *f, ...) { (void)l; (void)t; (void)f; }
bool muse_apps_charge(size_t n) { (void)n; return true; }
void muse_apps_uncharge(size_t n) { (void)n; }
void *muse_apps_alloc(size_t n) { return malloc(n); }
void *muse_apps_calloc(size_t n, size_t s) { return calloc(n, s); }
void muse_apps_free(void *p) { free(p); }

/* ---- What the app calls: the screen for real, checking every call ---- */

#define OK(call) ({ int32_t r_ = (call); if (r_ < 0) { fprintf(stderr, "%s returned %d\n", #call, (int)r_); exit(1); } r_; })
int32_t ui_create(int32_t t, int32_t p) { return OK(gadget_ui_create(NULL, t, p)); }
int32_t ui_set(int32_t o, int32_t p, int32_t v) { return OK(gadget_ui_set(NULL, o, p, v)); }
int32_t ui_set_text(int32_t o, int32_t p, const char *s) { return OK(gadget_ui_set_text(NULL, o, p, s)); }
int32_t ui_on(int32_t o, int32_t e) { return OK(gadget_ui_on(NULL, o, e)); }
int32_t ui_align(int32_t o, int32_t a, int32_t x, int32_t y) { return OK(gadget_ui_align(NULL, o, a, x, y)); }
int32_t ui_style(int32_t o, int32_t s, int32_t p, int32_t v) { return OK(gadget_ui_style(NULL, o, s, p, v)); }
int32_t ui_scroll_to(int32_t o, int32_t x, int32_t y, int32_t a) { return OK(gadget_ui_scroll_to(NULL, o, x, y, a)); }

static int64_t s_now;               /* UTC seconds */
static int s_connected = 1, s_exited, s_talk, s_buzzes, s_sends;
static int32_t s_send_result = 7;   /* chat_send's: an operation id, or an error */
static char s_sent[1024];
static float s_pct = 82, s_charging;
static struct { int32_t role, truncated; const char *text; } s_chat[8];   /* by message id */
int64_t sys_time(void) { return s_now * 1000; }
void sys_log(const char *t) { (void)t; }
void sys_exit(void) { s_exited = 1; }
int32_t sys_timer(int32_t id, int32_t ms, int32_t r) { (void)r; CHECK(id >= 0 && id < 8 && ms >= 10); return 0; }
int32_t sys_info(int32_t key)
{
    switch (key) {
    case GADGET_INFO_SCREEN_WIDTH:
    case GADGET_INFO_SCREEN_HEIGHT: return SIDE;
    case GADGET_INFO_SAFE_INSET: return 68;
    case GADGET_INFO_CONNECTED: return s_connected;
    }
    CHECK(!"sys_info key");
    return 0;
}
int32_t muse_mode(void) { return GADGET_MUSE_IDLE; }
void muse_talk_key(int32_t on) { s_talk = on; }
int32_t chat_open(void) { return 0; }
int32_t chat_info(int32_t id, int32_t key)
{
    CHECK(id > 0 && id < 8);
    return key == GADGET_CHAT_INFO_ROLE ? s_chat[id].role : key == GADGET_CHAT_INFO_TRUNCATED ? s_chat[id].truncated : 0;
}
int32_t chat_text(int32_t id, int32_t at, void *buf, int32_t size)
{
    CHECK(at == 0 && size > 0);
    snprintf(buf, (size_t)size, "%s", s_chat[id].text);
    return (int32_t)strlen(buf);
}
int32_t chat_send(const char *t)
{
    s_sends++;
    snprintf(s_sent, sizeof s_sent, "%s", t);
    return s_send_result;
}
int32_t dev_find(const char *n) { return !strcmp(n, "battery") ? 1 : !strcmp(n, "vibration") ? GADGET_ERR_NOT_FOUND : -1; }
int32_t dev_read(int32_t d, void *r, int32_t n)
{
    CHECK(d == 1);
    memset(r, 0, (size_t)n);
    float *v = (float *)((char *)r + (n - 8 * (int32_t)sizeof(float)));   /* the readings end the struct */
    v[0] = s_pct;
    v[2] = s_charging;
    return 4;
}
int32_t dev_call(int32_t d, int32_t a, const void *p, int32_t n, const char *t)
{
    (void)d; (void)a; (void)p; (void)n; (void)t;
    s_buzzes++;
    return 0;
}

/* ---- The pretend screen and finger ---- */

static void flush(lv_display_t *d, const lv_area_t *a, uint8_t *px)
{
    int w = a->x2 - a->x1 + 1;
    for (int y = a->y1; y <= a->y2; y++) {
        memcpy(&s_pixels[y * SIDE + a->x1], px + (y - a->y1) * w * 2, (size_t)w * 2);
    }
    lv_display_flush_ready(d);
}
static lv_point_t s_finger;
static bool s_down;
static void finger(lv_indev_t *i, lv_indev_data_t *d)
{
    (void)i;
    d->point = s_finger;
    d->state = s_down ? LV_INDEV_STATE_PRESSED : LV_INDEV_STATE_RELEASED;
}
static void run(int ms)
{
    for (int t = 0; t < ms; t += 5) {
        lv_tick_inc(5);
        lv_timer_handler();
        for (int i = 0; i < s_queued; i++) {
            on_event(s_queue[i].type, s_queue[i].a, s_queue[i].b);
        }
        s_queued = 0;
    }
}
static void send(int type, int a, int b) { on_event(type, a, b); run(50); }

/* The label showing exactly s, as the person sees it (nothing over it hidden), or NULL. */
static lv_obj_t *seen_in(lv_obj_t *o, const char *s)
{
    if (lv_obj_has_flag(o, LV_OBJ_FLAG_HIDDEN)) {
        return NULL;
    }
    if (lv_obj_check_type(o, &lv_label_class) && !strcmp(lv_label_get_text(o), s)) {
        return o;
    }
    for (uint32_t i = 0; i < lv_obj_get_child_count(o); i++) {
        lv_obj_t *f = seen_in(lv_obj_get_child(o, (int32_t)i), s);
        if (f) {
            return f;
        }
    }
    return NULL;
}
static bool seen(const char *s) { return seen_in(s_root, s) != NULL; }

/* Every visible label and button lies inside the round glass, unless its list scrolls it away. */
static void check_round(lv_obj_t *o, bool scrolls)
{
    if (lv_obj_has_flag(o, LV_OBJ_FLAG_HIDDEN)) {
        return;
    }
    bool shape = lv_obj_check_type(o, &lv_label_class) || lv_obj_check_type(o, &lv_button_class);
    if (shape && !scrolls && (!lv_obj_check_type(o, &lv_label_class) || *lv_label_get_text(o))) {
        lv_area_t a;
        lv_obj_get_coords(o, &a);
        bool pill = lv_obj_check_type(o, &lv_button_class);
        int trim = pill ? (a.y2 - a.y1) / 4 : 0;   /* a pill's own corners are cut */
        for (int c = 0; c < 4; c++) {
            double x = (c & 1 ? a.x2 - trim : a.x1 + trim) - SIDE / 2.0, y = (c & 2 ? a.y2 - trim : a.y1 + trim) - SIDE / 2.0;
            if (x * x + y * y > (SIDE / 2.0) * (SIDE / 2.0)) {
                fprintf(stderr, "off the round screen: %d,%d..%d,%d %s\n", (int)a.x1, (int)a.y1, (int)a.x2, (int)a.y2,
                        pill ? "button" : lv_label_get_text(o));
                exit(1);
            }
        }
    }
    for (uint32_t i = 0; i < lv_obj_get_child_count(o); i++) {
        check_round(lv_obj_get_child(o, (int32_t)i), scrolls || lv_obj_get_scroll_dir(o) == LV_DIR_VER);
    }
}

static void tap(const char *s)
{
    lv_obj_t *l = seen_in(s_root, s);
    if (!l) {
        fprintf(stderr, "nothing to tap: %s\n", s);
        exit(1);
    }
    lv_obj_scroll_to_view_recursive(l, LV_ANIM_OFF);
    run(20);
    lv_area_t a;
    lv_obj_get_coords(l, &a);
    s_finger = (lv_point_t){(a.x1 + a.x2) / 2, (a.y1 + a.y2) / 2};
    s_down = true;
    run(80);
    s_down = false;
    run(80);
}

static const char *s_dir;
static void picture(const char *name)
{
    run(400);
    check_round(s_root, false);
    char path[1024];
    snprintf(path, sizeof path, "%s/%s.ppm", s_dir, name);
    FILE *f = fopen(path, "wb");
    CHECK(f);
    fprintf(f, "P6\n%d %d\n255\n", SIDE, SIDE);
    for (int y = 0; y < SIDE; y++) {
        for (int x = 0; x < SIDE; x++) {
            double dx = x - SIDE / 2.0 + .5, dy = y - SIDE / 2.0 + .5;
            uint16_t p = s_pixels[y * SIDE + x];
            uint8_t c[3] = {(uint8_t)((p >> 11) * 255 / 31), (uint8_t)((p >> 5 & 63) * 255 / 63), (uint8_t)((p & 31) * 255 / 31)};
            if (dx * dx + dy * dy > SIDE / 2.0 * SIDE / 2.0) {
                c[0] = c[1] = c[2] = 90;   /* the case round the glass */
            }
            fwrite(c, 1, 3, f);
        }
    }
    fclose(f);
}

/* Pocket's clock against this computer's time zone data, hour by hour. */
static void check_clock(void)
{
    setenv("TZ", "America/Denver", 1);
    tzset();
    int n = 0;
    for (int64_t t = 1735689600; t < 1735689600 + 3LL * 366 * 86400; t += 3600) {
        struct tm tm;
        time_t tt = (time_t)t;
        char want[16];
        bool edge = false;                 /* every hour near a change, and every 7th besides */
        localtime_r(&tt, &tm);
        edge = (tm.tm_mon == 2 && tm.tm_mday >= 7 && tm.tm_mday <= 15) || (tm.tm_mon == 10 && tm.tm_mday <= 8);
        if (!edge && t / 3600 % 7) {
            continue;
        }
        s_now = t + 59;
        on_event(GADGET_EV_TIMER, 1, 0);
        snprintf(want, sizeof want, "%d:%02d", (tm.tm_hour + 11) % 12 + 1, tm.tm_min);
        char date[32], buf[32];
        strftime(buf, sizeof buf, "%a", &tm);
        char mon[8];
        strftime(mon, sizeof mon, "%b", &tm);
        snprintf(date, sizeof date, "%s  %s %d %s", tm.tm_hour < 12 ? "AM" : "PM", buf, tm.tm_mday, mon);
        if (!seen(want) || !seen(date)) {
            fprintf(stderr, "clock wrong at %lld: wanted %s, %s\n", (long long)t, want, date);
            exit(1);
        }
        n++;
    }
    printf("clock: %d times match America/Denver\n", n);
}

int main(int argc, char **argv)
{
    static uint8_t buf[SIDE * SIDE * 2] __attribute__((aligned(64)));
    s_dir = argc > 1 ? argv[1] : ".";
    lv_init();
    lv_display_t *disp = lv_display_create(SIDE, SIDE);
    lv_display_set_color_format(disp, LV_COLOR_FORMAT_RGB565);
    lv_display_set_buffers(disp, buf, NULL, sizeof buf, LV_DISPLAY_RENDER_MODE_PARTIAL);
    lv_display_set_flush_cb(disp, flush);
    lv_indev_t *in = lv_indev_create();
    lv_indev_set_type(in, LV_INDEV_TYPE_POINTER);
    lv_indev_set_read_cb(in, finger);
    s_root = lv_obj_create(lv_screen_active());
    lv_obj_remove_style_all(s_root);       /* as muse_app_view.c makes it */
    lv_obj_set_size(s_root, SIDE, SIDE);
    lv_obj_set_style_bg_opa(s_root, LV_OPA_COVER, 0);
    lv_obj_remove_flag(s_root, LV_OBJ_FLAG_SCROLLABLE | LV_OBJ_FLAG_GESTURE_BUBBLE | LV_OBJ_FLAG_SCROLL_CHAIN);
    lv_obj_add_flag(s_root, LV_OBJ_FLAG_CLICKABLE);
    muse_apps_ui_start();

    /* Before the clock is set, then with it. */
    on_start();
    CHECK(s_talk == 1 && seen("--:--") && seen("Setting the clock") && seen("Ready"));
    check_clock();
    s_now = 1798747740;                    /* 2026-12-31 20:09 UTC, 1:09 PM in Denver */
    send(GADGET_EV_TIMER, 1, 0);
    CHECK(seen("1:09") && seen("PM  Thu 31 Dec") && seen(LV_SYMBOL_BATTERY_FULL " 82%"));
    picture("1-home");

    /* Ask: a tap on the button, then on a question. */
    tap(LV_SYMBOL_ENVELOPE "  Ask Muse");
    CHECK(seen("Weather") && !seen("1:09"));
    picture("2-ask");
    tap("Cheer me up");                    /* the last one: the list scrolls to it */
    CHECK(s_sends == 1 && strstr(s_sent, "smile") && seen(s_sent) && !seen("Weather"));
    CHECK(s_buzzes == 0);                  /* this board has no vibration motor */
    send(GADGET_EV_DONE, 7, 0);
    send(GADGET_EV_CHAT, GADGET_CHAT_BUSY, 1);
    CHECK(seen("Thinking"));

    /* The person's own message is not an answer; Muse's grows in place. */
    s_chat[1].role = GADGET_ROLE_APP;
    s_chat[1].text = "question";
    send(GADGET_EV_CHAT, GADGET_CHAT_MESSAGE, 1);
    CHECK(!seen("question"));
    s_chat[2].role = GADGET_ROLE_MUSE;
    s_chat[2].text = "Otters hold";
    send(GADGET_EV_CHAT, GADGET_CHAT_TEXT, 2);
    CHECK(seen("Otters hold"));
    s_chat[2].text = "Otters hold hands while they sleep so they don't drift apart. Somewhere tonight, a whole raft of "
                     "them is floating along like that, fast asleep and perfectly safe.";
    send(GADGET_EV_CHAT, GADGET_CHAT_DONE, 2);
    send(GADGET_EV_CHAT, GADGET_CHAT_BUSY, 0);
    CHECK(seen(s_chat[2].text) && seen("Muse"));
    picture("3-reply");

    /* Back to Home; a message nobody here asked for doesn't take the screen. */
    tap(LV_SYMBOL_LEFT "  Back");
    CHECK(seen("1:09"));
    s_chat[3].role = GADGET_ROLE_MUSE;
    s_chat[3].text = "From the phone";
    send(GADGET_EV_CHAT, GADGET_CHAT_DONE, 3);
    CHECK(seen("1:09") && !seen("From the phone"));

    /* Talking with the button: the answer opens the page, cut text says so. */
    send(GADGET_EV_MUSE, GADGET_MUSE_LISTENING, 0);
    CHECK(seen("Listening"));
    send(GADGET_EV_MUSE, GADGET_MUSE_THINKING, 0);
    static char longest[5000];
    memset(longest, 'a', sizeof longest - 1);
    for (int i = 9; i < 4990; i += 10) {
        longest[i] = ' ';
    }
    s_chat[4].role = GADGET_ROLE_MUSE;
    s_chat[4].truncated = 1;
    s_chat[4].text = longest;
    send(GADGET_EV_CHAT, GADGET_CHAT_DONE, 4);
    send(GADGET_EV_MUSE, GADGET_MUSE_IDLE, 0);
    CHECK(!seen("1:09"));
    send(GADGET_EV_GESTURE, GADGET_GESTURE_RIGHT, 0);
    CHECK(seen("1:09") && !s_exited);

    /* Nothing sent while offline, or refused later: it says so, then recovers. */
    s_send_result = GADGET_ERR_OFFLINE;
    send(GADGET_EV_GESTURE, GADGET_GESTURE_LEFT, 0);
    tap("Weather");
    CHECK(seen("Offline. Check Wi-Fi") && seen("1:09"));
    s_connected = 0;
    send(GADGET_EV_CONNECTION, 0, 0);
    send(GADGET_EV_TIMER, 2, 0);
    s_pct = 9;
    send(GADGET_EV_SCREEN, 1, 0);
    CHECK(seen("Offline") && seen(LV_SYMBOL_BATTERY_EMPTY " 9%"));
    picture("4-offline-low-battery");
    send(GADGET_EV_CONNECTION, 1, 0);
    s_charging = 1;
    send(GADGET_EV_SCREEN, 1, 0);
    CHECK(seen("Ready") && seen(LV_SYMBOL_CHARGE " 9%"));
    s_send_result = 9;
    tap(LV_SYMBOL_ENVELOPE "  Ask Muse");
    tap("My day");
    send(GADGET_EV_DONE, 9, GADGET_ERR_TIMEOUT);
    CHECK(seen("Muse didn't get that") && seen("1:09"));

    /* A swipe right on Home closes it. */
    send(GADGET_EV_GESTURE, GADGET_GESTURE_RIGHT, 0);
    CHECK(s_exited);
    muse_apps_ui_stop();
    printf("pocket: all checks passed\n");
    return 0;
}
