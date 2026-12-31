/*
 * Pocket: a home screen for a battery-powered Muse gadget.
 *
 *   Home   the time and date, the battery as a ring round the edge, and what
 *          Muse is doing. Tap the pill to ask.
 *   Ask    ready-made questions (prompts.h). One tap sends one to Muse.
 *   Reply  Muse's answer, growing as it is written. Drag to scroll.
 *
 * Swipe right goes back, or closes Pocket from Home. The talk button stays
 * Muse's, so you can talk from any page; the answer opens the Reply page.
 *
 * Built by ../../build.sh apps; tested by ../../test.sh.
 */
#include <string.h>

#include "gadget.h"
#include "prompts.h"

GADGET_MANIFEST("{\"api\":\"1.5\",\"name\":\"pocket\",\"title\":\"Pocket\",\"icon\":\"home\",\"color\":\"mint\","
                "\"requires\":[\"touch\"],\"uses\":[\"chat.read\",\"chat.send\",\"battery\",\"vibration\"]}");

/* The SDK's house style: muted colours on charcoal, which suits an AMOLED. */
#define BG 0x121214
#define BUTTON 0x2B2B35
#define RING 0x23232B
#define SAGE 0x5FA87D
#define CORAL 0xC05A50
#define SLATE 0x5E7FA6
#define LAV 0x8E8CA8
#define PALE 0xD8D5CC
#define GOLD 0xC7A252

#define N_PROMPTS ((int32_t)(sizeof prompts / sizeof prompts[0]))
#define LOW_BATTERY 15       /* percent: the ring turns coral at and below it */
#define TICK 1               /* timer ids */
#define NOTICE 2
#define NOTICE_MS 4000

enum { HOME, ASK, REPLY, PAGES };

static int32_t page[PAGES], shown;
static int32_t ring, clock_label, date_label, battery_label, status_label, ask_button;
static int32_t chip[N_PROMPTS];
static int32_t reply_title, reply_label, reply_box, back[PAGES];
static int32_t battery, buzzer;
static int32_t mode, busy, online, noticed;
static int32_t wanted;       /* 1 while an answer this app or the talk button asked for is due */
static int32_t reply_id;
static int32_t send_op, last_minute = -1;
static char text[4096];      /* a message: the gadget keeps up to 4 KB of each */

/* ---- The clock: US rules, from prompts.h's offset ---- */

/* Days since 1970-01-01 to a date (Howard Hinnant's civil_from_days). */
static void civil(int32_t days, int32_t *y, int32_t *m, int32_t *d)
{
    int32_t z = days + 719468, era = (z >= 0 ? z : z - 146096) / 146097;
    int32_t doe = z - era * 146097;
    int32_t yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365;
    int32_t doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    int32_t mp = (5 * doy + 2) / 153;
    *d = doy - (153 * mp + 2) / 5 + 1;
    *m = mp < 10 ? mp + 3 : mp - 9;
    *y = yoe + era * 400 + (*m <= 2);
}

static int32_t weekday(int32_t days)   /* 0 is Sunday; 1970-01-01 was a Thursday */
{
    return (days % 7 + 11) % 7;
}

/* Seconds east of UTC at utc: daylight time runs from 2:00 standard on the
 * second Sunday of March to 2:00 daylight on the first Sunday of November. */
static int32_t offset_at(int64_t utc)
{
    int32_t std = TZ_STANDARD_MINUTES * 60;
    if (!TZ_US_DAYLIGHT) {
        return std;
    }
    int64_t local = utc + std;             /* standard time all year, so its changes are 2:00 and 1:00 */
    int32_t days = (int32_t)(local / 86400), secs = (int32_t)(local % 86400), y, m, d;
    civil(days, &y, &m, &d);
    int32_t first_sunday = 1 + (7 - weekday(days - d + 1)) % 7;
    int32_t on;
    if (m == 3) {
        int32_t change = first_sunday + 7;
        on = d > change || (d == change && secs >= 2 * 3600);
    } else if (m == 11) {
        on = d < first_sunday || (d == first_sunday && secs < 3600);
    } else {
        on = m > 3 && m < 11;
    }
    return std + (on ? 3600 : 0);
}

