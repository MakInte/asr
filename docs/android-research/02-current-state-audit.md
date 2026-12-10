# 02 — Current-state audit: what exists, what runs, what to keep

Date: 2026-12-09. Branch `android-app`, commit `d0d43aa`. Author: research agent (local run + code read).

**Summary in one paragraph.** There is no Android app and no deployable "server" in the web-service
sense. What exists is two near-identical copies of a Mac-only Python CLI package (`vrec`) plus two
ESP32-S3 firmwares. Locally, the `vrec` package installs and its offline parts work: the HTTP
upload receiver, VAD + diarization + cross-recording speaker naming (sherpa-onnx), GPS log → KML/GPX/
GeoJSON/Leaflet map, the Kannada/English number checker, and the summary/amount writer. Transcription
works only with the Whisper model swapped: the hard-coded `whisper-large-v3-mlx` is not cached on this
Mac, and only `whisper-large-v3-turbo` is. The LM Studio translation step was not run against a real
model, because the configured model `google/gemma-4-26b-a4b-qat` is not installed and running it would
change LM Studio state. It was run end to end with a stub LLM instead. The useful core to carry into the
Android+server architecture is small and good: the upload receiver's semantics, the speaker registry, the
segmentation code, `numbers.py`, the amount-verification idea, and the map writers. The rest is tied to
the device or the Mac (Drive polling, launchd, `lms`, `fcntl`, file-name time zones, IST), has no tests,
and is copied twice.

---

## 1. What was run (exact commands and results)

All temporary files went to the scratchpad
`/private/tmp/claude-501/-Users-ovation-Projects-asr/d47482fd-5101-4c07-8e49-219719fbee3b/scratchpad`
(called `$S` below). No tracked file was modified. The only repo-side artefacts were the
`vrec/__pycache__/` folders, which are gitignored and were deleted afterwards. `git status` shows only
`?? docs/`.

### 1.1 Environment facts found

