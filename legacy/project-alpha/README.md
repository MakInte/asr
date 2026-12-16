# Project Alpha

A copy of the voice recorder for the **ESP32-S3-Touch-AMOLED-1.75-G** (the GPS version, with
the Quectel LC76G and a ceramic antenna). Everything the voice recorder does, plus a GPS log
with timestamps that runs whether or not it is recording. It is kept separate from the
voice recorder at every step:

| | Voice recorder | Project Alpha |
|---|---|---|
| Code | `asr/legacy/voice-recorder/` | `asr/legacy/project-alpha/` |
| Files on the SD card | `/rec/` | `/alpha/` (recordings), `/alpha/gps/` (GPS logs) |
| File names | `recorder1_REC-…-IST.wav` | `alpha1_REC-…-MST.wav`, `alpha1_GPS-YYYYMMDD-MST.csv` (zone as set) |
| Time zone | India (IST), fixed | **Time zone** setting on the device (now Mountain); the Mac follows it |
| Google Drive folder | Voice Recorder | Project Alpha |
| On the Mac | `asr/recordings/`, `conversations/` | `asr/alpha/recordings/`, `alpha/conversations/`, `alpha/maps/` |
| Daily Mac job | `com.voicerecorder.fetch` | `com.projectalpha.fetch` (log `~/Library/Logs/alpha-fetch.log`) |

A card moved from the voice recorder keeps its `/rec/` files untouched; Project Alpha
neither plays nor uploads them. Put the card back in the voice recorder to upload any it
hadn't sent.

The factory firmware of this board is saved as `firmware/factory-backup-alpha.bin`.

## GPS

- On the record screen, the third status item is the GPS: **green with a number** = position
  fixed (the number is satellites used), **amber** = searching, **grey** = not answering.
- Every minute (setting **GPS log every**, `gps-log`: 1 = every second, 0 = off) a line goes
  to `/alpha/gps/GPS-YYYYMMDD-ZONE.csv` on the SD card (e.g. `GPS-20261206-MST.csv`), one file per local day:

  ```
  time_local,time_utc,fix,latitude,longitude,altitude_m,accuracy_hdop,sats_used,sats_in_view,best_signal_db,speed_kmh,fix_age_s,recording
  2026-12-06T16:05:17-07:00,2026-12-06T23:05:17Z,1,39.7393000,-104.9848000,1609.3,0.73,18,27,30,0.9,0,0
  ```

  `fix` 0 means no position at that moment; the line then repeats the last known position
  with `fix_age_s`, or leaves it empty if there has been none. `recording` is 1 while
  recording. HDOP under 1 is excellent, 1-2 good (a few metres), above 5 poor.