static char *put(char *p, const char *s)
{
    while (*s) {
        *p++ = *s++;
    }
    *p = 0;
    return p;
}

static char *put_number(char *p, int32_t n, int32_t digits)
{
    char b[12];
    int32_t i = 0;
    do {
        b[i++] = (char)('0' + n % 10);
        n /= 10;
    } while (n > 0 || i < digits);
    while (i > 0) {
        *p++ = b[--i];
    }
    *p = 0;
    return p;
}

static void show_time(void)
{
    static const char *const names[] = {"Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat"};
    static const char *const months[] = {"Jan", "Feb", "Mar", "Apr", "May", "Jun",
                                         "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"};
    int64_t utc = sys_time() / 1000;
    char s[32], *p;
    if (utc <= 0) {                        /* not set until the gadget has been online */
        ui_set_text(clock_label, P_TEXT, "--:--");
        ui_set_text(date_label, P_TEXT, "Setting the clock");
        return;
    }
    int64_t local = utc + offset_at(utc);
    int32_t minute = (int32_t)(local / 60);
    if (minute == last_minute) {
        return;
    }
    last_minute = minute;
    int32_t days = (int32_t)(local / 86400), secs = (int32_t)(local % 86400), y, m, d;
    int32_t hour = secs / 3600, shown_hour = CLOCK_24H ? hour : (hour + 11) % 12 + 1;
    p = put_number(s, shown_hour, CLOCK_24H ? 2 : 1);
    p = put(p, ":");
    put_number(p, secs / 60 % 60, 2);
    ui_set_text(clock_label, P_TEXT, s);
    civil(days, &y, &m, &d);
    p = CLOCK_24H ? s : put(s, hour < 12 ? "AM  " : "PM  ");
    p = put(p, names[weekday(days)]);
    p = put(p, " ");
    p = put_number(p, d, 1);
    p = put(p, " ");
    put(p, months[m - 1]);
    ui_set_text(date_label, P_TEXT, s);
}

/* ---- Battery and status ---- */

static void show_battery(void)
{
    gadget_reading_t r;
    char s[24], *p;
    if (battery <= 0 || dev_read(battery, &r, sizeof r) < 0) {
        ui_set(battery_label, P_HIDDEN, 1);
        return;
    }
    int32_t pct = (int32_t)(r.v[DEV_BATTERY_PERCENT] + 0.5f);
    int32_t charging = r.v[DEV_BATTERY_CHARGING] > 0;
    pct = pct < 0 ? 0 : pct > 100 ? 100 : pct;
    int32_t color = charging ? GOLD : pct <= LOW_BATTERY ? CORAL : SAGE;
    p = put(s, charging ? SYM_CHARGE " " : pct <= LOW_BATTERY ? SYM_BATTERY_EMPTY " " : pct <= 60 ? SYM_BATTERY_2 " "
                                                                                        : SYM_BATTERY_FULL " ");
    p = put_number(p, pct, 1);
    put(p, "%");
    ui_set(battery_label, P_HIDDEN, 0);
    ui_set_text(battery_label, P_TEXT, s);
    ui_set(battery_label, P_TEXT_COLOR, color);
    ui_style(ring, PART_INDICATOR, P_ARC_COLOR, color);
    ui_set(ring, P_VALUE, pct);
}