| Check | Result |
|---|---|
| `uv --version` | `uv 0.12.16 (Homebrew 2026-09-17 aarch64-apple-darwin)` |
| `which ffmpeg rclone idf.py` | ffmpeg `/opt/homebrew/bin/ffmpeg`. **rclone not found, idf.py not found** (firmware cannot be built or flashed) |
| `ls */server/config.toml`, `*/firmware/secrets.defaults` | **None present**: fresh checkout, so no Drive client ID, no tokens, no upload token |
| `ls ~/.cache/huggingface/hub` | `models--mlx-community--whisper-large-v3-turbo` (1.54 GB weights) **is cached**. `mlx-community/whisper-large-v3-mlx` (the model `asr.py` hard-codes) **is NOT cached**. It was not downloaded (multi-GB) |
| `lsof -iTCP:8765 -sTCP:LISTEN` | **Port 8765 (vrec's default) is already taken** by another app (`Narrate`). `vrec serve` with the example config would fail to bind on this Mac |
| `curl -s localhost:1234/v1/models` (LM Studio, local, read-only) | LM Studio is running. Models offered: `qwen/qwen3.8-27b`, `mistralai/mistral-nemo-instruct-2407`, `qwen/qwen2.5-coder-14b`, `qwen2.5-coder-7b-instruct-mlx`, `google/gemma-4-12b-qat`, `text-embedding-nomic-embed-text-v1.5`. **The configured `google/gemma-4-26b-a4b-qat` is not among them** |

### 1.2 Install / sync

The venvs went to the scratchpad so the repo is untouched. `--locked` makes sure no lockfile was rewritten.

```bash
# root uv workspace (members: voice-recorder/server only)
UV_PROJECT_ENVIRONMENT=$S/venv-vr uv sync --locked --package voice-recorder     # OK
# project-alpha/server is NOT a workspace member; it has its own uv.lock
cd project-alpha/server && UV_PROJECT_ENVIRONMENT=$S/venv-pa uv sync --locked   # OK
```

Result: both synced on Python 3.12.13, **~1.1–1.2 GB each**. `mlx-whisper` pulls in `torch`, `scipy`,
`tiktoken` and other packages. The two lockfiles have already drifted: `sherpa-onnx` 2.0.1 (root lock) vs
2.0.3 (project-alpha lock), `regex` 2026.9.29 vs 2026.12.2, `pyyaml` 6.0.3 vs 6.0.4. The root
`pyproject.toml` (`name="asr"`, `requires-python>=3.9`, depends on `mlx-whisper`) is a stub that exists
only to host the workspace.

### 1.3 CLI surface

```bash
$S/venv-pa/bin/vrec --help        # and `vrec <sub> --help` for every subcommand
$S/venv-vr/bin/vrec --help
```

All worked. Subcommands (project-alpha): `setup, serve, process, enroll, speakers, fetch, transcribe,
gps-map, translate, daily, fetch-schedule`. voice-recorder has the same set minus `gps-map`, and its
help text still says "IST day".

To keep the repo clean, every run below used a 10-line wrapper (`$S/tools/vrec_scratch.py`). It calls
`vrec.cli.main()` with `models_dir` and `speakers_file` redirected to `$S`, because neither can be set
from `config.toml`: both are hard-wired to the package root. It can also override `asr.MODEL` from
`VREC_WHISPER_MODEL`. The config (`$S/run/config.toml`) sets host `127.0.0.1`, a free port (54128),
token `scratch-test-token`, scratch paths, and `timezone="America/Denver"`.

### 1.4 Test fixtures (synthetic, no personal data)

- `say -v Samantha` and `say -v Daniel` (macOS TTS) produced three English utterances with two voices:
  the brief's "transformer broke down about five miles behind me", "tree fell on some wires about ten
  feet from me, near the lake", 1,250 bags of cement, and "two and a half lakh rupees". `ffmpeg`
  concatenated them with 1.2 s pauses into `$S/fx/conv.wav` (16 kHz mono, 24.5 s).
- `$S/tools/tag_wav.py` appends a `LIST/INFO` chunk with `ICRD`, `ISFT`, `ICMT="GPS 39.7393000,-104.9848000 hdop 0.7 age 1s"`
  byte-for-byte as `project-alpha/firmware/main/recorder.c:write_info_tag()` does. The output was saved as
  `alpha1_REC-20261206-160512-MST.wav`. `ffprobe` reads the tags back as `date`, `encoder`, `comment`.
- A second copy without the tag, `alpha1_REC-20261206-161500-MST.wav`.
- A 30-row `alpha1_GPS-20261206-MST.csv` in the firmware's exact 13-column format, with one `fix=0` row.

### 1.5 Results per subcommand

| Command | Result |
|---|---|
| `vrec gps-map` | **Works.** `2026-12-06: 29 points, 16:00:00 MST to 16:29:00 MST, 2 recordings`. Wrote `track.kml`, `track.gpx`, `track.geojson`, `map.html`. The tagged WAV was pinned "stored in recording (HDOP 0.7)" and the untagged one "nearest log point, 0 s away". The `fix=0` row was dropped as designed |
| `vrec speakers list` | Works (empty registry) |
| `vrec fetch-schedule status` | Works: `not installed` (read-only `launchctl print`) |
| `vrec fetch </dev/null` | Exits 1 as expected: `No Google client ID/secret: set them in …/project-alpha/firmware/secrets.defaults or [drive] in config.toml`. No network call was made. No Drive credentials were touched |
| `vrec translate --recheck` (before any conversations existed) | **Crash (bug):** `FileNotFoundError … conversations/amounts.csv`. `_combined_amounts()` writes into a directory that doesn't exist. `understand()` guards against this; the `--recheck` path in `cli.py:89-93` does not |
| `vrec setup` | Works. It downloaded the sherpa-onnx models from GitHub releases (silero_vad 632 KB, pyannote-segmentation-3.0 7.2 MB, wespeaker resnet34 25 MB) into `$S/models` |
| `vrec process $S/fx/conv.wav` | **Works, about 2 s.** `3 clips, 25s, speakers {'Speaker-1': 14.7, 'Speaker-2': 7.5}`. Diarization was correct (A, B, A). Wrote `clips/0001_Speaker-1_00m00s.wav …`, `manifest.json` and `manifest.csv`. With no `recorded_at`, the day folder fell back to the file's mtime in the **Mac's** zone (`2026-12-09`) |
| `vrec enroll Alice a1.wav`; `vrec speakers rename Speaker-2 Bob` | Works: "Speaker-1 sounds like Alice, so it was renamed". The registry now holds Alice (enrolled) and Bob |
| `vrec serve` (background, 127.0.0.1:54128), then curl | **Works.** `GET /status` without token → 401. With token → `{"ok":true,"queued":0}`. `GET /nope` → 404. `PUT /upload?name=../evil.sh` → 400 "bad file name". Wrong token → 401. `PUT /upload?name=REC-20261206-160512-MST.wav` with `X-Device: alpha1` and `X-Recorded-At` → `200 {"ok":true,"bytes":784842}`. The background worker then produced `output/2026-12-06/alpha1_REC-…/` with speakers **Alice/Bob**, so identity carries across recordings. The files moved to `inbox/done/` with a sidecar `.wav.json`. The server was stopped with SIGTERM and the port confirmed free |
| `HF_HUB_OFFLINE=1 vrec transcribe --day 2026-12-06` (stock model) | **Fails**: `huggingface_hub.errors.LocalEntryNotFoundError` for `mlx-community/whisper-large-v3-mlx`. It also **leaves a half-built conversation folder** (audio.wav, clips, manifest, no transcript.json) because splitting happens before ASR and nothing cleans up |
| `VREC_WHISPER_MODEL=mlx-community/whisper-large-v3-turbo vrec transcribe --day 2026-12-06` (**substituted model**) | **Works**. The two WAVs (16:05:12 and 16:15:00) were joined into one conversation `1605_conv-01` because the gap was under `gap_minutes=10`. Result: 6 clips with correct speakers and accurate English text ("…about 5 miles behind me. We need 1,250 bags of cement by Friday."). Wrote `transcript.json` and `transcript.md`. Kannada quality was **not** evaluated: no real data, and turbo is not the tuned model |
| `stub_understand.py` (runs `understand.understand_conversation` with a stub LLM; no LM Studio calls) | **Works.** Wrote `conversation.{json,md}`, `summary.{json,md}`, `amounts.csv` and the combined `conversations/amounts.csv`. The checker caught the deliberately wrong "3 workers" (`original says 10, 2`). It **also wrongly rejected "2.5 lakh"**, see the next row |
| `numbers()` spot checks | Kannada is correct: `ಹನ್ನೆರಡು ನೂರ ಐವತ್ತು`→1250 and `ಎರಡೂವರೆ ಲಕ್ಷ`→250000. **Bug:** English `"two and a half lakh"` → `[2, 50000]`, not 250000, because "and" flushes the number. So a correct English amount gets a ⚠ |
| `vrec translate --recheck` (after conversations existed) | Works: `rechecked` |
| `vrec translate` / `vrec daily` with real LM Studio | **Not run.** `LLM.ready()` shells out to `~/.lmstudio/bin/lms` to start the server, **unload** and load models (`-c 32768 --ttl 1800`), which would disturb the user's running LM Studio. The configured model is also not installed (see 1.1) |
| Firmware | **Not built** (no `idf.py`, no device). Read only |

---

## 2. Module map (`project-alpha/server/vrec`, the superset)

LOC is for project-alpha. The verdicts on reuse are for the Android-phone + server target.

| Module | LOC | What it does | Inputs → outputs | Reusable? |
|---|---|---|---|---|
| `config.py` | 78 | Merges `config.example.toml` and `config.toml` into a flat `Config` dataclass. Relative paths resolve against the package dir | TOML → `Config` | **Rewrite** (pydantic-settings/env vars; one flat dataclass mixes six concerns). `models_dir` and `speakers_file` cannot be configured |
| `audio.py` | 30 | `load()`: any format → 16 kHz mono float32 via an `ffmpeg` subprocess. `save_wav()` writes 16-bit PCM | path → `np.ndarray`; array → WAV | **Keep** (server side). Needs `ffmpeg` on PATH |
| `models.py` | 38 | Downloads sherpa-onnx VAD, pyannote-seg-3.0 and wespeaker models from GitHub releases on first use | → `{name: Path}` | **Keep**, but pin checksums. Today it downloads on the first request in production |
| `pipeline.py` | 235 | `Pipeline.process()`: decode → diarize (pyannote+wespeaker, FastClustering) → silero VAD regions → cut at speaker changes and `max_clip_seconds` → name voices against the registry → write `clips/*.wav`, `manifest.json`, `manifest.csv`, optionally `rclone copy` | audio file (+`recorded_at`, `device`) → folder `<output>/<YYYY-MM-DD>/<stem>/` | **Keep the algorithm, extract it.** `_cut()` and the VAD/diarization glue are pure and testable. The output is file-system-shaped (day folders, `shutil.rmtree` of an existing folder) and one global lock serialises all work |
| `speakers.py` | 121 | `SpeakerRegistry`: a JSON file of name → unit embedding (running average, capped weight 20). Supports identify, enroll (merges an auto `Speaker-N`), rename/merge and remove | embeddings ↔ `speakers.json` | **Keep logic, replace storage** (per-tenant DB table + pgvector or similar). It has no notion of user/org today. For the earbud product, "who is the wearer" becomes the main question, which makes enrolling the wearer the main use |
| `asr.py` | 81 | Whisper large-v3 **via `mlx_whisper` (Apple silicon only)**. Normalises the level to −20 dBFS with a soft knee. A mixed Kannada-English `initial_prompt` keeps English words in Latin script. "Mostly English" goes to `en`, otherwise `kn` is forced. Loop, prompt-copy and stock-phrase detectors trigger retries over temperatures | 16 kHz float32 clip → `(text, lang)` | **Keep the heuristics, swap the engine.** Put an `ASREngine` interface in front: mlx (Mac dev), faster-whisper/CTranslate2 or whisper.cpp (Linux GPU/CPU server). `louder()`, `looping()`, `copies_prompt()` and `stock_phrase()` are pure and portable. Hard-coded `HF_HUB_OFFLINE=1` and the model name |
| `transcribe.py` | 148 | Batch job: groups a day's WAVs into "conversations" (start within `gap_minutes` of the previous end), concatenates them with 1 s silences, runs `Pipeline`, ASRs each clip, writes `transcript.json` and `transcript.md` | `recordings/<day>/*.wav` → `conversations/<day>/<HHMM>_conv-NN/` | **Rewrite.** The grouping exists only because the ESP32 cuts files every N minutes. Joining collapses real gaps to 1 s, so **clip offsets are no longer wall-clock time** (see §3.3). Uses an `fcntl` lock |
| `understand.py` | 449 | LM Studio client (starts/loads models with the `lms` CLI, OpenAI-compatible `/chat/completions` with `response_format=json_schema`). Batch translation with context and halving on bad JSON. Section-wise summary for long conversations. Amount extraction with `quote`. **Verifies every amount against the original text with `numbers.py`**. Writes `conversation.*`, `summary.*`, `amounts.csv` | `transcript.json` → summary artefacts | **Keep the patterns, rewrite the plumbing.** Prompts and schemas are Kannada/money-specific. The verify-against-transcript idea is the most valuable piece for the "resolve to a map pin" step (cite the span, check it). Replace `lms` subprocess control with a plain OpenAI-compatible client (works with LM Studio, vLLM, llama.cpp server, Ollama) |
| `numbers.py` | 128 | Parses numbers from Kannada, English or mixed text (stems, tens + endings, hundreds, ಸಾವಿರ/ಲಕ್ಷ/ಕೋಟಿ, thousand/lakh/crore/million, halves, Kannada digits) | text → `[float]` | **Keep, as is, with tests.** It is the seed of a "quantity/measure extractor" needed for "5 miles", "10 feet". Known bug: "two and a half lakh" → [2, 50000]. It has no unit awareness (miles/feet/metres) |
| `receiver.py` | 140 | stdlib `ThreadingHTTPServer`. `PUT /upload?name=` with `X-Token`, `X-Device`, `X-Recorded-At`. Streams to `.part`, fsyncs, renames, replies 200 **only when the file is durable**, writes a sidecar `.json`, queues to one worker thread → `Pipeline.process` → `inbox/done` or `inbox/failed`. `GET /status`. On restart it re-queues files left in the inbox | HTTP → inbox files → pipeline | **Keep the semantics** (durable-ack, idempotent filename, resume-after-crash, constant-time token compare). **Rewrite the transport** (FastAPI/Starlette). It lacks per-user auth, TLS, resumable/chunked upload, upload IDs, a result API (no way to GET a transcript back, which pipeline step 4 needs), job status per upload, and size/rate limits. `serve` does **not** transcribe; only the Drive `daily` path does |
| `drive.py` | 312 | Google OAuth device flow with scope `drive.file`. Lists the device's folder, downloads with MD5 verify, keeps a ledger `.fetched.json`, files by local day, records the device time zone from Drive descriptions. Installs a **launchd** job (`~/Library/LaunchAgents`, `/opt/homebrew/bin/uv`) | Drive → `recordings/<day>/` | **Drop for the Android path.** The phone can upload directly. Keep only if Drive remains an optional archive sink |
| `gpsmap.py` | 195 | Reads firmware GPS CSVs (fix rows only, dedup by `time_utc`, filter by local day). Reads WAV `ICMT` positions with a regex. Pins each recording (from ICMT, else the nearest track point). Writes KML (with `gx:Track`), GPX 1.1, GeoJSON and a Leaflet `map.html` (unpkg Leaflet 1.9.4 + OSM tiles) | CSV + WAV → `maps/<day>/*` | **Keep the writers** (`write_kml/gpx/geojson/html` are almost pure: point/mark dicts → file). **Rewrite the inputs**: the phone will send a typed location stream, not CSV + RIFF comments |
| `localtime.py` | 132 | The "device zone" as global mutable state (`LOCAL`). Parses `REC-YYYYMMDD-HHMMSS-ZONE` and `GPS-YYYYMMDD-ZONE` names with a fixed table of abbreviation offsets. Learns the zone from Drive descriptions | names → aware datetimes | **Drop.** Android gives UTC epoch millis plus an IANA zone. Abbreviations are ambiguous (`CST`, `IST`) and the table has to be hand-maintained. Global state makes it untestable |
| `cli.py` | 142 | argparse dispatch | — | Rewrite as a thin layer over the library (Typer/argparse fine) |

### 2.1 Data formats in use (de facto contracts)

| Artefact | Format | Produced by | Notes |
|---|---|---|---|
| Recording | RIFF WAV, PCM16, mono, 16 kHz, 44-byte header, then a **trailing `LIST/INFO` chunk** with `ICRD` (ISO-8601 local start incl. offset), `ISFT` ("Project Alpha"), `ICMT` (`GPS <lat>,<lon> hdop <h> age <s>s` or `GPS: no position`) | `recorder.c:write_info_tag` | The ICMT position is captured **when the file is finished, not when it starts**. `gpsmap.py`'s docstring says "pinned where it started", which is wrong for walking users. Audio is after ESP-SR NSNet2 noise suppression and WebRTC AGC. **Silence longer than `skip-silence` (default 5 s) is dropped from the file**, so sample offset ≠ elapsed time |
| File names | `<device>_REC-YYYYMMDD-HHMMSS-<ZONEABBR>.wav`, or `REC-B<boot>-<seq>` when the clock is unset. The receiver prefixes `<device>_` | firmware + receiver | Time zone and device identity live in the file name |
| GPS log | CSV, one per local day `GPS-YYYYMMDD-<ZONE>.csv`, 13 columns: `time_local,time_utc,fix,latitude,longitude,altitude_m,accuracy_hdop,sats_used,sats_in_view,best_signal_db,speed_kmh,fix_age_s,recording`. `fix=0` rows repeat the last position with an age, or leave it empty | `gps.c` | One row every 60 s by default. Uploaded once the day is over |
| Live position | `POST /v1/position` JSON `{"t","fix","lat","lon","alt","hdop","sats","view","speed","battery","charging","recording"}` with `Authorization: Bearer` | `tracker.c` | The receiving "device tracker" (`~/dockerapps/device-tracker`, port 8010/8009) is **not in this repo**. Its contract is visible only from the firmware |
| Upload | `PUT /upload?name=…` + `X-Token`, `X-Device`, `X-Recorded-At`, body = file. 200 = durable | `uploader.c` ↔ `receiver.py` | Also Drive resumable upload (`drive.c`) with the description `Recorded … ; device time zone <IANA>` |
| Split manifest | `manifest.json` `{source, device, recorded_at, duration_seconds, speakers[], clips[{file, speaker, start, end, duration}]}` + the same as CSV | `pipeline.py` | Times are seconds into the (possibly joined/compacted) audio |
| Transcript | `transcript.json` `{day, start, sources[], model, speakers[], turns[{speaker,start,end,clip,text,language}]}` | `transcribe.py` | The closest thing to a session model today |
| Understanding | `conversation.json` `{turns[{n,speaker,start,end,clip,original,english,warning}]}`. `summary.json` `{title,key_points,decisions,action_items[{who,what,when}],unclear,summary,amounts[{turn,value,unit,what,quote,check}],sections,dates,other_numbers,key,…}`. `amounts.csv` | `understand.py` | Has a content-hash `key` for idempotency, which is good |
| Speaker registry | `speakers.json` `{name: {embedding: [256 floats], count, enrolled}}` | `speakers.py` | Global, single-user |
| Maps | KML 2.2 (+gx:Track), GPX 1.1, GeoJSON FeatureCollection (LineString + Points), Leaflet HTML | `gpsmap.py` | |

### 2.2 Firmware (read only): what matters for Android

- `recorder.c`: ESP-SR AFE (`AFE_TYPE_VC`, NSNet2 noise suppression, VADNet, WebRTC AGC), silence
  skipping, file rotation every N minutes, crash-safe `.wav.tmp` with header checkpoints every 5 s. On
  Android these map to `AudioRecord` + `VOICE_COMMUNICATION`/`NoiseSuppressor`/`AutomaticGainControl`
  or a model, a VAD, and an append-only file. **Recommendation: don't drop silence on the phone, or
  record the dropped spans.** Otherwise the time alignment the brief requires is lost.
- `gps.c`: LC76G over I2C and an NMEA parser. Hardware-specific, nothing to reuse. The CSV schema is a
  useful field list for the phone's location samples (add `accuracy_m`, `bearing`, `provider`).
- `uploader.c`/`drive.c`: queue, retry and delete-after-ack logic, and the Drive device flow. Reuse the
  *behaviour* (durable ack before delete, retry with backoff, mDNS discovery) in Android WorkManager.
- `tracker.c`: periodic heartbeat with position, battery and recording state. Same concept on the phone.
- `ui.c`, `player.c`, `power.c`, `settings.c`, `logo.c` (10k lines of bitmap): device-only.

---

## 3. Duplication, tech debt, hard-coded assumptions, missing tests

### 3.1 Duplication between `voice-recorder/` and `project-alpha/`

`diff` of each server module:

| Identical | Differ |
|---|---|
| `asr.py`, `audio.py`, `models.py`, `numbers.py`, `pipeline.py`, `receiver.py`, `speakers.py`, `__init__.py` | `cli.py` (25 lines: gps-map, localtime), `config.py` (2: timezone), `drive.py` (49: IST vs device zone, CSV listing), `transcribe.py` (16), `understand.py` (7). project-alpha only: `gpsmap.py`, `localtime.py` |

Firmware: `audio.c`, `power.c`, `player.c` and `logo.c` are identical. `main.c` (57 diff lines),
`uploader.c` (85), `settings.c` (69), `ui.c` (33), `recorder.c` (15), `drive.c` (18) and `Kconfig` (35)
differ. project-alpha adds `gps.c` and `tracker.c`.

So **project-alpha's server is a strict superset of voice-recorder's**: its time zone logic generalises
voice-recorder's IST constant. voice-recorder's server can be retired by giving project-alpha's code
`timezone="Asia/Kolkata"`. The two packages share the distribution name `vrec` and the import package
`vrec`, so they cannot be installed in one environment. One is a workspace member and the other is not,
and they have separate lockfiles that already disagree.

### 3.2 Hard-coded paths and platform assumptions

- **Apple silicon only:** `mlx_whisper` in `asr.py` and in `testset/tools/drafts_v2.py` (a third copy of
  the ASR heuristics). The root `pyproject.toml` also depends on `mlx-whisper`. Nothing here runs on a
  Linux GPU server or in Docker.
- **LM Studio-specific:** `~/.lmstudio/bin/lms` subprocess control (`server start`, `ps --json`,
  `unload`, `load -c 32768 --ttl 1800`) and the non-standard `reasoning_effort: "none"` body field.
  The configured model `google/gemma-4-26b-a4b-qat` is not installed on this Mac.
- **macOS-only ops:** launchd plists in `~/Library/LaunchAgents`, `/opt/homebrew/bin/uv`,
  `~/Library/Logs/*.log`, and `fcntl` locks (POSIX, single-host).
- **Paths:** `config.ROOT` = package dir. `models/`, `speakers.json` and `drive_token.json` live inside
  the source tree. `drive.SECRETS_FILE = ROOT.parent/"firmware"/"secrets.defaults"` couples the server
  to the firmware checkout. The READMEs say `cd ~/PycharmProjects/asr/...`, but the repo is now at
  `~/Projects/asr`. The default fetch and transcribe destinations are `../../recordings` and
  `../../conversations` relative to the package.
- **Config drift:** `project-alpha/server/config.example.toml` is byte-identical to voice-recorder's. It
  says `drive_folder="Voice Recorder"`, `dest="../../recordings"` and "IST day", while the README says
  Project Alpha uses the "Project Alpha" folder and `asr/alpha/recordings/`. Without a private
  `config.toml`, project-alpha would mix its files into voice-recorder's folders.
- **Domain assumptions:** Kannada-English prompts, money/lakh-centric amount schema, Indian number
  units, a fixed list of zone abbreviations, and `Speaker-N` naming.
- **Network:** the default `host="0.0.0.0"`, a shared static token, plain HTTP, and port 8765 (already
  taken on this Mac). `map.html` loads Leaflet from unpkg and tiles from tile.openstreetmap.org (the OSM
  tile usage policy applies to any production use).
- **Time:** `pipeline._process` falls back to `datetime.fromtimestamp(mtime)`, which is naive and in the
  Mac's zone. The receiver's `received_at` is naive local time. Clip times are relative to
  joined/compacted audio.

### 3.3 Design debt that matters for the Android target

1. **No session/event model.** The system's "truth" is a folder tree keyed by local day and file
   names. Nothing ties audio samples to absolute time, locations or other context. The firmware drops
   silences, `transcribe.py` joins files with fixed 1 s gaps, and the ICMT position is taken at file end.
   As a result, "where was the speaker when they said X" cannot be answered today, and that is exactly
   what the brief's step 5 needs ("5 miles **behind me**" requires position *and heading* at the moment
   of the utterance).
