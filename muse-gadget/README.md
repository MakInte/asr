# Muse gadget

A battery-powered, pocket-sized [Muse](https://github.com/meta/muse-gadget-sdk)
device on the Waveshare ESP32-S3-Touch-AMOLED-1.75C: talk to Muse, hear it
answer, and run small apps on the round screen. It is separate from the voice
recorder and Project Alpha, and shares nothing with them.

**The Muse model does not run on the chip.** The gadget is a microphone,
speaker and screen for your own Muse account. What you say to it goes over
Wi-Fi to Meta's servers, so it needs Wi-Fi, and it isn't private the way the
recorder's local transcription is.

## What's in it

| Part | From |
|---|---|
| Firmware: talking, spoken replies, Wi-Fi, pairing, battery, app launcher | Meta's official SDK, pinned in `sdk.lock` (30 Dec 2026, the newest then), built with ESP-IDF v6.0.3 |
| **Pocket**, the home app in `apps/pocket` | This project |
| Timer, Stopwatch and Chat apps | Examples from Meta's SDK |

Pocket shows the time, the battery as a ring round the edge and what Muse is
doing. **Ask Muse** opens a list of ready-made questions, and the answer comes
up as text. Swipe right to go back. The questions and time zone are in
`apps/pocket/prompts.h`.

## Set it up

You need a Muse account, the Muse phone app and a **1.75C** board (32 MB). The
1.75 (16 MB) is wired differently, and `flash.sh` refuses it.

1. `./setup.sh` downloads the SDK, ESP-IDF v6.0.3 (beside any other version)
   and the app compiler.
2. Create an SDK token at <https://gadgets.muse.ai/settings/sdk-tokens> (you
   accept Meta's gadget terms there), then run `./token.sh` in a terminal and
   paste it. It is stored in `~/.config/muse-gadgets`, never in this project.
   If the gadget is already flashed and plugged in, this also gives it the
   token over USB, with no new build (`./token.sh send` does it again).
3. `./build.sh`
4. Plug in the board. `./flash.sh list` shows its serial number, then
   `./flash.sh voice SERIAL`. This **replaces what the board runs now**. It
   saves a full copy first in `~/.local/share/muse-gadgets/backups`, and asks
   before writing. That folder can be a link to another drive.
5. In the Muse app: Settings > Devices > Developer mode > **Allow community
   devices**, then Add Device and pick `MuseGadget-XXXXXX`. Follow the gadget's
   screen, on a network you trust.
6. On the gadget: Settings > turn on **Run apps**. Then `./install-apps.sh`,
   and open them from Settings > Apps.

## Using it

BOOT is the upper button on the right side. The lower one is power: press it
for screen on or off, hold 1.5 seconds to switch off.

- **Tap BOOT**: a live call. Muse talks back; press again to hang up. A call
  closes any open app.
- **Hold BOOT**: a voice note. Muse answers in text.
- **Hold BOOT 5 seconds** (on the face): forgets the pairing.
- **Drag up or down** on the face: volume. **Swipe sideways**: Settings.

The top of the face shows Wi-Fi (white; amber when the signal is weak, dark
without a connection), Bluetooth and the battery (green while charging, amber
at 20%, red at 10%). That row is this project's change to Meta's screen
(`patches/status-row.patch`; `setup.sh` applies it). It also takes the gadget's
name off the face; Settings > About still has it. `./tests/face_pictures.sh`
draws the face on this Mac.

**"Can't reach Muse"** with good Wi-Fi usually means Muse itself is asleep: Meta
suspends an idle Muse, and its server answers HTTP 502 until it is awake (seen
31 Dec 2026). The gadget asks Meta to wake it, which Meta may refuse. Opening the
Muse phone app wakes it, so keep the app installed. Other owners report the same
(issues 701, 964 and 996 in meta/muse-gadget-sdk, open on 31 Dec 2026). To keep
it awake, ask Muse for a scheduled task that silently checks the time every 5
minutes and skips a run while you're talking to it. It runs in Meta's cloud, not
on the gadget. Muse may choose a longer gap to fit your daily run budget (8
minutes here). Being tested since 31 Dec 2026.

## Hands-free ("Hey Muse")

`./build.sh handsfree`, then `./flash.sh handsfree SERIAL`, and turn on Sound >
Wake word in Settings. The microphone then stays on with the screen off, so
**the battery lasts much less**. A false trigger starts a call, which sends
sound to Meta until it ends.

The phrase can't be changed in a setting: it is a trained model. Tried on this
Mac with 28 synthetic voices at two speeds (not real people), Meta's model
fired on:

| Said | Fired |
|---|---|
| "Hey Muse" | 79% |
| "Hey Musik", said like "music" | 16% |
| "Hey Musik", said "moo-ZEEK" | 0% |

A different phrase needs its own model, trained for it and tested against
everyday talk for false triggers.

## Tests

`./test.sh` runs Pocket on this Mac over the SDK's real screen code: taps,
replies, offline and low battery, text staying inside the round glass, and the
clock against the Mac's time zone data over three years. Pictures land in
`out/pictures`.

## Not tried yet

The voice firmware runs on a 1.75C, and its screen, touch, microphones and
speaker work. It is paired, and a 23-second call connected and played Muse's
reply (31 Dec 2026). Battery life and the apps haven't been checked on a board.
Hands-free hasn't run on one: it uses a
memory setting Meta measured on another board
(`config/handsfree-waveshare-s3-175c`). If the gadget stays Offline with it, go
back to `voice`.

## Keep private

- `sdk/` and `out/` are not committed. Once you have a token, **the firmware
  contains it**: don't share a build.
- `config/keep-off.txt` lists boards `flash.sh` must refuse. Not committed.

## Licences

Meta's SDK is Apache-2.0, with other terms for some parts, including the
Jollybot face; see `sdk/esp32/README.md`. This project downloads it rather than
copying it. Not affiliated with Meta.