- Each recording's WAV carries the position too (an `ICMT` tag: `GPS lat,lon hdop … age …`).
- The clock is set from GPS when it's more than 5 s out, so file names are right without Wi-Fi.
- Over USB: `gps` (fix, satellites, position, the log file's last line), `gps raw` (also the
  last NMEA sentences), `gps dump` (today's log; `gps dump 20261206` for another day),
  `gps reset`, `set gps-log 1`.
- Hardware notes: the LC76G is on the shared I2C bus (addresses 0x50/0x54, Quectel's I2C
  read protocol) and its reset is EXIO7 on the TCA9554 expander. It stays in reset until
  that line is pulsed, which the firmware does at start and whenever it goes quiet for 30 s.
- First fix outdoors or near a window: about 20 s. Indoors away from windows there may be
  none; the log then shows `fix` 0 with the satellites it can see.

## Time zone

The board's clock chip keeps UTC (set from the internet or GPS), so the local time zone is a
setting: **Settings → Time zone** on the device (tap − / + to step through the list), or over USB:

```
settings                      # shows the current zone and the list
set timezone pacific          # by name, number, or IANA name (America/Los_Angeles)
```

Zones: hawaii, alaska, pacific, arizona (no daylight saving), mountain, central, eastern, utc,
uk, central-europe, india, japan, sydney. Daylight saving is automatic. A change takes effect
at once (clock, new file names, GPS log) and is kept through restarts and reflashing; the
`menuconfig` value (Project Alpha → Starting time zone) is only the starting value.

File names carry the zone they were made in (`REC-…-MST.wav`, `REC-…-PDT.wav`,
`GPS-20261206-MST.csv`), so older files, including the IST ones from before 6 Dec 2026, keep
reading correctly. The GPS log starts a new file when the zone changes (daylight saving, or a
new setting); the old one uploads as finished.

The Mac follows the device: each upload's Drive description ends with "device time zone
America/Denver", and `vrec fetch` saves the newest in `alpha/recordings/.device-timezone`. Day
folders, summaries and maps use that zone. To pin a zone on the Mac instead, add
`timezone = "America/Denver"` under `[fetch]` in `server/config.toml`. A day's map takes every GPS
point that falls on that date, from whichever logs hold it.

## Live tracking on the Mac (device tracker)

The device tracker (`~/dockerapps/device-tracker`, map at http://localhost:8009) shows every
device's track and pins each AI-summarised conversation, with its summary and recordings playable.
While on a Wi-Fi network that can reach the Mac, the device also sends its position, battery and
recording state there every minute:

- Setting **Live position every** (`set live-report 60`; 0 = off).
- Firmware settings (`idf.py menuconfig` → Project Alpha → Device tracker): host
  `your-mac.local` (found with mDNS), port 8010, and the device token, which lives in
  `secrets.defaults` as `CONFIG_VREC_TRACKER_TOKEN` (same as `DEVICE_TOKENS` in the tracker's `.env`)
  and is sent to the board's encrypted storage with `tools/provision_secrets.py`, not built in.
- Reports go only over TLS, trusting only the certificate in `CONFIG_VREC_TRACKER_CERT`
  (one base64 DER line), checked for the name `CONFIG_VREC_TRACKER_CERT_NAME`. Anyone on the
  same Wi-Fi can answer to `your-mac.local`; without the tracker's key they can't finish the
  handshake, so they never get the token or your position. The tracker (outside this repo)
  must therefore serve its device port over HTTPS. The simplest way is a TLS proxy on port
  8010 (stunnel, Caddy or nginx) using the receiver's `server/tls/receiver-cert.pem` and
  `receiver-key.pem`, forwarding to the tracker on localhost; then paste the value of the
  `vrec cert` line as `CONFIG_VREC_TRACKER_CERT` and keep the name `vrec-receiver`. With no
  certificate set, live reports stay off ("Tracker certificate not set" on screen) and the
  track fills in from the day's GPS log.
- Over USB the log shows `Live reports reaching …` once it works. A wrong token shows
  "Tracker token doesn't match" on screen.

Away from home the device just keeps its SD card log; the track fills in when the day's log arrives.

## Getting the GPS data and mapping it

**From Drive (automatic):** once a day is over (local midnight), the board
uploads that day's GPS log to the Project Alpha folder with its recordings. On the Mac:

```bash
cd ~/PycharmProjects/asr/legacy/project-alpha/server
uv run vrec fetch --login           # once, approving the same Google account
uv run vrec fetch                   # or: uv run vrec fetch-schedule install  (daily)
uv run vrec gps-map                 # make the map files
```

**From the SD card (straight away):** switch the board off, put the card in the Mac, and copy
`/alpha/gps/*.csv` into `asr/alpha/gps-live/<date>/`, then run `vrec gps-map`.

`vrec gps-map` writes `asr/alpha/maps/<date>/`:

| File | Open with |
|---|---|
| `map.html` | Any browser: OpenStreetMap with the track, each point's time, and a pin where each recording started |

Recording pins use the position stored in each WAV, so a day's recordings can be mapped before its
GPS log arrives (the log uploads after midnight). To map today so far:
`uv run vrec fetch --day YYYY-MM-DD && uv run vrec gps-map --day YYYY-MM-DD`.
| `track.kml` | **Google Earth** (double-click it, or File → Open) and **Google My Maps** (Import). Includes a time slider |
| `track.gpx` | OsmAnd, Organic Maps, gpx.studio, QGIS, Garmin BaseCamp, Strava |
| `track.geojson` | QGIS, geojson.io, uMap, Felt |

The raw CSV also imports directly into Google My Maps and Google Earth Pro (choose
`latitude`/`longitude` as the position columns).

---

## Google Drive setup (once)

The recorder signs in with Google's sign-in for devices without a keyboard. You create the
"app" it signs in as, in your own Google account:

1. Go to **console.cloud.google.com**, sign in, and create a project (e.g. "Voice Recorder").
2. **APIs & Services → Library**: search for **Google Drive API** and click **Enable**.
3. **Google Auth Platform** (also called **OAuth consent screen**) → **Get started**: enter an
   app name and your email, choose **External** audience, and finish.
4. **Audience**: click **Publish app** and confirm. While an app is in "Testing", Google ends
   its sign-ins after 7 days. The recorder only asks for access to files it creates
   (`drive.file`), which Google lets you publish without a review.
5. **Clients → Create client**: application type **TVs and Limited Input devices**, any name,
   **Create**. Copy the **Client ID** and **Client secret**.
6. Paste both into `firmware/secrets.defaults` (`CONFIG_VREC_GOOGLE_CLIENT_ID` and
   `CONFIG_VREC_GOOGLE_CLIENT_SECRET`) and send them to the board with
   `tools/provision_secrets.py` (see **Device secrets** in section 2). No rebuild is needed.

When the recorder next has Wi-Fi it shows **Connect Google Drive** with a code. Open
**google.com/device** on your phone, enter the code, and approve. Google will warn that the
app isn't verified: that's expected for an app you made yourself. Choose **Advanced → Go to
… (unsafe)** and allow it. The recorder then creates a **Voice Recorder** folder in your
Drive and uploads into it. You only do this once; the sign-in survives restarts.

To disconnect the recorder, remove it at **myaccount.google.com → Security → Third-party
apps with account access**. It will show a new sign-in code next time.

To upload to a Mac running `vrec serve` instead, choose **Upload recordings to → Mac** in
`idf.py menuconfig` and put the Mac's certificate line (`uv run vrec cert` in `server/`) in
`firmware/secrets.defaults` as `CONFIG_VREC_SERVER_CERT`. Uploads to the Mac go over TLS and
trust only that certificate; with none set, the board uploads nothing to the Mac.

## What you get for each recording

```
Voice Recorder/2026-11-15/recorder1_REC-20261115-101500/
├── clips/
│   ├── 0001_Ravi_00m00s.wav
│   ├── 0002_Speaker-2_00m06s.wav
│   └── ...
├── manifest.csv        file, speaker, start, end, duration (seconds)
├── manifest.json       the same, plus recording time and device
└── original.wav        the full recording
```

Clips are 16 kHz mono WAV, at most 15 seconds long, which is the format Whisper and
IndicConformer expect and short enough that Whisper doesn't cut off Kannada text.

## 1. Set up the Mac server (once)

1. Install **Google Drive for desktop** from google.com/drive/download and sign in. Your Drive
   then appears in Finder under `~/Library/CloudStorage/GoogleDrive-…/My Drive`.
2. Create the config:

   ```bash
   cd ~/PycharmProjects/asr/legacy/voice-recorder/server
   cp config.example.toml config.toml
   ```

   In `config.toml`, set `token` to a password of your choice and `output` to a folder in
   your Drive, for example
   `output = "~/Library/CloudStorage/GoogleDrive-you@gmail.com/My Drive/Voice Recorder"`.
3. Start it:

   ```bash
   uv run vrec serve
   ```

   The first run downloads the speech models (about 35 MB). If macOS asks whether Python may
   accept incoming connections, click **Allow**, or the board can't reach it.

   The receiver only speaks HTTPS. On its first run it makes a self-signed certificate and key
   in `server/tls/` (readable only by you) and prints the certificate's SHA-256 fingerprint and
   a `CONFIG_VREC_SERVER_CERT="…"` line. That line goes into the firmware (section 2): the board
   then uploads only to a Mac holding this key, so another computer answering to the Mac's
   `.local` name on the same Wi-Fi can't collect the token or the recordings. `uv run vrec cert`
   prints the same without starting the server. There is no plain-HTTP mode. If you delete
   `server/tls/`, a new certificate is made and every board must be rebuilt with the new line.

## 2. Flash the board (once)

This firmware is for the **1.75 and 1.75-B** (16 MB flash, microSD slot). It will not work on
the aluminium-case 1.75C. To check which board you have, connect it and run
`esptool flash-id`: 16 MB means 1.75 or 1.75-B.

1. Copy `firmware/secrets.defaults.example` to `firmware/secrets.defaults` and fill in your
   Wi-Fi details and the same token as the Mac. When uploading to the Mac, also paste the
   `CONFIG_VREC_SERVER_CERT="…"` line that `vrec serve` or `uv run vrec cert` printed
   (section 1), then delete the generated `firmware/sdkconfig` file (it caches old values).
   After flashing, the USB log shows `Uploads only to the Mac whose certificate has SHA-256 …`:
   it must match the fingerprint the Mac printed.
2. Connect the board by USB-C and find its port with `ls /dev/cu.usbmodem*`.
3. **Read "Flash and NVS encryption" below first: the first boot burns eFuses for good.**
   Back up the factory firmware, erase the board (this also wipes any plain-text secrets an
   older build left in flash), then build and flash:

   ```bash
   cd ~/PycharmProjects/asr/legacy/voice-recorder/firmware
   source ~/esp/esp-idf/export.sh
   esptool --port /dev/cu.usbmodem1101 read-flash 0 0x1000000 factory-backup.bin   # before the first encrypted boot
   idf.py -p /dev/cu.usbmodem1101 erase-flash
   idf.py -p /dev/cu.usbmodem1101 flash monitor        # first time only: the board encrypts itself
   ```

   The first boot takes about a minute while the board encrypts its flash: don't unplug it.
   From then on, flash new builds with `idf.py -p /dev/cu.usbmodem1101 encrypted-flash monitor`
   (plain `flash` writes unencrypted data the board can no longer run). Press `Ctrl+]` to leave
   the monitor. If flashing hangs at "Connecting", hold **BOOT** while plugging the board in.
   To restore the factory firmware later (development mode only):
   `esptool --port /dev/cu.usbmodem1101 write-flash --encrypt 0 factory-backup.bin`.

4. Send the device secrets to the board (below). The board starts without Wi-Fi until you do.

Insert a microSD card (32 GB, FAT32) before recording.

### Flash and NVS encryption

Without encryption, anyone holding the board can copy its flash chip with `esptool read-flash`
and read whatever is in it. The firmware is therefore built with **flash encryption** and
**NVS encryption** on (`sdkconfig.defaults`):

- The bootloader, partition table, app and the `nvs_keys` partition are stored encrypted
  (XTS-AES) with a key the chip generates on first boot and keeps in a read-protected eFuse.
  Software, esptool and JTAG can't read that key.
- NVS (settings, the Google Drive sign-in, the device secrets) is encrypted with keys the board
  generates on first boot into `nvs_keys` (`partitions.csv`), which flash encryption protects.
- The USB log says `Flash encryption is off` or `… in development mode` at start when the
  board isn't fully protected.

**The eFuse burns are permanent.** On the first boot of this firmware the bootloader burns the
key into a free eFuse key block and sets `SPI_BOOT_CRYPT_CNT`, then encrypts the flash in place. The
key can never be read or changed and the eFuse block is used for good. From then on the board
only runs firmware written with `idf.py encrypted-flash` (or `esptool --encrypt`), and
`esptool read-flash` returns ciphertext. In development mode encryption can be turned off again
with `espefuse.py burn_efuse SPI_BOOT_CRYPT_CNT`, but that counter has three bits, so the board
can only switch between encrypted and plain a few times in its life.

**Development mode** (the normal build) is for the bench. It stops someone reading secrets from
a copied flash chip, but not someone with the board and a USB cable: ROM download mode can still
write firmware that the chip encrypts for them, which could then read NVS, and JTAG stays on.

**Release mode** is for a board that leaves your hands:

```bash
idf.py -B build-release -D SDKCONFIG=build-release/sdkconfig -D VREC_EXTRA_DEFAULTS=sdkconfig.release build
idf.py -B build-release -p /dev/cu.usbmodem1101 encrypted-flash monitor   # onto a development-mode board
```

Its first boot also permanently disables JTAG, manual encryption in ROM download mode and reading
plain flash, and switches the ROM loader to Secure Download mode (`sdkconfig.release`). None of
this can be undone, and **this firmware has no over-the-air updates**, so a release board whose
key the chip generated itself can never be given new firmware. If you might need to update it,
make the key on the Mac and burn it **before** the board's first encrypted boot, then keep
`flash_key.bin` offline (anyone holding it can decrypt that board's flash):

```bash
espsecure.py generate_flash_encryption_key flash_key.bin
espefuse.py --port /dev/cu.usbmodem1101 burn_key BLOCK_KEY0 flash_key.bin XTS_AES_128_KEY
# later updates: encrypt on the Mac, then write the result as-is
espsecure.py encrypt_flash_data --aes_xts --keyfile flash_key.bin --address 0x20000 \
    --output app-encrypted.bin build-release/voice_recorder.bin
```

**Moving a board from older firmware.** Older builds had the Wi-Fi passwords, upload and tracker
tokens and the Google client secret in plain text in flash, and the Drive sign-in in plain NVS.
If such a board was ever out of your hands, change those Wi-Fi passwords and tokens, reset the
Google client secret (Cloud Console → Clients → your client → reset secret; update
`secrets.defaults` on the Mac too), and remove the recorder at **myaccount.google.com →
Security → Third-party apps**. Always `erase-flash` before the first encrypted flash (step 3)
so no plain copies stay behind; settings return to their defaults and Drive needs signing in
again.

**What this doesn't cover.**

- Recordings and GPS logs on the SD card are not encrypted: whoever has the card can play them.
- Secure Boot is not enabled, so firmware isn't signed. In release mode a foreign app can't be
  encrypted for the board, but Secure Boot V2 (with a signing key you keep) would also make the
  chip refuse it outright.
- Anyone with the board and a USB cable can still *replace* device secrets over the console
  (`secret set …`), though never read them.
- **The Google client secret is still on the board** (now in encrypted NVS rather than the
  image). Google's sign-in for "TVs and Limited Input devices" requires the client secret both
  when the board exchanges its sign-in code and every hour when it refreshes its access token,
  so the board can't work without it. Taking it off the device needs a redesign: for example
  the Mac (or a small token service) keeps the secret and the refresh token and hands the board
  only short-lived access tokens. Google treats secrets of installed apps as not truly
  confidential; the valuable item is the refresh token (Drive access limited to files the
  recorder created), which is in encrypted NVS and is revoked by removing the app in your Google
  account.

### Device secrets

Wi-Fi names and passwords, the Mac upload token, the Google client ID and secret (and Project
Alpha's tracker token) are **not built into the firmware**: anyone who reads the flash chip of
a lost board would find them there. The board keeps them in its NVS storage, which is encrypted
(see **Flash and NVS encryption**), and they survive reflashing. Send them over USB from
`secrets.defaults`:

```bash
cd ~/PycharmProjects/asr/legacy/project-alpha/firmware
source ~/esp/esp-idf/export.sh                      # provides pyserial
python tools/provision_secrets.py --dry-run         # what would be set or removed (no values shown)
python tools/provision_secrets.py --port /dev/cu.usbmodem1101
```

The script types `secret set NAME VALUE` for each value into the board's USB console (an empty
value removes it), prints which are now set, and restarts the board. You can also type the
commands yourself in `idf.py monitor`: `secrets` lists the names and whether each is set,
`secret set wifi2-password …`, `secret clear wifi2-ssid`, then `restart`. Values are never
printed back. Changing a Wi-Fi password or token this way needs no rebuild.

The entries stay in `secrets.defaults` (the Mac's `vrec fetch` reads the Google client from
there too), and `menuconfig` still lists them under **Device secrets** so that file loads
without warnings, but the firmware never reads them at build time.

## 3. Using it

- **Tap the big button** (or press **BOOT**) to start or stop. The ring shows the mic level.
- **Play last** replays the newest recording. **Swipe left** for the recordings list: tap one
  to play it, hold to delete it. Ticks mark recordings already on the Mac; arrows mark ones
  still waiting to upload. Playback needs a speaker plugged into the 2-pin speaker socket.
- The top of the screen shows the battery (⚡ while charging) and the date and time (MST, or MDT in summer). The
  board's clock chip keeps time while it's off, so file names are right even without Wi-Fi;
  it's corrected from the internet whenever Wi-Fi is available.
- Recordings are named by their local start time (`REC-20261206-160512-MST.wav`), carry the
  same time as a recording-date tag inside the WAV, and use it as their date in Google Drive.
- Uploaded recordings stay on the card for playback. When less than 1 GB is free, the oldest
  uploaded ones are deleted automatically; recordings not yet on the Mac are never deleted.
- The screen turns off after 30 s; tap once to wake it (that tap doesn't stop recording).
- **Switching off to save battery:** swipe right from the record screen to the **Power** page
  and tap **Switch off**. A recording in progress is stopped and saved first; recordings not
  yet uploaded stay on the card and upload next time. Press **PWR** briefly to switch on again.
  Holding PWR for several seconds also switches it off (it doesn't save a running recording
  first). The clock keeps time while it's off. Over USB: `poweroff`.
- Bottom of the screen: Wi-Fi and Mac status (green = connected), files waiting/sent, SD space.
- While recording, a new file starts every 10 minutes so uploads begin sooner.

### Settings (no rebuild needed)

Swipe left twice for the **Settings** page, or type commands over USB (`settings`,
`set NAME VALUE`). Values are kept through restarts and firmware updates.

| Setting (USB name) | Range | Notes |
| --- | --- | --- |
| Noise suppression (`noise-suppression`) | On/Off | ESP-SR NSNet2 neural noise suppression. Applies from the next recording |
| Auto gain (`auto-gain`) | On/Off | Evens out quiet and loud voices. Applies from the next recording |
| Auto gain up to (`auto-gain-max`) | 3-30 dB | How much quiet speech may be lifted (default 18). Raise if voices are still quiet; lower if pauses get noisy. Applies from the next recording |
| Skip silence after (`skip-silence`) | 0-60 s | Pauses longer than this aren't saved (0 = save everything). Uses ESP-SR's neural voice detection |
| Speaker volume (`volume`) | 0-100 % | Also the − / + buttons beside **Play last** |
| Speaker boost (`boost`) | 0-12 dB | Extra loudness above 100 %, with peaks rounded off so it doesn't crackle |
| Mic gain (`mic-gain`) | 0-37 dB | Default 37 (the maximum). Applies from the next recording |
| New file every (`file-minutes`) | 1-120 min | Applies from the next file |
| Screen off after (`screen-timeout`) | 0-600 s | 0 = never |

To change them over USB from the Mac (Ctrl+] to quit):

```bash
cd ~/PycharmProjects/asr/legacy/voice-recorder/firmware && source ~/esp/esp-idf/export.sh && idf.py -p /dev/cu.usbmodem1201 monitor
```

Then type, for example, `set file-minutes 20`. `status` also shows the last recording's
mic and speech loudness in dBFS: speech around -20 is ideal. Other commands: `poweroff`, `resend-all`,
`drive-switch`, `drive-switch-resend`.

Keeping files after upload is under **Voice Recorder** in `idf.py menuconfig`; the time zone is a device setting (see Time zone).

## 4. Naming people

Unknown voices are saved as `Speaker-1`, `Speaker-2`, … and keep that name in later
recordings. To give them real names:

```bash
uv run vrec speakers                       # list known voices
uv run vrec speakers rename Speaker-2 Ravi # name a voice (merges if Ravi already exists)
uv run vrec enroll Ravi ravi_alone.wav     # or teach a voice from a clip of only them talking
```

Renaming affects new recordings; clips already saved keep their old names.

If two different people keep getting the same name, raise `match_threshold` in
`config.toml`; if one person keeps getting new names, lower it.

## 5. Download recordings to the Mac every day

`vrec fetch` downloads the recorder's WAVs from Google Drive into
`asr/alpha/recordings/<date>/`, one folder per day in the device's time zone.
It signs in as the same Google app the recorder uses, so it only sees the recorder's files.

```bash
cd ~/PycharmProjects/asr/legacy/voice-recorder/server
uv run vrec fetch --login           # once: approve the code with the account the recorder uploads to
uv run vrec fetch-schedule install  # download, transcribe and translate daily, just after midnight (device time zone)
```

The schedule runs just after midnight in the device's time zone (00:10 when the Mac is in the
same zone). If you change the device's zone, run `vrec fetch-schedule install` again. If the Mac is asleep it runs on wake.
Each run downloads every finished day it hasn't fetched yet, so recordings the board
uploads late, or days the Mac was off, are picked up on the next run. Downloads are checked
against Drive's checksum, and files you delete or move locally aren't downloaded again
(the list is in `recordings/.fetched.json`).

Other options: `vrec fetch --today` (include today's unfinished day),
`vrec fetch --day 2026-11-17`, `vrec fetch-schedule status` (shows the last log lines),
`vrec fetch-schedule remove`. Log: `~/Library/Logs/vrec-fetch.log`.

## 6. Recordings from other devices

Phone or Veena recordings go through the same pipeline:

```bash
uv run vrec process ~/Downloads/meeting.m4a
```

## 7. Transcribe conversations

The daily schedule runs `vrec daily`: download (section 5), then transcribe every finished
day into `asr/alpha/conversations/<date>/<HHMM>_conv-NN/`:

```
audio.wav          the conversation's recordings joined, at a steady level (-20 dBFS)
clips/             one clip per speaker turn
transcript.json    per turn: speaker, start, end, clip, text, language
transcript.md      readable transcript
```

- Recordings that start within 10 minutes of the previous one ending are one conversation
  (`gap_minutes` under `[transcribe]` in `config.toml`).
- Transcription is Whisper large-v3, fully offline. English speech stays English; Kannada is
  in Kannada script with English words left in English where Whisper recognises them.
- Times are minutes into the conversation; pauses the recorder skipped aren't counted.
- Conversations already transcribed are skipped. If a recording arrives late, the
  conversation it belongs to is redone (and translated again).

```bash
uv run vrec transcribe                    # all finished days not yet done
uv run vrec transcribe --day 2026-11-21   # one day (any day, including today)
uv run vrec transcribe --day 2026-11-21 --force   # redo it
```

## 8. English conversations, summaries and amounts

`vrec daily` then translates each conversation into English and summarises it, with a local
model in LM Studio (Gemma 4 26B; nothing leaves the Mac). Three files are added to each
conversation folder:

```
conversation.md    the conversation in English, the original Kannada under each turn
summary.md         summary, key points, amounts and quantities, decisions, to-dos
amounts.csv        one row per amount: value, unit, what it's for, time, the words said
```

`asr/conversations/amounts.csv` combines every conversation's amounts in one table.

**Amounts are checked, not trusted.** The model reads the amounts from the original
Kannada-English transcript, and a script then finds the number in those words itself
(Kannada and English number words, lakh and crore, ranges, and common speech-recognition
misspellings such as ಸಾವರ for ಸಾವಿರ). In `summary.md`:

- ✓ means the number is in what was transcribed.
- ⚠ means it isn't, or the transcript says something else ("⚠ original says 5000, 7000").
  Play the clip at that time before relying on it.

In `conversation.md` a ⚠ after a turn means the translation contains a number the
transcript doesn't. A ✓ only shows the model didn't invent or change the number; if Whisper
misheard the speaker, the number is still wrong, so check anything important against the
recording.

LM Studio needs to be installed, not running: vrec starts its server, loads the model
(about 16 GB of memory) and LM Studio unloads it after 30 idle minutes. If translation
fails, the next daily run catches up.

```bash
uv run vrec translate                          # conversations not yet translated
uv run vrec translate --day 2026-11-21 --force # redo a day, e.g. after correcting a transcript
uv run vrec translate --recheck                # re-check amounts and rewrite summaries (fast, no model)
```

Long conversations (more than about 15 minutes of talk) are summarised in sections of about
120 turns: `summary.md` then has a **Section by section** part with time ranges, and the
overall summary is written from those. An amount shows ⚠ "original says 1.5" when the
speaker said only "1.5" and the "crore" came from context: check those by ear.

To translate today's unfinished day straight away instead of waiting for the night run:

```bash
uv run vrec fetch --today && uv run vrec transcribe --today && uv run vrec translate
```

To try another model, set `model` under `[understand]` in `config.toml` to its LM Studio
name and run with `--force`.

## Troubleshooting

| Screen shows | Fix |
| --- | --- |
| Wi-Fi grey, or "No Wi-Fi saved" | Check the name and password in `secrets.defaults` and send them again with `tools/provision_secrets.py` (`secrets` over USB shows what is set); the board needs 2.4 GHz Wi-Fi. |
| "Google client not set" / "Upload token not set" | Send the device secrets (section 2, **Device secrets**). |
| Drive grey | Waiting for Wi-Fi, the clock, or Google sign-in. If no code appears, check the client ID and secret and send them again. |
| "Google sign-in expired" | Access was removed or the app is still in Testing (step 4 above). Approve the new code. |
| Mac grey (Mac mode) | Is `vrec serve` running? Are the Mac and board on the same network? Try the Mac's IP address instead of `.local` for `CONFIG_VREC_SERVER_HOST`. |
| "Upload token doesn't match the Mac" | Make `token` in `config.toml` and `CONFIG_VREC_UPLOAD_TOKEN` identical, then send the device secrets again. |
| "Mac certificate not set in firmware" | Paste the line `uv run vrec cert` prints into `secrets.defaults`, delete `firmware/sdkconfig`, rebuild and `idf.py encrypted-flash`. |
| Mac grey, `vrec serve` prints "Refused a connection" | The board has a different certificate than this Mac (e.g. `server/tls/` was deleted and remade). Rebuild the firmware with the current `vrec cert` line. |
| No SD card | Reinsert the card; it must be FAT32. |

Failed processing jobs are kept in `server/inbox/failed` with the error printed by
`vrec serve`. Run `uv run vrec process server/inbox/failed/<file>` to retry.