2. **Two pipelines that don't meet.** `serve` (push) only splits and labels. Transcription and
   understanding run only from the Drive `daily` batch (pull), once per day after midnight. Nothing is
   near-real-time, and no API returns a transcript for the user to confirm (step 4).
3. **Batch-by-day everywhere:** "today isn't finished yet" logic, global locks, `--day` flags.
4. **No job/state tracking:** failures leave half-written folders (seen in the `transcribe` failure).
   Retry is "run again tomorrow".
5. **Global mutable state:** `localtime.LOCAL`, the `asr.MODEL` constant, and env set at import
   (`HF_HUB_OFFLINE`).
6. **Single tenant:** one token, one speaker registry, no users/orgs/RBAC (matches the Copilot audit gap).
7. **Bugs found while running:** (a) `translate --recheck` crashes when the conversations dir is
   missing. (b) `numbers("two and a half lakh")` → `[2, 50000]`, so correct English amounts are flagged
   ⚠. (c) `gpsmap` describes ICMT as the start position, but the firmware writes the end position.
   (d) A failed ASR leaves an orphan conversation folder. (e) Two concurrent uploads with the same name
   and device write the same `.part` file.

### 3.4 Missing tests

There are **zero tests** in the repo: no `tests/`, no `test_*.py`, no pytest in any `pyproject.toml`, no
CI. The `testset/` folder is an ASR *evaluation* set and its tooling (20 personal clips, gitignored, not
present), not a test suite. The easiest to cover first, since they are pure functions: `numbers.numbers`
(docstring examples + the lakh bug), `asr.looping/copies_prompt/stock_phrase/louder`,
`pipeline._cut`, `SpeakerRegistry` (with tmp files), `gpsmap.wav_info/read_points` and the writers
(golden files), `understand.check_amount/write_summary` (the stub-LLM harness used above), and receiver
HTTP behaviour (the curl matrix above as pytest + httpx).