static void show_status(void)
{
    static const char *const names[] = {"Ready", "Listening", "Thinking", "Speaking", "Something went wrong"};
    int32_t m = mode < MUSE_IDLE || mode > MUSE_ERROR ? MUSE_IDLE : mode;
    int32_t working = m == MUSE_THINKING || (m == MUSE_IDLE && busy);
    const char *s = !online ? "Offline" : working ? "Thinking" : names[m];
    int32_t color = !online || m == MUSE_ERROR ? CORAL : m == MUSE_LISTENING ? GOLD : m == MUSE_SPEAKING ? SAGE
                  : working ? SLATE : LAV;
    if (!noticed) {
        ui_set_text(status_label, P_TEXT, s);
        ui_set(status_label, P_TEXT_COLOR, color);
    }
    ui_set_text(reply_title, P_TEXT, online && !working && m == MUSE_IDLE ? "Muse" : s);
    ui_set(reply_title, P_TEXT_COLOR, color);
}

/* Something the person should see for a few seconds in place of the status. */
static void notice(const char *s)
{
    noticed = 1;
    ui_set_text(status_label, P_TEXT, s);
    ui_set(status_label, P_TEXT_COLOR, CORAL);
    sys_timer(NOTICE, NOTICE_MS, 0);
}

/* ---- Pages ---- */

static void show(int32_t p)
{
    for (int32_t i = 0; i < PAGES; i++) {
        ui_set(page[i], P_HIDDEN, i != p);
    }
    ui_set(ring, P_HIDDEN, p != HOME);
    shown = p;
}

static void go_back(void)
{
    if (shown == HOME) {
        sys_exit();
    } else {
        wanted = 0;
        show(HOME);
    }
}

static void set_reply(const char *s)
{
    ui_set_text(reply_label, P_TEXT, s);
}

/* The newest message, when it is Muse's. */
static void show_reply(int32_t id)
{
    if (chat_info(id, CHAT_INFO_ROLE) != ROLE_MUSE) {
        return;
    }
    int32_t n = chat_text(id, 0, text, sizeof text - 4);
    if (n <= 0) {
        return;
    }
    if (chat_info(id, CHAT_INFO_TRUNCATED) == 1) {
        put(text + n, "...");
    }
    if (id != reply_id) {
        reply_id = id;
        ui_scroll_to(reply_box, 0, 0, 0);
    }
    set_reply(text);
    if (wanted && shown != REPLY) {
        show(REPLY);
    }
}

static void ask(int32_t i)
{
    static const float tap_ms[] = {25};
    if (send_op > 0) {
        return;                            /* the last one is still on its way */
    }
    int32_t op = chat_send(prompts[i].ask);
    if (op < 0) {
        notice(op == ERR_OFFLINE ? "Offline. Check Wi-Fi" : "Couldn't send that");
        show(HOME);
        return;
    }
    send_op = op;
    wanted = 1;
    if (buzzer > 0) {
        dev_call(buzzer, DEV_VIBRATION_BUZZ, tap_ms, sizeof tap_ms, "");
    }
    set_reply(prompts[i].ask);
    show(REPLY);
}

/* ---- Building the screen ---- */

static int32_t box(int32_t parent)
{
    int32_t o = ui_create(W_OBJ, parent);
    ui_set(o, P_BG_OPA, OPA_TRANSP);
    ui_set(o, P_BORDER_WIDTH, 0);
    ui_set(o, P_PAD_ALL, 0);
    ui_set(o, P_SCROLLABLE, 0);
    ui_set(o, P_CLICKABLE, 0);             /* touches go through, so swipes reach the app */
    return o;
}

static int32_t label(int32_t parent, int32_t font, int32_t color, const char *s)
{
    int32_t l = ui_create(W_LABEL, parent);
    ui_set(l, P_TEXT_FONT, font);
    ui_set(l, P_TEXT_COLOR, color);
    ui_set(l, P_TEXT_ALIGN, TEXT_ALIGN_CENTER);
    ui_set_text(l, P_TEXT, s);
    return l;
}

