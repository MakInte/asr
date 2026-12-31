/*
 * Pocket's settings: change these, then run ./build.sh apps.
 */
#pragma once

/* Your time zone: standard time's minutes from UTC (Mountain is -7 hours),
 * and 1 if it follows US daylight saving (0 for Arizona or India, which is
 * 330 minutes). */
#define TZ_STANDARD_MINUTES (-7 * 60)
#define TZ_US_DAYLIGHT 1
#define CLOCK_24H 0

/* The Ask page: what the button says, and what is sent to Muse. Plain
 * letters only: the gadget's fonts have no accents, curly quotes or emoji. */
static const struct {
    const char *title, *ask;
} prompts[] = {
    {"My day", "What's on my calendar and to-do list for the rest of today? Keep it to a few short lines."},
    {"Weather", "What's the weather for the next 12 hours where I am? Two short sentences."},
    {"News", "Give me the three most important news stories right now, one short line each."},
    {"Remember this", "I'm about to tell you something to remember. Ask me what it is."},
    {"What did I miss?", "Summarise anything that needs my attention, most urgent first, in a few short lines."},
    {"Cheer me up", "Tell me something short that will make me smile."},
};