---

## 4. Recommendations: keep, extract, rewrite

### 4.1 Decisions

| Item | Decision | Why |
|---|---|---|
| voice-recorder `server/` | **Retire.** Freeze it as is and stop maintaining it | A strict subset of project-alpha |
| Firmware (both) | **Archive** as the prototype (keep in the repo under `legacy/` or a tag). Don't port | Android replaces the hardware. Keep it for reference on AFE settings and upload semantics |
| `numbers.py` | **Keep verbatim → `core/quantities`**, add unit parsing (miles, km, feet, metres, yards, "a block") and fix the "and a half" bug | Needed for spatial phrases and amounts |
| Amount verification (`check_amount`, quote spans) | **Extract → `core/grounding`**: "every LLM-produced value must cite a transcript span and pass a deterministic check" | Directly reusable for the transcript→map-pin step and for reports |
| `asr.py` heuristics | **Extract → `asr/postprocess`** behind an `ASREngine` protocol with `mlx` and `faster-whisper` backends. Make the model name config, not a constant | Linux server + Mac dev. Turbo vs large-v3 becomes a config choice, evaluated with `testset/` |
| `pipeline.py` (VAD, diarize, `_cut`) + `speakers.py` | **Extract → `audio/segment`, `audio/speakers`**, with storage behind an interface (JSON for dev, Postgres+pgvector for prod) and scoped per org/user | Proven to work (tested above). Earbuds mostly mean one wearer, so wearer enrolment matters most and diarization is secondary |
| `audio.py`, `models.py` | Keep, add model checksums, and make `models_dir` configurable | |
| `receiver.py` | **Rewrite** as a FastAPI service keeping its guarantees: durable-ack, client-generated idempotency key (`session_id` + `chunk_seq`), resumable chunks, per-device tokens, plus `GET /sessions/{id}`, `GET /sessions/{id}/transcript`, `POST /sessions/{id}/confirm`, and job state | The current one cannot return results or confirm |
| `transcribe.py` (day grouping/joining) | **Drop.** Sessions come explicitly from wake word/end word on the phone | Joining destroys time alignment |
| `understand.py` | **Rewrite** as `llm/` with a provider-agnostic OpenAI-compatible client (no `lms` subprocess), task modules (`translate`, `summarise`, `extract_amounts`, later `resolve_location`, `answer_question`/RAG), JSON-schema outputs, and grounding checks. Keep the prompts as data files | |
| `gpsmap.py` | **Keep the writers → `geo/export`** (KML/GPX/GeoJSON/HTML from a typed track + pins + uncertainty polygons). Drop CSV/ICMT readers except in a `legacy/import` adapter | |
| `localtime.py`, `drive.py`, launchd scheduling | **Drop** (keep a `legacy/` importer only if old Drive recordings need ingesting) | Android sends UTC + IANA zone and uploads directly |
| `config.py`, `cli.py` | Rewrite (settings from env/TOML, explicit paths). The CLI becomes a thin wrapper over the library | |