static int32_t pill(int32_t parent, int32_t w, int32_t h, int32_t color, int32_t text_color, const char *s)
{
    int32_t b = ui_create(W_BUTTON, parent);
    ui_set(b, P_WIDTH, w);
    ui_set(b, P_HEIGHT, h);
    ui_set(b, P_RADIUS, RADIUS_CIRCLE);
    ui_set(b, P_BG_COLOR, color);
    ui_set(b, P_SHADOW_WIDTH, 0);
    ui_style(b, PART_MAIN | STATE_PRESSED, P_BG_COLOR, SLATE);
    ui_on(b, UI_CLICKED);
    ui_align(label(b, FONT_20, text_color, s), ALIGN_CENTER, 0, 0);
    return b;
}

GADGET_EXPORT(on_start) void on_start(void)
{
    int32_t w = sys_info(INFO_SCREEN_WIDTH), h = sys_info(INFO_SCREEN_HEIGHT);
    int32_t s = w < h ? w : h, margin = s / 30, inset = sys_info(INFO_SAFE_INSET);
    int32_t inner = w - 2 * inset, touch = s / 8 > 48 ? s / 8 : 48;
    ui_set(UI_ROOT, P_BG_COLOR, BG);

    /* The battery ring, on Home only. */
    ring = ui_create(W_ARC, UI_ROOT);
    ui_set(ring, P_WIDTH, s - 2 * margin);
    ui_set(ring, P_HEIGHT, s - 2 * margin);
    ui_align(ring, ALIGN_CENTER, 0, 0);
    ui_set(ring, P_CLICKABLE, 0);
    ui_set(ring, P_BG_START_ANGLE, 0);
    ui_set(ring, P_BG_END_ANGLE, 360);
    ui_set(ring, P_ROTATION, 270);
    ui_set(ring, P_ARC_COLOR, RING);
    ui_set(ring, P_ARC_WIDTH, s / 58);
    ui_style(ring, PART_INDICATOR, P_ARC_WIDTH, s / 58);
    ui_style(ring, PART_INDICATOR, P_ARC_COLOR, SAGE);
    ui_style(ring, PART_KNOB, P_BG_OPA, OPA_TRANSP);
    ui_set(ring, P_VALUE, 0);

    for (int32_t i = 0; i < PAGES; i++) {
        page[i] = box(UI_ROOT);
        ui_set(page[i], P_WIDTH, w);
        ui_set(page[i], P_HEIGHT, h);
    }

    battery_label = label(page[HOME], FONT_20, SAGE, "");
    ui_align(battery_label, ALIGN_CENTER, 0, -s * 5 / 16);
    clock_label = label(page[HOME], FONT_48, PALE, "--:--");
    ui_align(clock_label, ALIGN_CENTER, 0, -s / 9);
    date_label = label(page[HOME], FONT_20, LAV, "");
    ui_align(date_label, ALIGN_CENTER, 0, 0);
    status_label = label(page[HOME], FONT_20, LAV, "");
    ui_align(status_label, ALIGN_CENTER, 0, s / 10);
    ask_button = pill(page[HOME], s * 2 / 5, touch, BUTTON, PALE, SYM_ENVELOPE "  Ask Muse");
    ui_align(ask_button, ALIGN_CENTER, 0, s / 4);

    ui_align(label(page[ASK], FONT_20, LAV, "Ask Muse"), ALIGN_CENTER, 0, -h / 2 + s / 8);
    int32_t list = ui_create(W_OBJ, page[ASK]);
    ui_set(list, P_WIDTH, inner);
    ui_set(list, P_HEIGHT, s * 5 / 8);
    ui_align(list, ALIGN_CENTER, 0, 0);
    ui_set(list, P_BG_OPA, OPA_TRANSP);
    ui_set(list, P_BORDER_WIDTH, 0);
    ui_set(list, P_PAD_ALL, 0);
    ui_set(list, P_PAD_ROW, s / 40);
    ui_set(list, P_LAYOUT, LAYOUT_FLEX);
    ui_set(list, P_FLEX_FLOW, FLEX_COLUMN);
    ui_set(list, P_SCROLL_DIR, DIR_VER);
    ui_set(list, P_SCROLLBAR_MODE, SCROLLBAR_ACTIVE);
    for (int32_t i = 0; i < N_PROMPTS; i++) {
        chip[i] = pill(list, PCT(100), touch, BUTTON, PALE, prompts[i].title);
    }

    reply_title = label(page[REPLY], FONT_20, LAV, "Muse");
    ui_align(reply_title, ALIGN_CENTER, 0, -h / 2 + s / 8);
    reply_box = ui_create(W_OBJ, page[REPLY]);
    ui_set(reply_box, P_WIDTH, inner);
    ui_set(reply_box, P_HEIGHT, s * 5 / 8);
    ui_align(reply_box, ALIGN_CENTER, 0, 0);
    ui_set(reply_box, P_BG_OPA, OPA_TRANSP);
    ui_set(reply_box, P_BORDER_WIDTH, 0);
    ui_set(reply_box, P_PAD_ALL, 0);
    ui_set(reply_box, P_SCROLL_DIR, DIR_VER);
    ui_set(reply_box, P_SCROLLBAR_MODE, SCROLLBAR_ACTIVE);
    reply_label = label(reply_box, FONT_20, PALE, "");
    ui_set(reply_label, P_WIDTH, PCT(100));
    ui_set(reply_label, P_LONG_MODE, LONG_WRAP);

    for (int32_t i = ASK; i < PAGES; i++) {
        back[i] = pill(page[i], s / 4, touch, BUTTON, LAV, SYM_LEFT "  Back");
        ui_align(back[i], ALIGN_CENTER, 0, h / 2 - s / 9);
    }

    battery = dev_find(DEV_BATTERY);
    buzzer = dev_find(DEV_VIBRATION);
    muse_talk_key(1);                      /* the talk button still talks to Muse */
    mode = muse_mode();
    online = sys_info(INFO_CONNECTED);
    show_time();
    show_battery();
    show_status();
    show(HOME);
    sys_timer(TICK, 1000, 1);
    if (chat_open() < 0) {
        notice("Can't follow the chat");
    }
}