### 4.2 Proposed core data model (the "library")

Use one time base (**UTC epoch ms, monotonic-corrected on the phone**) and make everything a time-stamped
event on a session. Audio is just one stream:

```text
Session        id (ULID, phone-generated), user_id, org_id, device_id, started_at, ended_at,
               tz (IANA), trigger {wake_word|manual|...}, status {recording|uploaded|transcribed|
               confirmed|processed|failed}, app_version
AudioChunk     session_id, seq, t_start, t_end, sample_rate, codec, sha256, uri,
               gaps[] (explicit dropped spans, if any)            -- sample offset -> wall time
ContextSample  session_id, t, kind {location|heading|motion|battery|network|bt_headset|...},
               payload (typed per kind: location = lat, lon, accuracy_m, alt, bearing, speed, provider)
Utterance      session_id, t_start, t_end, speaker_id?, text, lang, asr_model, confidence,
               words[] {t_start, t_end, text}                     -- word timestamps for alignment
Confirmation   session_id, utterance_ids[], edited_text, confirmed_by, confirmed_at
Extraction     session_id, utterance_id, kind {amount|spatial_ref|hazard|question|...},
               value (JSON, schema per kind), evidence_span {utterance_id, char_from, char_to},
               check {ok|mismatch|unverifiable}, model, prompt_version
Resolution     extraction_id, geometry (Point | Polygon "uncertainty cloud"), method, confidence,
               inputs (anchor ContextSample ids)
```