GADGET_EXPORT(on_event) void on_event(int32_t type, int32_t a, int32_t b)
{
    static int32_t ticks;
    switch (type) {
    case EV_TIMER:
        if (a == NOTICE) {
            noticed = 0;
            show_status();
        } else {
            show_time();
            if (++ticks % 30 == 0) {
                show_battery();
            }
        }
        break;
    case EV_SCREEN:
        if (a) {                           /* the screen came back: nothing on it may be old */
            show_time();
            show_battery();
        }
        break;
    case EV_MUSE:
        mode = a;
        if (a == MUSE_LISTENING) {
            wanted = 1;                    /* the answer to what's being said opens the Reply page */
        }
        show_status();
        break;
    case EV_CONNECTION:
        online = a;
        show_status();
        break;
    case EV_CHAT:
        if (a == CHAT_BUSY) {
            busy = b;
            show_status();
        } else if (a == CHAT_CONNECTED) {
            if (b) {
                online = 1;                /* losing the chat alone isn't losing Wi-Fi */
                show_status();
            }
        } else {
            show_reply(b);
        }
        break;
    case EV_DONE:
        if (a == send_op) {
            send_op = 0;
            if (b < 0) {
                wanted = 0;
                notice("Muse didn't get that");
                show(HOME);
                sys_log("pocket: chat_send failed");
            }
        }
        break;
    case EV_GESTURE:
        if (a == GESTURE_RIGHT) {
            go_back();
        } else if (a == GESTURE_LEFT && shown == HOME) {
            show(ASK);
        }
        break;
    case EV_UI:
        if (b != UI_CLICKED) {
            break;
        }
        if (a == ask_button) {
            show(ASK);
        } else if (a == back[ASK] || a == back[REPLY]) {
            go_back();
        } else {
            for (int32_t i = 0; i < N_PROMPTS; i++) {
                if (a == chip[i]) {
                    ask(i);
                    break;
                }
            }
        }
        break;
    }
}