The `transcript.json` turn, the `manifest.json` clip, the GPS CSV row, the ICMT tag and the `amounts.csv`
row all map one-to-one onto `Utterance`, `AudioChunk`, `ContextSample(location)` and `Extraction`. A
`legacy/` importer can therefore bring old data in.

"Conditionals" (new spatial/relative reference types, new report types) become plug-ins registered
against `Extraction.kind`. Each plug-in supplies a JSON schema, a prompt, a deterministic checker (as
`check_amount` does) and an optional resolver (`spatial_ref` → `Resolution` using the `ContextSample`
location and heading at the utterance's `t_start`).

### 4.3 Proposed package layout

```text
asr/                                   (repo root; uv workspace)
├── pyproject.toml                     workspace: packages/*, services/*
├── packages/
│   ├── fieldvoice-core/               pure Python, no heavy deps
│   │   └── fieldvoice_core/
│   │       ├── model.py               Session, AudioChunk, ContextSample, Utterance, Extraction, Resolution (pydantic)
│   │       ├── timeline.py            sample-offset <-> UTC mapping, gap handling, "context at time t"
│   │       ├── quantities.py          from vrec/numbers.py (+ distance units, bug fix)
│   │       ├── grounding.py           from understand.check_amount: evidence spans + checks
│   │       └── plugins.py             Extraction-kind registry (schema + prompt + checker + resolver)
│   ├── fieldvoice-audio/              numpy, sherpa-onnx, ffmpeg
│   │   └── fieldvoice_audio/  io.py (audio.py) · models.py · segment.py (VAD + _cut) ·
│   │                          diarize.py · speakers.py (registry, storage interface)
│   ├── fieldvoice-asr/                engines as optional extras: [mlx], [faster-whisper]
│   │   └── fieldvoice_asr/    engine.py (protocol) · mlx.py · ctranslate2.py · postprocess.py (louder/looping/...)
│   ├── fieldvoice-llm/                OpenAI-compatible client; tasks; prompts/*.md; schemas/*.json
│   └── fieldvoice-geo/                export.py (KML/GPX/GeoJSON/HTML from gpsmap.py) · resolve.py (bearing/distance -> point/cloud)
├── services/
│   └── api/                           FastAPI: upload (resumable, idempotent), sessions, transcript,
│                                      confirm, jobs; worker (arq/RQ/Celery) runs audio -> asr -> llm -> geo
├── apps/android/                      (new) Kotlin app
├── evals/                             from testset/ (ASR WER/CER, number-accuracy, extraction evals)
├── legacy/
│   ├── firmware-voice-recorder/       (moved, frozen)
│   ├── firmware-project-alpha/        (moved, frozen)
│   └── vrec/                          project-alpha server, frozen + importer to the new model
└── tests/                             per package; start with the pure functions listed in §3.4
```

### 4.4 First concrete steps (in order)

1. Add pytest and characterisation tests for `numbers`, `asr` post-processing, `pipeline._cut`,
   `SpeakerRegistry`, `gpsmap` writers, `check_amount`/`write_summary` (stub LLM), and the receiver HTTP
   matrix. The harnesses in `$S/tools/` are a starting point.
2. Fix the bugs found in §3.3 item 7 (each is a few lines).
3. Make `voice-recorder/server` read-only and point the root workspace at `project-alpha/server`, so
   there is one lockfile.
4. Write `fieldvoice-core/model.py` + `timeline.py` first. This is the contract the Android app and the
   API share (also publish it as JSON Schema/OpenAPI for Kotlin codegen).
5. Put `ASREngine` in front of mlx and add a faster-whisper backend. Run `testset/` against large-v3,
   large-v3-turbo and the Linux backend before choosing the server ASR.
6. Build the FastAPI upload/transcript/confirm endpoints with the receiver's durable-ack semantics.

### Unverified / not done

- Kannada ASR quality of turbo vs large-v3: not measured (no real clips present, and large-v3 not cached).
- LM Studio translation/summary with a real model: not run (the configured model is missing, and the
  run would change LM Studio state). The flow was verified only with a stub LLM.
- The external "device tracker" service (`~/dockerapps/device-tracker`) is referenced by firmware and the
  README but is not in this repo and was not inspected.
- Firmware not compiled.
