# Rscribe implementation plan (M7–M8)

2026-12-22, written against `android-app` at `517e43f`. This plan covers every feature still to build in the phone app and the server:

- The Rscribe spec from 2026-12-22. The gap analysis is in `~/Projects/asr/reports/Rscribe gap and reconciliation.md`, cited below as **GAP §n**.
- Every open item found in docs 13, 14 and 15, the server plans (SP, OP) and `frontend-ui-requirements.md` (FUR).

Work already done is not re-planned; the list is in Appendix A. Nothing here has been built or measured yet.

## 0. Ground rules

- **Numbering.** New tickets are **M7 / T7.n** for the Rscribe spec and **M8 / T8.n** for the rest of pilot readiness. Commit subjects follow `area: text (T7.n)`. Each ticket gets several small logical commits, never squashed. Alembic continues at **0037**, Room at **v12**. OP's own decision ids are written **OP-D1…** to avoid clashing with doc 15's D1–D14.
- **Rules every ticket must keep.**
  - *On-prem only.* An outside service is allowed only if it is free and needs no credentials, and the feature keeps working when that service is down: cache the last copy, and allow a file import. Every new outbound host goes into the `tools/check-egress.py` baseline with a reason.
  - *AI runs on the user's Mac.* The target is an M5 Pro with 48 GB, and the same software runs on Linux with NVIDIA. Weights must be ungated.
  - *Human in the loop.* Recommendations, duplicate suggestions and drafted messages are shown to a dispatcher and never acted on automatically.
- **Every new API router** is added to:
  - test_contract's module list, test_openapi EXPECTED, and test_api's READ_ONLY / READ_BODIES / ADMIN_ONLY / concrete();
  - test_rls's `seeded` fixture, with rows for every new tenant table;
  - the PHONE op set, if the phone calls it.

  Contract text avoids the forbidden words. Query validation errors are 400. Times come from the DB's `now()`.
- **Sizes.** S ≤ 1 day, M 2–4 days, L 1–2 weeks, each for one developer with an agent.

### Decisions this plan assumes (change them and the marked tickets change)

| Id | Assumption used here | Tickets affected |
|---|---|---|
| D1 live positions | Built behind the org setting `live_positions` (default **off**). With it off, scouter "position" means the location of their last report. Turning it on waits for legal review. | T7.11, T7.12, T7.15, T7.19 |
| D2 verify first | Every report waits for the scouter to verify its transcript, **except** urgent/hazard sessions, which extract at once and are verified afterwards. After `verify_timeout_min` (default 60 min), the server extracts from the raw transcript and marks the report `unverified`. | T7.5, T7.6 |
| D3 TTS | On the phone, with an offline voice | T7.9, T7.17 |
| D4 outside data | Decided: free, no credentials, must work when the service is down | T7.31–T7.33 |
| D5 FUR §8 | Reversed for ask-the-worker (now dispatch messages), auto-dedup suggestions, live positions (behind D1), cloud geometry and the timeline | T7.36 |

---

## 1. Critical path and lanes

```
Wave 0  T7.1 rename ─┐  T7.2 extract eval ─► T7.3 llama.cpp ─► T7.4 model bake-off
Wave 1  T7.5 pipeline split ─► T7.6 phone verify ; T7.7 session photos ; T7.8 busy gate ; T7.9 offline TTS
Wave 2  T7.11 scouter state ─► T7.12 phone heartbeat ─► T7.13 roster ; T7.14 live feed ; T7.15 scouter layer
Wave 3  T7.16 messages ─► T7.17 phone inbox ; T7.18 routing ─► T7.19 recommendations
Wave 4  T7.20 dedup bypass fix ─► T7.21 links/groups ─► T7.22 link suggestions ; T7.23 hotspots ; T7.24 timeline
Wave 5  T7.25 embeddings+pgvector ─► T7.26 protocol RAG ; T7.27 wider schema ; T7.28 photo captions ; T7.29 clouds
Wave 6  T7.30 reports layer ; T7.31 imagery ; T7.32 weather pull ; T7.33 public customer data ; T7.34 GPX
Wave 7  T7.35 console enablers (B1–B4) ; T7.36 FUR rewrite   ← start B1–B3 early: the user's frontend waits on them
M8      pilot readiness (§9), in parallel wherever it isn't blocked
```

Server lane: T7.3, T7.5, T7.11, T7.13, T7.14, T7.16, T7.18–T7.35.
Phone lane: T7.1 (strings), T7.6–T7.10, T7.12, T7.17 and the M8 phone tickets.

The two lanes meet only at API contracts. Land the contract commit first in every ticket that has one.

Recommended start: **T7.35 B1–B3** (so the frontend can begin) → **T7.2 → T7.5/T7.6** (the core spec mismatch) → Wave 2.

---

## 2. Wave 0: foundations

### T7.1 Rename to Rscribe (user-visible only), plus the glossary — S
- Phone: app label "Field Crew" becomes "Rscribe" (`app-fieldcrew/src/main/res/values/strings.xml:2`), along with notification channel names, the widget, the tile, the About screen and the "Birdseye" strings in `auth_strings.xml`.
- Server and appliance: product name in OpenAPI `info.title`, email and anchor text, the PDF storm summary header, and Grafana dashboard titles. The `birdseye` CLI keeps its command name and gets an `rscribe` alias that prints "Rscribe".
- **Don't** rename Kotlin packages (`fieldvoice.*`), the Python package, DB schemas, the JWS `typ` values or Keycloak client ids. Renaming them breaks migrations, signatures and enrolled devices.
- `GLOSSARY.md`:
  - add **Scouter**: a `field_worker` whose work function is `patrol`, as opposed to repair crews;
  - add **Verification**: the scouter's check of the transcript before extraction;
  - add **Dispatch message**, **Link** (duplicate | related) and **Group**.
- The wake phrase moves in T7.10, not here.

### T7.2 Extraction eval set and CI gate — M
- New `evals/extract/`:
  - `cases/*.json`: transcript text, the org vocabulary, the expected fields, and expected `protocol_refs` where relevant.
  - 60–100 cases: 20 written from realistic scouter speech (pole numbers, "two spans east of", numbers as words, self-corrections), plus variants with injected STT errors. **Ask the user for real transcripts**; they beat synthetic ones.
  - Duplicate pairs and related pairs for T7.22.
- `tools/extract-gate.py`, mirroring `tools/wer-gate.py`, reports:
  - per-field exact/normalised accuracy;
  - a hard 0-tolerance check that severity is never below the rule floor;
  - JSON validity rate;
  - p50/p95 latency.

  It compares against `evals/extract/baseline.json`.
- It runs against any OpenAI-compatible URL (`FV_LLM_URL`, `FV_LLM_MODEL`), so the same gate scores vLLM, llama.cpp and Ollama.
- Done when: the baseline is recorded for today's Qwen3-8B + rules, and CI runs the rules-only part without a model.

### T7.3 Model runtime: llama.cpp on Mac and Linux — M
- Why: vLLM needs NVIDIA. llama-server supports `response_format: {type: json_schema, json_schema: {schema}}` and enforces it with a GBNF grammar ([llama.cpp grammars README](https://raw.githubusercontent.com/ggml-org/llama.cpp/HEAD/grammars/README.md)).
- **Schema subset.** llama.cpp **silently drops** unsupported schema features. The known gaps:
  - `properties` mixed with `anyOf`/`oneOf`;
  - `prefixItems`;
  - non-integer min/max;
  - nested `$ref`;
  - `format`;
  - `patternProperties`;
  - unanchored patterns;
  - `uniqueItems`, `contains`, `not`, `if/then/else`.

  Work:
  1. Rewrite `extract.py` `fields_schema()` to flat objects, enums, integer bounds and anchored patterns.
  2. Add `tests/test_schema_subset.py`, which walks every schema sent to a model and fails on any of those keywords.
  3. Keep full server-side validation of the model's answer. `verify.py` already checks fields; add a JSON-Schema validation of the whole object first.
- **Linux.** The Compose `ai` profile swaps `vllm/vllm-openai` for the llama.cpp CUDA server image, pinned by digest. It reads GGUF files from `FV_MODELS_DIR`, on the same `internal: true` network. dcgm stays.
- **Mac.** Docker on macOS can't use the GPU, so:
  - `birdseye ai install` writes a launchd plist that runs Homebrew `llama-server` natively;
  - it binds 127.0.0.1 plus the Compose bridge address only, and Caddy does not expose it;
  - `birdseye preflight` checks that it answers and that the model hash matches the manifest.
- Embeddings (T7.25) use a second llama-server with `--embedding`; the vision model (T7.28) uses `--mmproj`.
- `LlmExtractor` (`extract.py:313`) is unchanged apart from the URL and model name.
- Done when:
  - `evals/extract` passes on Qwen3-8B Q4 GGUF via llama.cpp on the Mac at no worse than the vLLM baseline;
  - the egress lab (T8.14) still passes with the new image.

### T7.4 Model bake-off on the Mac — M
- **LLM**, through T7.2 on the Mac, scoring accuracy, latency and memory:
  - Qwen3-8B;
  - Qwen3-30B-A3B (MoE);
  - Qwen3-32B (dense);
  - **Qwen3-VL-30B-A3B-Instruct** (Apache-2.0, ungated, Q4_K_M 18.6 GB + mmproj ~1 GB; [card](https://huggingface.co/Qwen/Qwen3-VL-30B-A3B-Instruct-GGUF)).

  If the VL model's text extraction is as good as the best text-only model, **use one model for both extraction and photo captions** (T7.28). That saves ~18 GB.
- **STT**, through `evals/stt` on synthetic audio plus any real field recordings:
  - the current engine;
  - **Parakeet TDT 0.6B v3** (CC-BY-4.0, ungated, Open ASR average 6.34% WER, 11.66% at 0 dB MUSAN noise; [card](https://huggingface.co/nvidia/parakeet-tdt-0.6b-v3));
  - Whisper large-v3-turbo on whisper.cpp with Metal.

  None of these has been measured on Apple Silicon yet; this ticket produces the first numbers.
- **Memory budget** (48 GB, keeping ~12 GB for Postgres, Keycloak, SeaweedFS and the OS):
  - LLM/VL ≤ 20 GB;
  - embeddings ≤ 2 GB;
  - STT ≤ 2 GB;
  - reranker optional ≤ 2 GB.

  Record measured resident memory, not file size.
- Output: `evals/models/README.md` with the table and the choice. Update `evals/stt/baseline.json`, `evals/extract/baseline.json` and the release bundle's model manifest. Attribution for CC-BY models goes in the licence notice.
- **Done 2026-12-23** (`evals/models/README.md`):
  - **Extraction:** Qwen3-VL-30B-A3B-Instruct Q4_K_M. All fields 41.0% (8B: 29.5%; 32B: 44.9% at 7× the latency), p50 1.2–1.7 s, about 21–22 GB resident. One model also covers T7.28.
  - **STT:** Parakeet TDT 0.6B v2 stays, at 10.3% written WER on clean speech.
  - **Found and fixed:** offline Parakeet returned nothing when speech started on the first sample; `stt.py` now pads the start by 0.5 s.
  - **STT gate:** now gates `wer_written` (number formatting forgiven) on Parakeet. Noisy sets and a whisper.cpp runner were added.
  - **Licence notice:** `deploy/appliance/MODEL-NOTICES.md`, shipped as `models/NOTICE.md`.
  - **24 GB GPUs:** the VL-30B doesn't fit next to Parakeet; use the 8B there.

---

## 3. Wave 1: field workflow to spec (GAP §1)

### T7.5 Server: split transcription from extraction; verification and submit — L
Today `fv:transcribe` queues `fv:extract` straight away (`pipeline/jobs.py:128`).

- **Migration 0037.**
  - New session `state` value `awaiting_verify`. This is an expand-only change, so it needs a check-constraint update.
  - Table `app.session_verification`: org_id, session_id (PK), raw_transcript_id, verified_text, word_edits jsonb, photo_ids uuid[], submitted_at, submitted_by, mode (`scouter`|`timeout`|`urgent_after`), with RLS.
  - Org setting `verify_timeout_min` (default 60) and `verify_required` (default true) in the layered config.
- **Flow.**
  1. `transcribe` writes `session_transcript`.
     - Urgent sessions (the fast path) or `verify_required=false`: queue `fv:extract` as today, and mark the session for after-the-fact verification.
     - Otherwise: set `state='awaiting_verify'` and emit the device event `transcript_ready` (high).
  2. `GET /sessions/{sid}/transcript` returns the segments with word timings and confidence, so the phone can highlight low-confidence words.
  3. `POST /sessions/{sid}/submit {verified_text, word_edits[], photo_ids[]}`. It is idempotent by key, owner only, and only valid in `awaiting_verify`. It stores `session_verification`, links the photos (T7.7), and queues `fv:extract` on the **verified** text.
  4. `fv:verify_timeout`, a periodic job, extracts from the raw text after the timeout, sets `mode='timeout'`, and the report carries `verification:"unverified"`.
- **Accuracy loop for free.** `word_edits` become transcript corrections automatically. They feed the WER report and the boost list in place of the separate `PUT /sessions/{sid}/transcript-correction`, which is kept for compatibility.
- **Fix:** `fix_words` revisions on an already-extracted report now really re-run extraction. Today the `rerun:"extract"` flag is stored and never acted on.
- **Events:**
  - device: `transcript_ready`;
  - dashboard: `transcript_verified`, a new type in `events.py:50`. This is also a feed item (T7.14).
- **Tests:**
  - state machine (normal, urgent, timeout, double submit, submit after abandon);
  - RLS;
  - contract;
  - extraction uses the verified text;
  - after a timeout, extraction runs exactly once.
- Also delete the stale "stub mode" docstring (`sessions.py:1234`), and make the pipeline the default in the appliance compose (fixtures only in dev).
- **Done 2026-12-23** (commits 716820d…329c707; `tests/test_verification.py`, 18 tests). Where the build differs from the text above:
  - The wait is `state='processing'`, `stage='verify'`, not a new state `awaiting_verify`. Every client, export and state check already treats `processing` as "not ready yet", so nothing else had to learn a new state. Migration 0039's docstring has the reasons. T7.8's busy rule therefore reads `stage='verify'`.
  - The migration is 0039, not 0037 (numbers shifted by 2).
  - `fv:verify_timeout` is one scheduled job per session, at `due_at`, not a periodic sweep. A run that comes too early re-queues itself.
  - Sessions the rules already read as a safety hazard are also extracted at once, like urgent ones. Their check stays `pending_after` and re-extracts with cause `verify`.
  - The report field is `transcript_verification` (`verified`|`unverified`|`pending`), because `fields.verification` already holds the checker's flags.
  - `GET` returns word `conf` (the least likely piece's probability) and `low_confidence` 0.6 for the phone.
  - A phone without T7.6 can't submit, so its sessions wait out the timeout. Turn `verify_required` off for such an org until T7.6 ships.
  - `FV_GPU_METRICS` no longer follows `FV_PIPELINE`; set it with `--profile ai`.

### T7.6 Phone: verify transcript, then submit — L
- **New screen "Check transcript"**, before the existing review:
  - shows the server transcript, with low-confidence words underlined and tap-to-edit;
  - lists the Session's photos (T7.7) with remove/keep;
  - offers **Submit**.

  The phone's draft transcript (`DraftStt`) is shown, marked "draft", until `transcript_ready` arrives.
- **Driving safety.** When the drive detector says the vehicle is moving, don't show the editor. Instead:
  - a notification "Transcript ready — check when parked";
  - or the voice path: read the transcript back with TTS, and accept "submit" / "change that" / "later". This reuses `ReviewDialog` and the `ReviewCoordinator` busy logic.
- **Storage.** Room **v12**: `submission_outbox(session_id, verified_text, edits, photo_ids, state)`. A WorkManager worker sends it, using the same retry and conflict pattern as the revision outbox.
- **After submit**, the existing review screen shows the extracted Report as today. Its Confirm is optional, since verification already happened.
- **Tests:**
  - JVM tests for the outbox and state;
  - a Compose UI test;
  - the drive e2e suite extended with "record → transcript_ready → submit while parked".
- **Done 2026-12-23** (commits 871f1ae…c04339b). Tests: core-model `TranscriptCheckTest`, `DriveDetectorTest` and `CheckDialogTest`; sync `CheckFetcherTest` and `SubmissionSenderTest` (against `FakeChecks`, a MockWebServer copy of the T7.5 endpoints); capture-sdk `ScreenCheckTest` and `AndroidReviewHostCheckTest`; ui-components `CheckTranscriptScreenTest` and its screenshots. Where the build differs from the text above:
  - **Drive detector.** Nothing existed, so `core-model/drive/DriveDetector` was added. It uses the trail's GPS speed with hysteresis: moving at ≥ 4.5 m/s; parked after 30 s at ≤ 1.5 m/s, or after 2 min with no fix. `CaptureSdk.driving` exposes it.
  - **Finding a check.** `transcript_ready` carries no ids, so the event only triggers a sync. Checks are found by the result poll: `stage="verify"` fetches the transcript. An urgent report fetches its after-report check (no due time) when the report arrives. A report that arrives first expires a waiting check.
  - **Voice path.** A check is a review subject with id `check:<sid>` in the existing `ReviewCoordinator` and `ReviewDialog`. The prompt is "Here's what I heard: … Say yes confirm if that's right, or ask me later." The only answers are "yes confirm" (sent as heard, with every photo the server accepted) and "later". "Change that" defers the check to the screen, because words can't be edited by voice. A voice "cancel" also defers it; it doesn't discard the check.
  - **Notification.** It has two texts. While driving: "check when parked". Otherwise: "check the words". The tap opens the check (`EXTRA_CHECK`).
  - **The outbox row holds more than the plan lists.** The fetched transcript, due time, idempotency key, attempts, last error and voice state are in the row too, so the screen and the voice path work offline. States: AWAITING, PENDING, SENDING, ACKED, EXPIRED, FAILED.
  - **Photos.** A check whose kept photos are still uploading waits 30 s and tries again. If the server answers `unknown_photo`, the check is sent again without photos, so the words aren't lost.
  - **Server fix.** `submit` now compares the words with single spaces, so a transcript with double spaces no longer gives `verified_text_mismatch`.
  - **Not done here.** The review's Confirm was still asked for after a check ("optional" above). T7.8 made it optional.
  - **Home.** There is a "N transcripts to check" card that opens the soonest due. The Reports queue does not list checks.
  - **Drive e2e** (`tools/e2e-drive.sh`, passed 2026-12-23, patrol coverage 24/27). The detector assertions pass: off in the yard, on during the 45 mph leg, off again at the stop sign.
    - The voice-check step needs the real pipeline (`deploy --profile ai`). The default stack uses the stub pipeline, which never transcribes, so `/transcript` answers 409 `not_transcribed`. The step then records `transcript_check: skipped` in `drive-report.json` and the run goes on.
    - Running it against the AI stack is still to do.

### T7.7 Photos during a recording — M
- **Phone.**
  - Add a camera button on the recording screen and notification that calls `CaptureSdk.savePhoto(sessionId = current)`. `PhotoManifest.sessionId` and `PhotoOutbox.add(sessionId)` already exist (`PhotoManifest.kt:33`, `PhotoOutbox.kt:66`).
  - Make the fault id optional in `savePhoto`.
  - New `CaptureModel` events `CameraOpened`/`CameraClosed` pause the silence timeout (`CaptureModel.kt:404-405`); the max-length cap still applies. The 1 Hz location stays on.
  - The voice command "take photo" opens the camera (part of X3).
- **Server.**
  - `photos.py` accepts and stores `session_id` from the manifest, and checks it belongs to the same user and device.
  - `GET /sessions/{sid}/photos`.
  - The report view lists session photos with their own fixes. The trail cross-check already exists (`photos.py:1-17`).
- Each photo's own GPS fix is already in the signed manifest; this ticket only surfaces it in the report and feed.
- **Done 2026-12-23** (commits fdf2099…a215dac). Tests: api `test_photos`, `test_reportview` and `test_verification` (full suite 874 passed); capture-sdk `CaptureTimersTest` and the reducer property test; sync `PhotoOutboxTest`; ui-components `ShiftHomeTest` and its recording screenshots. Where the build differs from the text above:
  - **Same device.** `PUT /photos/{id}` answers 422 `unknown_session` when the Session was recorded on another device, not just by another user.
  - **Report view.** Each photo in `ReportDetail.photos` has `kept`: null until the scouter submits the check, then whether they kept it. The API contract tests now resolve `review-bundle.schema.json`, which no earlier response with a photo had exercised.
  - **Outbox hold.** A photo for a Session the server doesn't have yet stays queued (`session_not_uploaded`), and is sent when the Session opens (`SessionUploader.afterOpen` kicks the photo worker), so the server never refuses it as `unknown_session`.
  - **Camera hold.** While the camera is open the silence stop is held for at most 2 min (`cameraHoldMaxMs`); closing the camera counts as speech, so the 8 s warning starts again from then. The max-length cap still applies.
  - **Phone UI.** A Photo button on the home screen while recording; the in-app camera (`PhotoCapture`, T6.10) opens after the camera permission. There is no camera action on the notification: a notification can't open a camera over the lock screen without starting the activity, and the button is one tap away.
  - **Not done here.** The voice "take photo" waits for X3. Photos in the live feed wait for T7.14.

### T7.8 Busy gate for all speech — S
- One `SpeechScheduler` in capture-sdk owns all TTS: review read-back, crew alerts, approach alerts, the briefing, ETR reminders and dispatch messages (T7.17).
- **Gate:** speak only in `Idle`, 2 s after the last speech, not in a call, not while the camera is open, and not in quiet mode. This lifts the existing rule from `ReviewCoordinator.kt:83-84,263-271`.
- **Queue:** ordered by priority, with expiry per message (an approach alert expires once it is passed).
- **Urgent safety alerts** (hazard approach, `priority=urgent` dispatch) may interrupt only *between* sessions. During a recording they play a short tone and wait. They never speak over a recording, because that would end up in the evidence audio.
- Fixes `CrewAlertWatcher.kt:40-51`, which speaks mid-recording today.
- The scheduler reports `busy` reasons to T7.12.
- **Done 2026-12-23** (commits ba9287b…dee28be). Tests: capture-sdk `SpeechSchedulerTest`, `ReviewCoordinatorTest` (the camera and a message hold the review; an urgent line cuts in) and `CaptureControllerTest` (a crew alert and an approach alert offered during a report); api `test_verification` and `test_pipeline` (full suite 876 passed). Where the build differs from the text above:
  - **Which speech it owns.** `SpeechScheduler` (capture-sdk `speech/`) queues the phone's own lines: the four watchers' (crew alerts, approach alerts, ETR reminders, the briefing) and later dispatch (T7.17). The reducer's status lines ("still recording", "saved", "paused for 15 minutes") still go straight to the player: they describe the capture state itself and some must play during a report.
  - **Review.** It keeps its own dialog and listening rules, but shares the gate (`SpeechGate`, lifted from `ReviewCoordinator.channelFree`, now also closed while the camera is open). It starts no report while a message plays, and messages wait while it runs.
  - **Priorities.** URGENT (a fault ahead), HIGH (a crew alert), NORMAL (an ETR reminder), LOW (the briefing). Lifetimes: 45 s, 5 min, 5 min and 30 min. A line with the same tag replaces the waiting one; `withdraw(tag)` drops one.
  - **Urgent lines.** They skip the 2 s quiet gap and cut in ahead of a review dialog (it is interrupted and voiced again later), in Idle or paused, never in a call. During a report the watcher's earcon has already played, so the scheduler adds one buzz (no sound in the evidence audio) and waits.
  - **Quiet mode** drops waiting ordinary lines; urgent ones are still said.
  - **Busy reasons** for T7.12: `CaptureController.speechBusy()` gives `off`, `recording`, `paused`, `in_call`, `camera`, `scouter_speaking`, `settling`, `phone_speaking` and `review`.
  - **The review's Confirm after a check (from T7.6).** When the scouter checked the words and the checks flagged nothing on a non-urgent report, extraction accepts it as the scouter's confirmation (`auto_accepted`, revision channel `transcript_check`). The phone stores it as confirmed and doesn't read it back. It files its fault like any confirmed hazard and can still be revised or confirmed on the screen. Flagged and urgent reports still need the Confirm.

### T7.9 Offline TTS guarantee — M
- **Short term:** pick a system voice whose `Voice.isNetworkConnectionRequired()` is false. If none exists, fall back to tones plus on-screen text, and warn in Settings.
- **Then:** bundle an offline voice through the sherpa-onnx the app already ships.
  - **Kokoro** is Apache-2.0.
  - **Piper**'s engine and voice licences were *not* verified; the research refuted one claim about the GPL status of `piper1-gpl`. Do a licence check before choosing Piper.
  - Measure latency and APK size on the Samsung test phone.
- Done when: every spoken path works in airplane mode.
- **Done 2026-12-23** (commits 76f394c…e39b372). Tests: capture-sdk `OfflineVoiceTest`, `SpokenTextTest`, `BundledVoiceEvalTest` (host, writes `evals/tts/report.json`) and the full unit suite (462 passed); ui-components `ShiftHomeScreenshotTest` (`home_no_voice.png`); on the API 36 emulator in airplane mode, `OfflineVoiceOnDeviceTest` (system voice, bundled voice to the end and cut mid-line, and the feedback's own choice). Where the build differs from the text above:
  - **Voice order.** An offline system voice (English, US first, then quality and latency; never one marked not installed), else the bundled voice, else none. A network voice is never used, even online: it would send every line to the engine's vendor. With no voice, earcons and haptics still play and the line goes to `CaptureSdk.unspokenLines`, which the app shows as a toast; `CaptureSdk.speechVoice` says which source is in use, and the home screen's Settings warns on NONE.
  - **Kitten, not Kokoro.** The bundled voice is KittenTTS nano 0.8 int8 (Apache-2.0, 25 MB model, about 34 MB with its lexicons), speaker 1. On the host Kokoro int8 ran at RTF 0.7–1.6, too slow for a phone's CPU; Kitten runs at about 0.3. Piper was not tried.
  - **Lexicon, not espeak-ng.** sherpa-onnx 2.x reads English through a lexicon and silently skips words it lacks. The voice uses sherpa-onnx's `lexicon-en-us.txt` plus ours (`tools/tts-lexicon-extra.txt`, 20 trade words such as crossarm, recloser and padmount). `SpokenText` reads numbers, units and initialisms out in words first. **Legal review needed:** the lexicon's header names CMUDict and espeak-ng's `en_list`, which is GPL-3.0.
  - **Intelligibility.** `BundledVoiceEvalTest` says 50 of the phone's lines (prompts, watcher lines, review summaries) and transcribes them with the draft STT model: WER 0.083, RTF 0.30, first sentence p50 0.87 s and max 2.0 s, load 1.3 s, no out-of-lexicon words.
  - **Sentence at a time.** Lines are split at sentence ends and at a comma after 6 words, and the next sentence is synthesized while one plays, so only the first is a wait (0.8–0.9 s on the emulator).
  - **Delivery.** Like the wake-word and STT models, the voice is not in the APK: `tools/fetch-models.sh` fetches it (pinned checksums) and `tools/push-models.sh` puts it in the app's no-backup dir, so it adds nothing to the APK's size. `--stage-tts` stages it for the on-device test.
  - **Not done here.** Latency on the Samsung test phone was not measured ([HW], the phone was not attached); the emulator's figures are the host's CPU.

### T7.10 Wake phrase "okay Rscribe" — M
- Add the keyword to `wakeword-api/.../Keywords.kt:53`, tune the sherpa KWS threshold, and keep "okay field voice" as an alias for one release.
- Re-run `evals/wakeword` for false triggers on cab-noise and radio-chatter clips, and for hit rate with synthetic `say` voices plus recordings by the user.
- "Rscribe" may be transcribed as "are scribe"/"our scribe". Add it to the STT boost list and the phrase vocabulary.
- **Done 2026-12-23** (commits 26acd1c…46215c4). Tests: api `test_pipeline` (11); wakeword-api 27, wakeword-sherpa 21 (incl. `WakePhraseEvalTest`, `HostReplayTest`), capture-sdk unit suite 462, all passing. Where the build differs from the text above:
  - **Several spellings, one keyword.** The KWS model spells words from BPE pieces and has no word "Rscribe". `Keyword.sounds` lists spoken spellings; the engine writes one sherpa line per spelling under the same `@id`. START is `start.okay_rscribe` listening for "okay are scribe", "okay our scribe" and "okay r scribe" at threshold 0.15.
  - **How it was picked.** `WakePhraseEvalTest` ran 6 spelling sets × 5 thresholds (0.15–0.35) on the real engine behind the Silero gate, with 12 macOS `say` voices saying "okay R scribe" (how `say` pronounces it). It picks no false accepts first, then the best worst-case hit rate. The pick hears it in 8/12 clips clean, 7/12 under cab noise at 10 dB and at 5 dB SNR, and 1/12 through the radio chain. It had no false accepts on 180 field-speech clips, on 144 lines that sound near it ("okay describe", "our scribe", "subscribe"…), on 180 s of cab noise, or on radio chatter. Single spellings heard only 5–9 of 12 clean. In the app's own host replay (`report.json`, both wake phrases in each set) it is 10/12, with no false accept in any set. Report: `evals/wakeword/rscribe-report.json`.
  - **Radio is a known weakness.** Every candidate heard 0–2 of 12 clips through the synthetic radio chain (300–3000 Hz, clipped, hiss, squelch tail). The test gates on clean and cab audio (worst > 0.5) and only reports radio. The chain may be harsher than a real radio speaker; only recordings will tell.
  - **Synthetic only.** The cab noise and radio are synthesized, not recorded, and none of the clips are the user's or scouters' voices ([HW]; M1 re-picks from false accepts per hour on field audio).
  - **Alias.** `START_LEGACY` ("okay field voice", T3.1's threshold) stays in the idle, closing and review sets for one release. Remove it after that.
  - **STT.** The server's Parakeet boost list now always starts with "Rscribe" (`PRODUCT_TERMS`). On scratch audio it turned "our scribe" into "rscribe" for 3 of 4 voices. The phone's draft STT decodes greedily with no hotwords, so it is not boosted. Transcripts are not rewritten after the fact: what the model heard is the record.

---

## 4. Wave 2: scouter state, roster, live feed (GAP §2.2, §2.3, §2.7)

### T7.11 Server: scouter state model — M
- **Migration 0038.**
  - `app.scouter_state`: current row per user. Fields: state, since, device_id, shift_id, session_id, work_order_id, last_fix_at, position geography NULL, position_source (`live`|`last_report`), battery.
  - `app.scouter_state_event`: append-only history, with retention rules like the trail.
- **States:** `off_shift | available | recording | verifying | en_route | on_job | unavailable`. `stale` is derived when there has been no heartbeat for 5 min while on shift.
- **API.**
  - `PUT /devices/{id}/state {state, at, reason?, position?}`: owner device only, rate-limited, idempotent by `at`.
  - Position is stored only when the org setting `live_positions` is on (D1). Otherwise `position_source='last_report'`, filled from the latest report fix.
- **Events:** dashboard type `scouter_state` (throttled to one per user per 10 s).
- **Server-side transitions.** Shift start/stop is already known. Work-order acceptance sets `en_route`/`on_job` (`operations.py`). Sessions at `stage='verify'` (T7.5's wait) set `verifying`.
- Tests: transitions, RLS, D1 off means no live position is ever stored, retention.
- **Done 2026-12-23** (commits 2decd77…c3da416). Tests: api 891 passed, 12 skipped (incl. the new `test_scouterstate` 13 and a retention case); schemas 111. Where the build differs from the text above:
  - **Migration 0040**, not 0038 (T7.5's verification and T7.35's web keys took 0038/0039). Later Rscribe migrations shift by two.
  - **`reporting`, not `recording`.** Contract rule 12 R10 keeps that word out of enum values, so the state for "a session is open" is `reporting`.
  - **No shift record, no accept step.** The server has no shift start/stop of its own (only `session.shift_id`), so shift state comes from the phone's reports (T7.12). Work orders have no "accept": `en_route` comes from the phone, and a crew member moving the work order to `in_progress` makes them `on_job`. `complete`, `cancelled` or back to `open` returns the crew to `available` (or `verifying` if a check still waits); so does the crew it was taken from. The caller is settled at once, crew mates by a `scouter_settle` job, because a field worker can't see their rows.
  - **The server refines a phone's `available`.** A check still waiting keeps the scouter `verifying`; an `on_job`/`en_route` the server set stays until the server clears it. Any other state the phone sends wins. A scouter whose phone never reported has no row, and the server does not make one.
  - **Positions (D1).** Off: the phone's fix is dropped unread and the position is the latest report's (`last_report`), or none (`position_source='none'`, a third value). On: `live`. Turning it off drops a stored live fix at the next report.
  - **Throttle with a trailing event.** The first change in a 10 s window is announced at once; later ones queue one `scouter_state_event` job for the window's end, so the dashboard never misses the last change. Heartbeats with no change make no event and no history row; nor does moving from one waiting check to the next (still `verifying`).
  - **Limits.** 30 reports a minute per scouter (429 with `Retry-After`); an `at` more than 5 minutes ahead is 422 `at_in_future`; an `at` at or before the stored one answers `applied: false`.
  - **History is append-only and under the trail rule.** A legal hold on the scouter keeps it. Its UPDATE grant only lets retention lock rows (a policy refuses every changed row).

### T7.12 Phone: state heartbeat — S
- Send the state on every `CaptureModel`/shift/work-order transition and every 60 s during a shift, with battery level. When `live_positions` is on, attach a coarse fix (the latest 30 s batch fix).
- Use the signed `/config` to learn the setting. This also completes **T6.25 (phone)**: fetch and verify the signed config, cache it, and expose feature flags to the UI.
- Queue the heartbeat offline but send only the latest one (no backlog flood).
- **Done 2026-12-23** (commits 00a4839…94376c6). Tests: sync 347, capture-sdk 464 (new: `VerifiedSettingsTest` 4, `ScouterStateReporterTest` 6, `CoarseFixTest` 2, an `ApiClientTest` case); the app compiles. Where the build differs from the text above:
  - **The reporter lives in the SDK runtime, not the capture service.** The service is destroyed at shift end, and the `off_shift` report must still go out. A 15 s tick sends what changed; the 60 s heartbeat rides the same tick.
  - **Latest only, in memory.** A report waiting offline is replaced by each newer one. If the process dies before the phone is back online, the `off_shift` is lost; the server's stale flag (T7.13) covers that.
  - **State priority on the phone:** `off_shift` > `reporting` (a session is open) > `unavailable` (break) > `en_route` > `verifying` (a check waits) > `available`. The server may still refine `available` (T7.11).
  - **Signed config (T6.25 phone).** `VerifiedSettings` re-verifies the cached JWS (`config.jws` in no-backup storage) at start and fetches again at each shift start and every 30 min. A rejected config, or one for another device, clears both the state and the cache; a failed fetch keeps them. UI flags may use the cached answer. Settings that send data off the phone (`live_positions`, `shift_trail_upload`) need a config fetched and verified in this process.
  - **The fix is coarse:** the latest trail point, rounded to 4 decimals (~11 m), with the accuracy no finer than 11 m.
  - **Errors.** A 429 waits `Retry-After` (30 s by default). Other non-retryable answers (404, 422) drop that report; the next change or heartbeat sends a fresh one.
  - **App.** An assigned work order shows "On my way" during a shift (`en_route`; "Not going" undoes it). A home card shows the state dispatch last saw and a break toggle. Availability resets to free at shift end.

### T7.13 Roster and statistics — M
- `GET /roster`: every scouter with display name, crew, roles/work functions, current state and since-when, position (per D1), current session or work order, battery, app version, and the stale flag. It joins `users`, `fleet` and `scouter_state`.
- `GET /roster/stats?from&to&storm`: per scouter and totals.
  - Time in each state.
  - Reports per on-shift hour.
  - Time to first report after shift start.
  - Verify turnaround (from `transcript_ready` to submit).
  - Messages acknowledged and the share acknowledged.
  - Faults found, and faults resolved.
- Use golden fixtures like `kpis.py` (`FV_UPDATE_GOLDEN=1`). Permission: `roster.read` = supervisor, dispatcher, admin.
- **Done 2026-12-23** (commits 35415a1…c88fdb7). Tests: api 901 passed, 12 skipped (new `test_roster` 10, with golden files `shifts` and `empty`); schemas 111. Where the build differs from the text above:
  - **New `dispatch` tag** for the Rscribe dispatch routes (T7.14–T7.17 use it too).
  - **Who is a scouter:** an active user with the `field_worker` role, or anyone whose phone has reported a state. One whose phone never reported reads `off_shift` with `since: null`.
  - **Filters:** `crew_id` (current members) and `off_shift=false`. The GeoJSON variant waits for T7.15.
  - **D1 at read time.** The roster also checks the tenant's `live_positions`. A live fix stored before the setting was turned off shows as the latest report's place (or none) until the phone's next report replaces it. Lower config layers can only turn the setting off, and the phone's own report already obeys them.
  - **The app version** is that of the phone that last reported, else the scouter's newest enrolled phone.
  - **Stats window:** `from`..`to` with a UTC offset, at most 92 days. Without them it is the storm's span, else the last 24 h. It is clipped to now. The state as the window opens is the last change before it, so a shift already running is timed but not counted as a shift start.
  - **`first_report_in_shift`, not "time to first report after shift start".** Contract rule 12 R10 keeps "start" out of property names. It gives count, median, p90 and `shifts_without_report`.
  - **Rate:** only reports made while on shift count towards `reports_per_on_shift_hour`; `reports` counts all in the window.
  - **Verify turnaround** runs from `session_verification.created_at` (transcript ready) to `submitted_at`. Timeouts are counted (`timed_out`), not timed.
  - **Faults:** found = filed by them (`identified_by`); resolved = their moves to `remediated`. With `storm`, only that storm's faults count.
  - **`messages` is null** until T7.16 adds dispatch messages; the shape (received, acknowledged, acknowledged_share) is already in the contract.

### T7.14 Live data feed with saved filters — M
- **Migration 0039:**
  - `app.feed_item`: id, at, type, severity, area geography, user_id, ref ids, headline, body jsonb, written in the same transaction as the event it mirrors;
  - `app.feed_filter`: user_id, name, rule jsonb.
- **Item types:** report submitted, transcript verified, photo added, fault filed or changed, scouter state change (throttled), message sent or acknowledged, link suggested, weather alert, and break-glass (B4).
- **API.**
  - `GET /feed?filter_id|types&severity&bbox&user&q&after` (cursor paging).
  - `POST/GET/PATCH/DELETE /feed-filters`.
  - `GET /events/dashboard?feed=1` streams **full feed items**, not sync nudges, filtered server-side by the client's active filter.
- **Columns by role**, as in `exports.py`: auditors see no audio links, guests see only their own items.
- The **headline** is `dispatcher_headline` from T7.27 when present, and otherwise a template.
- **Done 2026-12-23** (commits 32e6eb6, 5e3b4f4…3751f13). Tests: api 913 passed, 12 skipped (new `test_feed` 11); schemas 111. One full run had `test_hardened_upload`'s no-lock-held check fail once; it passed alone and in the next full run (a timing flake). Where the build differs from the text above:
  - **Migration 0041**, not 0039 (the numbers moved up by two). Items are keyed `(org_id, seq)`, not by an id. `geom` holds a point, or a weather layer's bounding box.
  - **Each item has its own event.** `feed.add` emits a dashboard `feed` event and stores the item under that event's `seq`. Items therefore commit in order, and `Last-Event-ID` works for them as for any event. Without `feed=1`, a dashboard gets `{"t":"sync","type":"feed"}` and fetches `GET /feed?after=`.
  - **Where items come from:**
    - reports stored by the pipeline or a stub, and the urgent placeholder;
    - the transcript check;
    - photo upload;
    - fault filing (including the urgent fast path), state moves, classification from the voice report, and assignment with a work order;
    - each scouter-state announcement, so the 10 s throttle holds;
    - weather import;
    - break-glass request, decision, revocation and lapse.
    Sign-offs make no item. Messages and link suggestions come with T7.16 and T7.21.
  - **Paging:** newest first with `before`; with `after`, the items after that seq, oldest first. `next` holds the next page's query, and `head` is where to open the stream.
  - **Query filters:** `types` is comma-separated; `severity` is a minimum; `bbox` leaves out items with no place; `user` is one user; `q` matches the headline (LIKE's wildcards are taken as plain text). A saved filter and the query both apply.
  - **Who sees what:**
    - Territory follows RLS (migration 0041): an item with no place is hidden from a territory-restricted user unless it is about them.
    - A guest (an assignment with `expires_at`) sees only items about themself.
    - Only admins and auditors see others' break-glass items, as in `listBreakGlass`.
    - `audio_session_id` goes only to `feed.audio`, a new permission held by supervisors and admins. Auditors don't get it (as planned), and neither do dispatchers, because they can't play audio (`audio.play` is OVERSIGHT).
  - **Scouter-state items** carry a place only while `live_positions` is on. Retention deletes them with the `trail` rule (`feed_state` part); a user hold keeps them.
  - **Stream:** `GET /events/dashboard?feed=1[&filter_id=]` needs `feed.read`. A saved filter is read once, when the stream opens. The contract's `StreamEvent` gains `t: feed` with `item`. This had an R10 review: it goes to the console's stream only, and a device stream never carries it.
  - **Headline:** a report's `dispatcher_headline` when its body has one (T7.27 will add it). Otherwise a template with the scouter's display name, fixed when the item is written.

### T7.15 Scouter position layer — S
- Tile layer `scouters` (and a `GET /roster` GeoJSON variant): live positions only when `live_positions` is on. Otherwise the last-report location, drawn with an age ring.
- No history trails on the map; per-report trails stay in the report view.
- **Done 2026-12-23** (commits a956f8d…87f5bd1). Tests: api 917 passed, 12 skipped (new `test_scouter_layer` 4); schemas 111. Where the build differs from the text above:
  - **Tile layer `scouters`** is for `roster.read` (dispatchers, supervisors, admins), minzoom 0. It draws only scouters on shift who have a place. It applies D1 when the tile is read, as the roster does: a live fix stored before `live_positions` went off gives way to the latest report's place, or to none.
  - **Age ring:** each feature carries `fix_at` and `age_s` (the fix's age in seconds at tile time), plus `state`, `stale` and `position_source`. The console draws the ring; the server sends no age bands. Tiles stay `private, max-age=15`, so ages are at most 15 s old.
  - **GeoJSON variant:** `GET /roster?format=geojson` (`application/geo+json`). It uses the roster's own filters, so off-shift scouters are in it unless `off_shift=false`; the tile layer always leaves them out. Each Point's `properties` is the roster row less `position`, plus `age_s`; scouters with no place are left out.
  - The age comes from the stored `last_fix_at`. Each phone state report sets the place again (T7.11): the live fix, the newest report's place, or none.

---

## 5. Wave 3: dispatch messages and recommendations (GAP §2.4–2.6)

### T7.16 Server: dispatch messages — M
- **Migration 0040:**
  - `app.dispatch_message`: id, from_user, to_user[] or crew, text ≤ 500, priority `normal|urgent`, ref_fault/report, source_recommendation_id, expires_at;
  - `app.message_receipt`: message_id, user_id, delivered_at, spoken_at, acknowledged_at, reply.
- **API.**
  - `POST /messages` (perm `message.send` = supervisor/dispatcher), `GET /messages?to|from|ref`, `GET /messages/{id}`.
  - Device side: `GET /devices/{id}/messages?after` and `POST /messages/{id}/receipts`.
- **Delivery:** device SSE event `message` (high), which already exists as a stream. The phone fetches the full message by id. The dashboard gets feed items for sent, delivered, spoken and acknowledged.
- **Audit:** messages are evidence (who told whom what, and when), so they are included in the audit chain and in evidence packs for the linked work order.
- **Done 2026-12-23** (commits 0225923…01b33dc). Tests: api 935 passed, 12 skipped (new `test_messages` 16, an evidence-pack case, RLS seed rows); schemas 111. Where the build differs from the text above:
  - **Migration 0042**, not 0040 (migrations shifted by two). Refs are `ref_flag_id`, `ref_report_id` and `ref_work_order_id`. Receipts also keep `device_id` and `ack_via` (`voice|button`). Messages and receipts are append-only in effect: a message never changes, and each receipt step is set once.
  - **Recipients are fixed at send.** A crew is expanded to its members at that moment and stored in `to_users` (1–200 people); `crew_id` is kept for display. Errors: `unknown_recipient`, `unknown_crew`, `no_recipients`, `too_many_recipients`, `unknown_ref`, `bad_expiry` (future, at most 7 days).
  - **Who may:** `message.send` = dispatcher and supervisor; admins don't send. `message.read` = dispatcher, supervisor, admin and auditor. RLS lets a field worker see only messages sent to them and their own receipts.
  - **Idempotency-Key** on `POST /messages`: a replay returns 200 with `Idempotent-Replayed: true`; the same key with another body is 422 `idempotency_key_reused`.
  - **No fetch by id on the phone.** The device `message` event is `high` and carries no content; the phone reads `GET /devices/{id}/messages?after=` (its inbox: unexpired messages to it, oldest first, the last 24 h without a cursor). Expired messages leave the inbox but still take receipts.
  - **Receipts:** an acknowledgment also marks delivered. A reply needs an acknowledgment (`reply_needs_ack`); a second, different reply is 409 `already_replied`. Times more than 5 minutes ahead are refused.
  - **Feed:** `message_sent` (high when urgent), `message_delivered`, `message_spoken`, `message_acknowledged`; a reply shows as `message_acknowledged` with "X replied: …".
  - **Audit:** `message.sent`, `message.delivered`, `message.spoken`, `message.acknowledged`, `message.replied`; text and reply are recorded by SHA-256.
  - **Evidence pack:** `messages/<id>.json` (the message and its receipts) for messages that refer to the work order, its faults or its reports.
  - **Roster stats** `messages` is now filled in: received, acknowledged and `acknowledged_share` for messages sent in the window.
  - Not built: a send rate limit, and a retention rule for messages (they are evidence and kept).

### T7.17 Phone: messages inbox and speech — M
- Room v12 (same migration as T7.6): `message(id, text, priority, received_at, spoken_at, acked_at)`.
- On the SSE `message` event: fetch, store, send the `delivered` receipt, and queue the message in `SpeechScheduler` (T7.8). Speaking it sends `spoken`.
- **Acknowledge** by voice ("got it", "copy") within 10 s of speaking, or with a button in the inbox. That sends `acknowledged`.
- **Reply** by voice: a short dictated reply, transcribed by the phone's draft STT and sent as text. This is optional; build it behind a flag.
- Inbox screen with unread badges.
- **Done 2026-12-23** (commits 441f380…0fc5efb). Tests: capture-sdk 468 and sync 357 unit tests pass (new `MessageRepositoryTest` 9, three ack-window cases in `CaptureControllerTest`, a dispatch case in `SpeechSchedulerTest`); ui-components `InboxScreenTest` 3 with a Roborazzi golden; the wake-word fixtures and evals report regenerated with the ack phrases. Where the build differs from the text above:
  - **Room v13**, not v12 (T7.6 took v12). Table `dispatch_message`: the server fields (sender, crew, text, urgent, refs, expiry) plus received, delivered, spoken and acked times, `ack_via`, the reply, and a dirty flag with a `rev` for the receipt.
  - **Fetching.** `CaptureSdk.syncMessages` runs at start, on the device `message` event, on a stream reconnect, and when the inbox opens. It pages the inbox from the newest id held (at most 10 pages), stores each message once and marks it delivered. It then posts every dirty receipt in full and prunes rows older than a week. 403, 404, 409 and 422 stop the retries; other failures wait for the next sync. There is no WorkManager retry.
  - **Speech.** New messages that are not acknowledged or expired are queued as a `dispatch_message` line: an urgent one is URGENT (a tone during a report, then it cuts in) and lasts 15 min; a normal one is HIGH and lasts 30 min. They are said in quiet mode too. Messages that arrive with no shift running aren't spoken; they wait in the inbox. The spoken line names no ack phrase, because the mic hears the speaker.
  - **Voice acknowledgment.** A new `ACK` keyword set ("got it", "copy that", "roger that", "understood", plus the wake phrases) is live for 10 s after a message is said in full, and only when idle with no review open. Bare "copy" is left out: it is too short to spot reliably. Recall on synthetic voices was copy that 11/12, understood 9/12, roger that 7/12 and got it 4/12; real voices are not measured. An ack plays the ACK earcon and never reaches the reducer.
  - **Button acknowledgment** in the inbox also withdraws the line if it is still waiting to be said.
  - **The voice reply is not built.** Dictating outside a report conflicts with "idle audio never leaves the ring" (10 §0 item 1), and the mini-session capture it needs doesn't exist. A typed reply (1–500 characters, after the acknowledgment, one per message) is built instead.
  - **Home card** "Messages" with a badge counting messages not acknowledged and not expired. Like faults and guides, it sits outside the read gate.
  - Not built: hardened mode doesn't seal messages, and acknowledgments aren't written to the shift log, to avoid an events schema change.

### T7.18 Routing service on the appliance — M
- An OSRM container built from an OSM road extract the admin imports as a file: `birdseye routing import territory.osm.pbf`. This reuses the `.osm.pbf` path of the OSM power seed. Geofabrik extracts are free and need no credentials.
- **Not verified:** arm64 images, and memory and build time for a state-sized extract. Measure on the Mac first. If OSRM is too heavy, try Valhalla.
- **When routing is down:** the recommender falls back to straight-line distance × 1.4 and labels its answer "approximate".
- **Never** call the public OSRM demo server.
- `ops` preflight checks that the routing data is present and how old it is.
- **Done 2026-12-23** (commits 962eb6c…453f1fd, egress baseline 92d7ff2). Tests: api `test_routing` 11 (one against a live OSRM when `FV_TEST_ROUTING_URL` is set), `test_deploy` +1; birdseye 57 (new `test_routing` 8). Measured on the Mac, Docker VM 4 GB / 2 vCPU, osrm-backend v6.0.0 (it ships arm64), car profile:
  - Delaware, 21 MB extract: 13 s, 0.5 GB peak, 0.15 GB graph.
  - Colorado, 373 MB extract: 130 s, 3.2 GB peak in osrm-extract, 1.2 GB graph. Serving takes 0.85 GB; a table of 200 scouters to one fault answers in about 55 ms. With the e2e stack running in the same 4 GB VM, the extract was killed for memory (exit 137). Budget about 9× the extract size for the build. OSRM is light enough, so Valhalla was not tried.
  - **OSRM snaps any point to the nearest road, however far.** A Denver point on the Delaware graph came back 2,500 km off with a normal duration. The client treats a snap over 1 km as off the graph, and also an unreachable (`null`) pair; both are estimated.
  - **Fallback:** straight line × 1.4 at 40 km/h (`FV_ROUTING_FALLBACK_KMH`), marked `approximate`. After a failed call the client skips OSRM for 30 s, so an outage costs one 3 s timeout, not one per request.
  - **Layout:** `/srv/birdseye/routing/current → graph-<time>/territory.osrm.*` plus `meta.json` (source, sha256, OSM data date from the .osm.pbf header, build time). The build runs with `--network none` next to the served graph and replaces it only once complete; `previous` keeps the last one. The data is rebuilt from the extract, so it isn't backed up.
  - **Service:** `routing` on a new internal network that only the api and worker also join; with no graph it waits and logs the import command. `birdseye routing status` and preflight (`routing-data` warns past 180 days; `routing` warns when it doesn't answer). In development, `--data-dir deploy/routing-data`.
  - Not built: truck profiles (line trucks route as cars) and turn-by-turn routes. Only the many-to-one `table` that T7.19 needs is built.

### T7.19 Recommendation engine — L
New `recommend.py`, perm `recommend.read`.

1. **`GET /faults/{id}/candidates`.** Ranks scouters who are `available` (or `on_job` with a lower score).
   - Score = ETA (OSRM table/many-to-one, scouters → fault) + work-function/skill match + current load + shift time left + stale penalty.
   - Every candidate carries a `reasons[]` list, e.g. "12 min drive", "qualified: line patrol", "on shift 6 h of 10".
   - For multi-fault planning later, use VROOM (BSD-2) on the same OSRM ([VROOM](https://github.com/VROOM-Project/vroom)). VROOM priority only drops jobs; urgency must be a time window.
2. **`POST /reports/{id}/notify-suggestions`.** Decides who should be told about a new report.
   - Rules: scouters whose position or route is within R of the report, scouters in the same patrol zone, and anyone heading there (`en_route` with a work order nearby). Hazard types `road_blocked`/`flooding`/`wire_down` widen R.
   - The LLM drafts one short note per recipient from the report's `notes_for_others` (T7.27) and the recipient's context ("you're 2 mi north; avoid Elm Rd").
   - Returns a draft list. The dispatcher edits and sends it through T7.16, and `source_recommendation_id` links them.
3. **Proactive:** on each new safety fault, `fv:recommend` precomputes both lists and posts a feed item "3 scouters could take this". It never sends anything itself.
4. **Eval:** extend the drill scenarios (`schemas/drill-scenario.schema.json`) with expected candidates and recipients. Results are deterministic like `drill.py`, and become golden tests.
- **Done 2026-12-23** (commits f266c11…7f33dc6). Tests: api `test_recommend` 14 (a golden ranking in `tests/fixtures/recommend/` and a fault filed through to the feed item), the drill dry run with the new checks, RLS seed rows; schemas 111. Where the build differs from the text above:
  - **Paths** follow the existing names: `GET /hazard-flags/{fid}/candidates`, `POST /reports/{rid}/notify-suggestions`, plus `GET /recommendations/{rec_id}`. Each answer is kept in `app.recommendation` (migration 0043) so a sent message can name it. A GET keeps a row on every call, and there is no retention rule for the table yet.
  - **Score** (lower is better), in minutes: drive ETA + state (`available` 0, `reporting`/`verifying` 5, `on_job` 30) + 20 if not qualified + 10 per open work order on their crews + 15 in the last hour of the shift + 15 if the phone is stale. A scouter whose place is from their last report adds its age (up to 20); with no place at all, 60. `en_route`, `off_shift` and `unavailable` scouters aren't candidates. The report's author is.
  - **Skills:** `work_function.hazard_types` (new column, set with `fieldvoice-admin work-function-hazards`; `*` means any). When no function names the hazard, nobody is marked unqualified.
  - **Shift time left** uses the org setting `shift_length_h` (12) from the first event after the last `off_shift`.
  - **Notify:** the radius is `notify_radius_mi` (2), or `notify_radius_wide_mi` (5) for wire down, road blocked and flooding. It's measured straight-line from the scouter's place, not along a route (routes aren't stored). Patrol zone and a work order whose fault lies inside the radius also qualify. Each note is first written from a template (direction, distance, the hazard's safe-distance advice, the `notes_for_others` text when T7.27 adds it). With `draft=auto` the LLM rewrites them, and a rewrite is kept only if every number in it appears in the facts it was given.
  - **Proactive:** filing a high or critical fault queues `fv:recommend`. It keeps a candidate list (top 3) and a template-only notify list, then posts a `dispatch_suggested` feed item ("3 scouters could take this wire down: …"). It sends nothing.
  - **Drill:** `expect.candidates` is a prefix of the ranking (ties go by part); `expect.notify` must match the recipients exactly.
  - Not built: VROOM multi-fault planning.

---

## 6. Wave 4: report analysis (GAP §2.8)

### T7.20 Fix the duplicate-check bypass — S
`file_safety_fault` (`pipeline/jobs.py:188-197`) and the fast path skip the `duplicate_distance_ft` check that hand-filed faults get.

- They still file the fault, because a hazard must never be blocked.
- They also create a **suggested** `duplicate` link (T7.21) to the nearby open fault.

Add a test for it.
- **Done 2026-12-23**, after T7.21 because it needs the link table (commits 37f96db, fba50d0). Tests: a pipeline case in `test_pipeline`, the matching rules in `test_links`. Where the build differs from the text above:
  - Every fault filed with a report (the pipeline's safety fault, the fast path, a confirmed hazard report) gets the check, in `faults.file_flag`. A person filing by hand already got the 409 and chose `confirm_new`, so theirs doesn't.
  - The match is the nearest open fault within `duplicate_distance_ft` of the same hazard type, or of any type while either is `unclassified_hazard`. The fast path's fault is checked again when it is classified or moved to the confirmed pin.
  - Score: 1.0 on the spot down to 0.5 at the org's distance, ×0.8 when a type isn't known yet. Reasons: the distance, the type match, how far apart in time.

### T7.21 Links and groups — M
- **Migration 0041** (built as 0044):
  - `app.fault_group`: id, primary_flag_id, state `auto|confirmed`, confirmed_by, at;
  - `app.fault_link`: a, b, kind `duplicate|related`, state `suggested|confirmed|rejected`, score, reasons jsonb, by, at, unique (a, b, kind).
- **Rules,** following Oracle NMS ([grouping](https://docs.oracle.com/en/industries/energy-water/network-management-system/2502/nms-users-guide/NMS_USER_25025/03_WT_EventMgmt.04.27.html)):
  - `duplicate` merges into a group with one primary. Members get the existing `duplicate` status with `duplicate_of=primary`, which reuses the transition in `faults.py:267`. Each report keeps its own id and evidence.
  - `related` links two faults without merging them; both keep their status.
  - A **confirmed** group is never regrouped automatically, but new reports may still be *suggested* into it.
  - Rejected suggestions are remembered, so the same pair is not suggested again.
- **API:**
  - `GET /faults/{id}/links`, `GET /fault-groups/{id}`;
  - `POST /fault-links` (manual);
  - `POST /fault-links/{id}/confirm|reject`;
  - `POST /fault-groups/{id}/split`.
- Evidence packs include group members. KPIs count a group once.
- **Done 2026-12-23** (commits 332a7bc…e8a6bdf). Tests: api `test_links` 8, an evidence-pack case, RLS seed rows; schemas 111. Where the build differs from the text above:
  - **Paths** follow the existing names: `GET /hazard-flags/{fid}/links`, `GET /fault-links/{link_id}`, `POST /fault-links`, `POST /fault-links/{link_id}/confirm|reject`, `GET /fault-groups/{group_id}`, `POST /fault-groups/{group_id}/split`. New permission `fault.link` (field roles and dispatch); reads follow fault visibility.
  - **Every fault in a group has `hazard_flag.group_id`, the primary too.** Setting it doesn't bump the fault's version. A group made or joined by a person is `confirmed`. `auto` is in the schema for T7.22, but nothing makes one yet: the system only suggests.
  - **Merging:** when one fault is in a group, the other joins it. Otherwise the earlier-filed fault is the primary, unless only the later one can be (e.g. the earlier one is verified). Two faults in different groups are refused (409 `different_groups`), and so is a fault that leads a group with members (409 `group_primary`). A link made by hand is confirmed at once.
  - **`POST /hazard-flags/{fid}/transitions` with `to: duplicate` now does the same:** it records a confirmed link and joins the group, and `duplicate_of` becomes the group's primary.
  - **Split** puts each member back to the status before its duplicate move, as a revision, and rejects its duplicate links so they aren't suggested again. A group left with no members is dissolved (`dissolved_at`), never deleted.
  - **Rejecting** a confirmed related link undoes it. A confirmed duplicate link is undone by splitting (409 `link_merged`). A rejected link can still be confirmed later.
  - **Evidence packs** add the faults grouped with the work order's (`faults/`) and `groups/<grp>.json` with the links. KPIs and summaries already leave out `duplicate` faults, so a group counts once.
  - **Feed:** `link_suggested` ("Possible duplicate: wire down fault 25 ft from a wire down fault"), with refs `flag_id` (the newer), `other_flag_id` and `link_id`.

### T7.22 Link suggestion job — M
`fv:link` runs after extract and suggests candidates in stages:

1. **Spatial:** the same org, open or recent faults, within D metres (projected) and Δt. Use PostGIS `ST_DWithin` on projected geometry, or `ST_ClusterDBSCAN` partitioned by time window ([docs](https://postgis.net/docs/manual-dev/ST_ClusterDBSCAN.html)).
2. **Score:** same hazard type, same asset id or circuit, and `related_mentions` overlap (T7.27). When T7.25 has landed, add embedding cosine similarity of the summaries. Use pgvector 0.8 iterative HNSW scans, so filtered queries don't come back short.
3. **Split candidate groups** with modularity graph clustering. On civic reports this beat ST-DBSCAN (F 0.648 vs 0.599; [Budde 2014](https://www.teco.edu/~budde/publications/KDDUrbcompWorkshop2014.pdf)).
4. Score ≥ a threshold gives a suggested link with `reasons`. Start with D = 100 m, Δt = 72 h for duplicates, and wider for related. **Tune them on the T7.2 duplicate pairs**: the published 60 m / 20 days came from 311 data, not grid faults.

Each suggestion also becomes a feed item.

- **Done 2026-12-23** (commits 441ea26…7aaebbd), in `linking.py`. Tests: api `test_linking` 7. Two of them score the T7.2 pairs, once with the fields the eval expects and once with the fields the rules extract; all 10 pairs come out as labelled under both. The pairs carry no places, so each is scored as if 40 m and 2 h apart. All synthetic. Where the build differs from the text above:
  - **Triggers:** every fault filed (`faults.file_flag`), the fast path's fault once it is classified, and a re-extracted report's fault. It runs on the `geo` queue, not after the `extract` job itself, because a report only has a fault to link once one is filed. T7.20's at-once nearest-duplicate check still runs too.
  - **Spatial:** `ST_DWithin` on `geography` (metres, GiST index), not projected geometry; DBSCAN was not used. Candidates are open faults, plus remediated or verified ones changed within the related window. At most 25, nearest first.
  - **Windows and thresholds:** duplicate 100 m / 72 h, score ≥ 0.6; related 500 m / 7 days, score ≥ 0.5. A duplicate needs both faults open and the same hazard type (or one unclassified). Two different stated asset ids count −0.3 against it. A related link needs a shared asset, a shared circuit, or a mention of the other's asset or circuit. Being near with the same type is not enough, because the eval's unrelated pairs are exactly that. These are constants, not org settings.
  - **`related_mentions`** is read from the report's fields once T7.27 extracts it; until then it is always empty. **Embeddings** (T7.25) now add a small similarity bonus.
  - **Clustering:** Louvain's local-moving phase (one level) over the new fault and its candidates, with pairwise scores as weights. Only candidates in the new fault's community are suggested. No `auto` groups are made.
  - **One kind per pair:** a pair with any link already is skipped. A hand-filed fault gets related suggestions only, since the person filing it already passed or overrode the duplicate check.
  - **At most 5** suggestions a run.

### T7.23 Spatial trends: hotspots and density — M
- `GET /analysis/hotspots?from&to&storm&hazard&cell_m=500`:
  1. count faults per square cell in the org's projected CRS (or per feeder segment when assets have circuits);
  2. run PySAL `esda.G_Local(star=True)` with permutation p-values;
  3. return the cells with z, p and class hot/cold/ns ([PySAL](https://pysal.org/esda/stable/user-guide/local_getisord.html)).
- `GET /analysis/density`: kernel-density grid, served as a tile layer `fault_density`.
- Dependencies: `esda` and `libpysal` (numpy/scipy). Pin them, and update the SBOM and the egress check.
- Results are cached per (filter hash, data version), because analysis runs are slow-ish.
- **Done 2026-12-23** (commits c09ac98…2c7c60e), in `analysis.py`. Tests: api `test_analysis` 9. One compares the Gi* z-scores with `esda.G_Local` (they are identical), and its p-values on tie-free data (within 0.05 where p < 0.2). Others plant a cluster in an org of its own and check the hot cells, the filters, the 422 limit, roles, that the kernel density sums to the number of faults, and the tile layer. All synthetic. Where the build differs from the text above:
  - **No PySAL at run time.** Gi* (queen contiguity with the cell itself, binary weights) and the permutation test are written in numpy. esda and libpysal are dev dependencies used only by the check, so the image doesn't gain pandas, scipy and scikit-learn. numpy was already in the image; it is now a direct dependency, which the SBOM picks up from `uv.lock`. Egress is unchanged.
  - **p-values** count the draws at least as extreme *in z's direction*. esda folds the count of draws at least as high instead. Where most cells are empty, esda's way makes a lone fault, tied with every draw, come out p = 0.001 and "hot". On data without ties the two agree.
  - **CRS:** the UTM zone of the faults' centre, named in the response (`crs`). The org has no projected CRS setting. Per-feeder-segment counting is not built.
  - **Grid:** the faults' extent plus one ring of empty cells, at most 20 000 cells (422 `too_many_cells`); `cell_m` 50–5000. Cells that have no fault and are `ns` are left out of the FeatureCollection.
  - **Filters:** `from`, `to`, `storm`, `hazard`. The window is the last 30 days by the database clock when none is given (`filters.days`). Cancelled faults and faults marked duplicate are left out.
  - **Density:** `GET /analysis/density` returns a GeoJSON grid (quartic kernel, `bandwidth_m` defaults to 3 cells, faults per km²). The `fault_density` tile layer shows the same for the map's fault set (open and remediated, without filters) on a 32 × 32 grid per tile, from zoom 6.
  - **Cache:** in the process, LRU 128, keyed by org, the filters as given, and a digest of the visible faults' ids and versions. Restricted users therefore never share an entry.
  - **Permission:** new `analysis.read` for the console roles (dispatchers, supervisors, admins, auditors).

### T7.24 Timeline aggregation — S
`GET /analysis/timeline?bucket=15m|1h|1d&filters…` returns counts by type and severity, for the brush-the-map histogram that FUR §8 had excluded.

- **Done 2026-12-23**, in `analysis.py` with T7.23's filters and permission. Tests: one case in `test_analysis`. Where the build differs from the text above:
  - Buckets start on the quarter hour, the hour, or midnight **UTC** (`date_bin` from 2000-01-01). There is no org time zone yet, so a "day" is a UTC day.
  - Every bucket in the window is listed, empty ones too, so the histogram has no gaps. There are at most 2000 buckets (422 `too_many_buckets`): the default 30 days at `15m` is too many.
  - A bucket's ends are `from` and `to`, not start and end, because the contract's capture-word rule refuses `start`.
  - Not cached: it is one grouped query.

---

## 7. Wave 5: AI depth (GAP §2.9, §2.10)

### T7.25 Embeddings and pgvector — M
- **DB image.** `postgis/postgis:18-3.7` has no pgvector. Build `fieldvoice/db` FROM it plus `postgresql-18-pgvector` (≥ 0.8). Pin the digest, and cover it in the SBOM and the release manifest. Update the test DB image the same way.
- **Migration 0042:**
  - `CREATE EXTENSION vector`, in `sql/bootstrap.sql`, since fv_owner can't create it;
  - `app.text_embedding`: owner_kind (`report`|`guide_chunk`), owner_id, model, dim, vec vector(1024);
  - an HNSW index.
- **Model:** Qwen3-Embedding-0.6B (Apache-2.0, ungated; 1024-dim, MRL; MMTEB 64.33 vs bge-m3 59.56; [paper](https://arxiv.org/abs/2506.05176v3)). Serve it with a llama-server `--embedding` instance. Moving to the 4B model is a config change; it needs a re-embed job.
- **Job:** `fv:embed` on report extract and on guide index.
- **Done 2026-12-23** (commits f7aa2e6…298c82b). Tests: api `test_embed` 8 (a hash embedder stands in for the model; one case runs `LlamaEmbedder` against a fake HTTP server), `test_linking` +2, `test_deploy` +1, `test_rls` seeds a vector; birdseye `test_ai` +2 and `test_cli` for the upgrade order. Measured on the Mac with the real model (`fieldvoice-embed-eval`, `evals/embed/result.json`, synthetic cases): 12.4 ms p50 a report; unrelated pairs of the 78 cases sit at cosine p50 0.50, p90 0.61, p99 0.81; the planted duplicate pairs 0.69–0.78, related pairs 0.79–0.88, unrelated look-alikes 0.69–0.77. Where the build differs from the text above:
  - **pgvector 1.0.0** (`postgresql-18-pgvector=1.0.0-1.pgdg13+1`, from the PGDG repository already in the PostGIS image), not 0.8. `deploy/db.Dockerfile` builds `fieldvoice/db`; the appliance bundle saves it like the other images, so the release manifest and SBOM carry its id. The PostGIS base is pinned by digest.
  - **Tests and CI** build the image themselves (conftest, tag `fieldvoice/db:test-<hash of the Dockerfile>`); CI's Postgres service container is gone.
  - **Upgrades:** `birdseye upgrade` starts the new db image and runs `CREATE EXTENSION IF NOT EXISTS vector` as the superuser after the snapshot and before migrating. Migration 0045 (the numbers shifted) stops with an instructive error if the extension is missing.
  - **Table:** `app.text_embedding` keyed by (org, owner_kind, owner_id, model), so two models' vectors can sit side by side during a switch. `dim` is fixed at 1024: a larger model's vectors are cut to 1024 and renormalised (MRL). It also stores the source text's sha256, so an unchanged report isn't embedded again.
  - **What is embedded:** the report's title and summary (the summary alone when it already starts with the title). Edits that change neither (an asset id, say) don't re-embed. Placeholder and withdrawn reports have none. `guide_chunk` is in the schema but its text arrives with T7.26.
  - **Job:** `fv:embed` on the `extract` queue, enqueued when a report is filed and when an edit changes its text (keyed, so repeats collapse). It retries for about an hour while the model is down; with no `FV_EMBED_URL` it does nothing. A new vector re-runs linking for the report's fault. `fieldvoice-admin reembed [SLUG] [--prune]` queues `fv:reembed` per org (the admin role can't read reports under RLS) after a model change.
  - **Use:** linking only so far (T7.22 note below). Similarity separates topics but not a duplicate from a near neighbour, so it adds at most 0.1 to a score (from cosine 0.6, full at 0.9) and the reason "similar descriptions" from 0.75.
  - **Serving:** `embed` in both compose files (profile `ai`, the `ai` image, internal network, `--offline`); on a Mac, `birdseye ai install` adds a second launchd job (`com.birdseye.llama-embed`, 127.0.0.1:18095) when the models artefact has `embed/…`. MODEL-NOTICES lists it.

### T7.26 Protocol retrieval (RAG) — L
- **Indexing.** `guides.py` uploads are indexed by `fv:index_guide`:
  1. extract text (PDF via pypdf, which must be added; Markdown as is);
  2. chunk it by heading, ~400 tokens with overlap;
  3. store `guide_chunk(guide_id, version, section_path, text, char_start, char_end)`;
  4. embed it.

  A new guide version re-indexes; old chunks stay for old reports.
- **Retrieval in `fv:extract`.** Query = summary + hazard + asset type. Take the top-k chunks (k = 8); optionally rerank with Qwen3-Reranker-0.6B. Pass them to the LLM with ids.
- **Grounding.** The model must cite inline as literal quotes tagged with a chunk id. The server **checks that each quote is an exact substring** of its chunk and drops any that aren't ([Pleias-RAG](https://arxiv.org/pdf/2504.18225)).
  - Output: `protocol_refs[{guide_id, version, section, quote, char_start, char_end}]`.
  - It feeds the report, the feed and the phone read-back ("Procedure 4.2 says: …").
- **Also:** `POST /protocols/ask {question}` answers the spoken questions that are already Reports per the glossary, with the same grounding.
- **Eval:** protocol cases in `evals/extract` check retrieval recall@k and the quote-validity rate (must be 100% after the check).
- **Done 2026-12-23** (commits 3d3bac1…d659816), in `protocols.py`, migration 0046. Tests: api `test_protocols` 12 (the chunker on Markdown, numbered plain text and a hand-made PDF; `locate`/`check`; `LlmCiter` against a fake server; both jobs, the refs endpoint, the report detail and `ask` with fake models, including work-function visibility), `test_protocol_eval` 2, `test_deploy` +1, `test_rls` seeds both tables. Measured on the Mac (`fieldvoice-protocol-eval`, `evals/protocols/`, synthetic): retrieval hit@1 0.93, hit@3 1.0; all 36 model quotes kept and literal; 13/15 reports and 13/13 questions got a quote from the right section; 4/4 out-of-scope questions refused; 14 ms retrieval, 1.1 s p50 quoting. Where the build differs from the text above:
  - **Refs live in `app.report_protocol`**, not in the versioned report body: they change when guides change, which isn't an edit by anyone. `GET /reports/{rid}` carries them as `protocols`; the phone reads `GET /reports/{rid}/protocols`. Shape `{guide_id, guide_title, version, section, quote, offset, length, chunk_id}`: `offset`/`length` rather than `char_start`/`char_end`, because OpenAPI property names can't contain capture words.
  - **Their own job, not inside `fv:extract`:** `fv:protocols` (queue `extract`) runs when a report is filed and when its title, summary, hazard or asset type change, and skips when the query and models are as last time. Extraction isn't slowed and a guide upload doesn't touch extraction.
  - **Whitespace-tolerant check:** a quote is kept when it is in its chunk exactly or with only whitespace differing (PDF text breaks lines mid-sentence), and what is stored is always the chunk's own characters, so every stored quote is still a literal substring of the guide. Shorter than 12 characters: dropped.
  - **No reranker** (k = 8 straight from pgvector; the eval's hit@3 is already 1.0) and **no OCR** (a scanned PDF gets an index note saying so). Chunks leave the heading line out; it's in the section path, which is embedded with the text.
  - **Not yet:** refs in the feed, the phone's read-back screen, spoken questions routed to `ask`, and re-looking-up reports filed before a guide was indexed. The api now joins the internal `ai` network with `FV_LLM_URL`/`FV_EMBED_URL`; without the ai profile `ask` answers 503.
  - The eval lives in `evals/protocols`, not `evals/extract`: its input is guides and questions, not transcripts.

### T7.27 Wider extraction schema — M
Add to `FIELDS_SCHEMA`, keeping the llama.cpp subset (T7.3). Each field feeds a feature:

| Field | Feeds |
|---|---|
| `dispatcher_headline` ≤ 80 chars | feed |
| `location_phrases[]` + `location_confidence` enum | clouds (T7.29) |
| `road_access` enum clear/blocked/flooded/unknown | recommendations, notify |
| `crew_type_needed` enum | candidates |
| `equipment_needed[]` | materials and candidates |
| `related_mentions[]` (asset ids, circuits, "the one I reported earlier") | linking |
| `notes_for_others` ≤ 200 | notify drafts |
| `protocol_refs` | from T7.26 |
| `photo_refs[]` (which photos the speaker mentioned) | report page |

- Update `schemas/review-bundle.schema.json`, `build_bundle`, the phone review display (core-model + ReviewScreen) and the eval labels.
- `merge()` rules: severity is never lowered; rule-found ids are never dropped.
- **Done 2026-12-23** (commits f1893ee…e3e36b8), in `pipeline/extract.py`, `jobs.build_bundle`, `feed.py`, review-bundle `$defs/fields`, core-model `ReportDetails` and `ReviewScreen`. Tests: api `test_extract` +25 (rules, `_wide`, the schema's limits, `ground`, `merge`, the bundle's slots), `test_extract_eval` +1 and a gate case, `test_feed` +1 (the headline), `test_schema_subset` cases; phone `ReportDetailsTest` 3, `ReviewScreenTest` +2; a shared fixture `hazard-wide`. Measured on the Mac (Qwen3-VL-30B-A3B Q4_K_M, synthetic): on the 21 cases labelling the wider fields road 100%, crew 90.5%, places 71.4%, equipment 90.5%, a tie to an earlier report 100%, photos 100%; the older fields on 90 cases all-fields-exact 41.1%, no severity below the rules'. Where the build differs from the text above:
  - **All the wider fields live under `body.fields`.** The feed read `dispatcher_headline` at the body's top level, where nothing wrote it; it reads `fields.dispatcher_headline` now.
  - **`protocol_refs` are not in the extraction schema:** they come from T7.26's `report_protocol`, looked up after filing.
  - **`photo_refs` are numbers, not photo ids:** "the second photo" is 2, counting the session's photos in the order taken. Photos may upload after extraction runs; the report page matches the number to the photo by `taken_at`.
  - **The rules fill some too:** road words, equipment named, "the one I called in" and photos by number; an `unknown` road from the model never overwrites a heard one, and the model's lists add to the rules', never drop from them.
  - **Grounding, as for ids:** a place, a tie to an earlier report or a photo number never said is dropped, and so is a place that is only an id. A headline or a note with a number the words can't spell is dropped and the feed's template stands: the first eval run had the prompt's example id and gate code turn up in reports that said neither. The headline and note lines lost their examples; the asset id examples stay (without them asset id fell from 86.7% to 77.8%).
  - **Cost:** on the 78 older cases the longer prompt loses three hazards (smoke from a cutout read as arcing twice, two blown transformers as an outage) against gains in severity, asset id and customers out. p50 2.1 s (was 1.7 s).
  - **The phone** shows the headline under the title and the photos named in their own section; road, crew, equipment and the note for the crew come as server slots in the fields list. Not yet: the location cloud from `location_phrases` (T7.29) and the report page's photo matching (dashboard, the user's).

### T7.28 Photo captions — M (optional, per org setting `photo_captions`)
- `fv:caption` per photo: a VL model through llama-server `--mmproj` (Qwen3-VL-30B-A3B if T7.4 chose it). It produces a short caption plus tags (equipment visible, damage type).
- Captions are marked *machine-made*. They are shown in the report and feed, and are searchable. They never change severity.
- Photos are decrypted in memory only, following the `sealed.py` pattern.
- Skip this ticket if T7.4 shows the memory budget can't hold it.
- **Done (2026-12-23).** `captions.py` (the `fv:caption` job, in the extract queue), migration 0047
  `app.photo_caption`, `GET /photos/search`, `Photo.caption`, the `photo_captioned` feed item, birdseye and compose
  `--mmproj`, `fieldvoice-caption-eval` with `evals/captions/` (14 Commons photos). Deviations and findings:
  - **Budget:** it fits. The projector adds 1.1 GB (19.4 → 20.5 GB resident for the same 30B server), with
    about 3 s per photo (p95 3.3 s). It runs on the same model and server as extraction. `FV_LLM_MMPROJ=` (empty)
    runs a text-only model; the job then logs that images are refused and leaves the photo uncaptioned. It does
    not retry.
  - **Captions have their own table, not columns on `app.photo`.** There is one row per photo, keyed by
    photo, with the model's name. A photo is captioned again only if the model changes.
  - **Feed:** one `photo_captioned` item per caption, severity `info`. "Shown in the report" means
    `Photo.caption` on the photo endpoints and the report view.
  - **Search is Postgres full-text** over the caption and its tags (`websearch_to_tsquery`), not embeddings.
    The tags are a closed list and the captions are short. It honours the same fault and session visibility
    as `GET /photos`.
  - **Retention deletes captions with the photo's file,** and their feed items too. A caption describes a
    photo that is gone.
  - **No backfill:** turning `photo_captions` on later captions only photos stored after that.
  - **Drawing layers aren't captioned.**
  - **Eval:** 10/10 damaged photos hit, 3/4 clean photos kept clean, 5 false damage tags, equipment recall
    0.83 and precision 0.89. The prompt was tuned twice on the same 14 photos, so these numbers are optimistic.
    The first prompt's tags contradicted its own captions ("flooded road" tagged `none_visible`); each damage
    tag's meaning is now spelled out. Known misses: `vegetation_contact` on an undamaged pole in brush,
    `tree_on_line` for felled trees near a line, and a `transformer` named where there is none.
  - **The phone** shows nothing new. It only reads the upload's answer, where the caption is always still
    null, and it ignores unknown keys.

### T7.29 Location clouds — M
- The resolver already returns `verdict` pin/cloud/unresolved and `radius68_m`/`radius95_m` (`report_store.py:114-123`). Extend it to return **geometry**:
  - a 68% and 95% polygon, as an ellipse elongated along the trail heading over the last N seconds;
  - when `location_phrases` say "two spans behind me" or similar, shift and stretch the polygon along the trail (the geo engine from research 05, FL:115-117).
- New tile layer `report_clouds` holding both rings, with the probability per ring as a property, so the frontend can draw a gradient.
- **Not verified:** cartography guidance on how best to draw these. The frontend should test a two-ring gradient against a single halo with dispatchers.
- **Done 2026-12-23** (commits bc5795d…1a6b1d7): `clouds.py` (the parser of spoken distances and the regions), used by `report_store.create_placeholder`, the fast path's late placing and `fv:extract`/`fv:reextract`; migration 0048 (`app.report.cloud68`/`cloud95`, GIST on the 95 %); the `report_clouds` tile layer; `basis` in the review bundle's `location`; the phone draws the regions. Tests: api `test_clouds` 48 (the parser; Monte Carlo that the 68 % and 95 % regions hold 68 ± 1.5 % and 95 ± 1 % of the model's own probability, rings included; "a mile back" follows the trail round a corner; every verdict matches the schema), `test_tiles` +1 (valid polygons, two features per report in 95-then-68 order, RLS, the 7-day window, withdrawn reports, a broken region never fails the write); phone `GeometryViewTest` +1. Where the build differs from the text above:
  - **Not an ellipse: a band along the trail.** Moving, the region is the highest-density region of a distance along the trail (the fix's error, the 8 s between speaking and the fix, and the spoken distance's log-normal spread) times a sideways spread (15 m on foot, 30 m in a vehicle), so it bends with the road. Standing still it is the fix's circle; a distance with no direction ("200 feet from me"), or any distance while standing, is a ring (a Rice density mixed over the distance), a disc when the ring would close.
  - **The parser** reads digits or words ("two spans", "a few hundred yards", "half a mile", "a quarter mile"), units (span/pole 45 m, block 100 m, feet, yards, metres, km, miles) and "behind/back/ago" or "ahead/up the road". Hedges ("about", "or so") and vague amounts widen the spread. A landmark ("past the substation") is not parsed: no geocoding, so it gives no offset.
  - **No OSRM map matching.** "Behind" walks back along the phone's own trail (≤ 30 min of it), straight on past its end, and says so in `basis.degraded` and the explanation; "ahead" goes straight along the heading, since there is no road graph.
  - **The 95 % radius is 1.62 × the 68 % for a fix**, not 2 ×: K95/K68 for a 2-D normal. A pin needs a 95 % radius ≤ 40.6 m (25 m at 68 %), as before.
  - **Faults file at the most likely point** of a cloud (the region's peak, not its centroid), and re-extraction re-resolves the location unless the scouter set it by hand.
  - **The tile layer** shows reports from the last 7 days that aren't withdrawn, any role (a field worker sees their own, RLS), from zoom 6; a pin moved by hand has no regions, and a report whose 95 % region doesn't parse is left out. Pins have rings too, small ones: filter on `verdict` to draw only clouds.
  - **The phone** fills the 95 % then the 68 % region flat with a soft edge, holes left open; circles remain for pins and for clouds without regions.
  - **Still not verified:** the cartography above. The distances behind "span" and "block" are typical US values, not measured on the pilot utility's lines.

---

## 8. Wave 6: layers and data (GAP §2.1)

### T7.30 Reports layer — S
Tile layer `reports`: submitted reports with verification state, severity and group membership. It sits alongside the existing `faults` layer.
- **Done 2026-12-23** (commit 40a09d3) in `tiles.py`, with `test_tiles` +1 and the OpenAPI layer enums. Each feature is a report at its pin or cloud's most likely point (`report.geom`), with `review_state`, `verification`, severity, type, `urgent`, `placeholder`, `verdict`, `fault_id`/`fault_status` and `group_id`/`group_primary`. Where the build differs from the text above:
  - **"Submitted" means not withdrawn, from the last 7 days.** Urgent placeholders are included (`placeholder: true`): they matter most before the words arrive. A report with no point yet (unresolved) can't be drawn and is left out.
  - **Verification uses the API's names** (`verification.status_of`): `not_required`, `awaiting`, `pending_after` (urgent, checked afterwards), `timed_out`, `verified`.
  - **Groups belong to faults** (T7.21), so a report's group is the live group of the fault it filed; a dissolved group shows none. Absent values are left out of the feature, as MVT has no null.
  - Any role may read it (`report.read`); RLS keeps field workers to their own reports and territory-restricted users to their territories.

### T7.31 Aerial imagery — M
- `birdseye imagery import <GeoTIFF/COG dir>` builds a raster PMTiles file (GDAL + `pmtiles convert`) for the territory bbox. It is served at `/imagery.pmtiles` with an attribution entry in `/layers`.
- **Optional online fetch:** `birdseye imagery fetch --bbox`, from the USGS National Map `USGSImageryOnly` service (mostly NAIP), or from NAIP COGs on Microsoft Planetary Computer with an anonymous SAS token.
- **Not verified:** the USGS terms of use, key requirement and bulk-download policy. **Read their terms before enabling `fetch`.** File import is always available.
- **Don't** use the AWS NAIP bucket: it is Requester Pays, so it needs an AWS account.
- This also covers **X15** (before/after imagery): keep each import as a dated layer and offer a swipe between dates.
- **Done 2026-12-23** (commits 5df41b3, 22bf10d, b5e18fc, d918554, b7b271c, 2efa842, 80825b0, 6a761c0) in `packages/birdseye/src/birdseye/imagery.py` (+ `birdseye imagery import|fetch|list|remove`, a preflight line) and the api's `imagery.py`, with tests on both sides. Each import or fetch is its own dated layer under `/srv/birdseye/imagery/img-<stamp>/` (`imagery.pmtiles` + `meta.json`: capture dates, attribution, sources with sha256, build time), mounted read-only into the api. Where the build differs from the text above:
  - **Served as dated layers:** `GET /imagery` (newest capture first), `/imagery.pmtiles` (the newest) and `/imagery/{id}.pmtiles` (Range, `layer.read`); each layer is in `/layers` (group `imagery`, kind `raster`, with `attribution`, `captured`, bounds and zooms). The **X15 swipe** is two of these layers side by side: drawing it is the console's (the user's frontend).
  - **The build:** each file becomes an RGB VRT (one band repeated as grey); the files of each coordinate system are mosaicked and warped to Web Mercator with alpha, as `gdalwarp -of VRT` reads only its first source and a state's NAIP spans UTM zones; the warped mosaics join in one VRT that composites by alpha; then MBTiles with **WebP** tiles (they keep the alpha at the edges; JPEG can't), `gdaladdo` overviews and `pmtiles convert`. All in the bundle's GDAL 3.10.3 and go-pmtiles 1.28.0 images, `--network none`; the release bundle now carries both. 8-bit imagery only; the capture date comes from NAIP-style names or `--date`; `--attribution` is required.
  - **Slow on big areas:** measured about 0.7 Mpx a second (a 12 km square at 0.6 m: 593 s), and empty space between zones costs almost as much as imagery. A county is hours, a state days: crop with `--bbox`, cap with `--max-zoom 17`, or import a county at a time. Synthetic imagery only; real NAIP is untested.
  - **`fetch` checked:** the USGS National Map says its services and data are public domain with no restrictions and asks for credit; the service allows tile export (at most 100 000 tiles). Its imagery cache stops at **zoom 16** (about 2 m a pixel), so `fetch` caps there; `import` from source files is sharper. **Not for Alaska** (licensed imagery there). No rate limit is published: four requests at a time with backoff, resumable. The request names the box and nothing else, but that box does tell USGS the territory.
  - **Planetary Computer is not implemented:** its NAIP collection is listed with licence "proprietary" and its terms were not confirmed, so it fails D4 until they are.

### T7.32 Weather pull — M
- `fv:weather_pull`, every 5 min when the org setting `weather_pull` is on:
  - NWS `/alerts/active?area=` and the latest observations for configured stations;
  - IEM Local Storm Reports for the territory.

  Both are free and need no key; NWS needs a User-Agent and is rate-limited ([weather.gov](https://www.weather.gov/documentation/services-web-API)). The User-Agent is generic ("Rscribe appliance") with **no customer details**.
- Write into the existing weather tables (migration 0031) as new versions. **Archive** them, since NWS keeps only 7 days.
- New alerts become feed items.
- **When the pull fails:** keep serving the last copy. `/layers` reports `as_of`, the console shows "weather as of …", and manual upload (`layers.py:129`) still works.
- Egress baseline entries: `api.weather.gov` and `mesonet.agron.iastate.edu`.
- **Done 2026-12-23** (commits b09d50a, c202b38, ab01208, 4cbcf34, e2b6a6d) in `weatherpull.py` with migration 0049 and `test_weatherpull` (5 tests). Three pulls (`nws_alerts`, `nws_observations`, `iem_lsr`) each write a `weather_layer` version (kinds `nws_alert`, `observation`, `storm_report`); unchanged content (an order-independent sha256) writes nothing, a change retires the old version and inserts a new one, so every version stays in the table as the archive. Where the build differs from the text above:
  - **Areas and stations are set with `PUT /weather-pull`** (supervisor/admin, `weather.import`, audited as `weather.pull_configured`): up to 20 two-letter areas and 50 station ids. The org setting `weather_pull` (off by default) is only the on/off switch. `GET /weather-pull` shows the setting, the configuration, the hosts it talks to, and each pull's status (last try, last success, error).
  - **Pulled layers have no author** (`created_by` null, a check keeps either an author or a pull) and carry `pull` in `/layers`.
  - **Zone alerts:** most NWS alerts name forecast zones, not a polygon. Zone shapes are cached per org (`app.nws_zone`, RLS like every table), at most 40 fetched per pull; an alert whose zones aren't cached yet is left out of that version and appears on the next pull. A state's first pull can take a few cycles to fill in.
  - **IEM storm reports** are asked by state (`states=…&hours=24`), not by the territory's shape; the console clips them.
  - **Feed items only for new NWS alerts** (`weather_alert`, by NWS id). Storm reports and observations don't go to the feed: they are frequent and aren't warnings.
  - **When a pull fails** its status records the error and keeps the last success time; the last version stays current and its `issued_at` is the `as_of`. Manual upload still works.
  - **IPv4 first:** IEM's IPv6 address hung from this network while IPv4 answered in 0.2 s, so connections try IPv4 addresses before IPv6.
  - **Checked live** against NWS (Kansas alerts, zones, KICT observation) and IEM (221 Kansas and Missouri storm reports parse and validate). What leaves the appliance: area codes, station ids and zone ids, with the generic User-Agent. The worker needs outbound HTTPS to those two hosts; the egress baseline lists them, and the egress lab (T8.14) still has to prove nothing else goes out.

### T7.33 Public customer and outage-history data — M
- **Importers,** through `dataimport.py`, from the free bulk files only (the EIA *API* needs a key):
  - EIA-861 bulk (utility customer totals);
  - Census block population/housing (TIGER + decennial);
  - EAGLE-I county outage history (ORNL DOI 10.13139/ORNLNCCS/1975203).
- **Layers:** `public_customer_estimate`, clearly labelled as public estimates and kept separate from the utility's CIS `customer_counts`; and `outage_history`.
- Yearly data, refreshed by fetch or file import.
- **Done 2026-12-23** (commits 5b504c4, 64aefba, 017ebf7, 82190c0, 430e00f, b1a97e7) in `publicdata.py` with migration 0050 (`public_county`, `public_block`, `eia_utility`, `eia_service_county`, `outage_history`, RLS like every table) and `test_publicdata` (6 tests). Five import kinds: `census_counties`, `census_blocks`, `eia861`, `eaglei_outages`, `eaglei_customers`. Where the build differs from the text above:
  - **Counties first.** Blocks, modelled customers and outage history are kept only for counties already loaded; the rest is counted (`county_not_loaded`) and reported, not stored. Empty blocks (no housing, no people) are skipped.
  - **The estimate:** below zoom 10 the layer shows counties, from zoom 10 the 2020 blocks. A block's estimate is its housing units scaled by the county's EAGLE-I modelled customer count over the county's housing units, where that count is loaded; otherwise it is the housing units. Every feature carries `basis` and `public_estimate: true`.
  - **EIA-861 comes from the annual bulk zip** (Sales_Ult_Cust, Service_Territory and Short_Form). Short-form utilities report only a total and are kept as part `S`, without them Kansas has 27 utilities instead of 155. A utility working in several balancing authorities has one Sales row per authority; they are added up. Service-territory counties are matched to loaded counties by state and name. A year's import replaces that year.
  - **EIA refuses custom User-Agents** (403 from its CDN), so the fetch sends Python's default one; Census gets `rscribe`. What leaves the appliance: the states asked for (in the file names) and nothing about the customer.
  - **EAGLE-I is file import only.** ORNL publishes it through Globus, which needs a sign-in, so there is no fetch. Its yearly outage CSV is over 1 GB: load it with `admin public-data-import`, or upload it as `.csv.gz`. The column names follow the data paper (`fips_code`, `customers_out` or `sum`, `run_start_time`) and are not yet checked against a real file; a different header is refused with the columns it wanted. Outage hours count 15-minute runs.
  - **`GET /public-data`** (`layer.read`) summarises what is loaded and the EIA utilities serving the loaded counties (customers on the wires: parts A, C and S). Callers with `customer_count.read` also get the org's CIS total beside it, as a comparison only; the two are never mixed.
  - **Per org**, like every table, so two orgs on one appliance each import their own copy.
  - **No full loads** for public kinds: every import upserts, and EIA replaces its year.
  - **Statistics:** right after a bulk load the planner thought the tables were empty and the summary took 70 s. Loaders now ANALYZE what they wrote when the role may (the CLI), and the summary's grouping is materialised. Checked with the real Kansas files: 105 counties in 2 s, 117,503 non-empty blocks (of 172,529) in 27 s, EIA-861 2025 in 2 s with 0 rejects; summary 0.2 s; estimate tiles 0.02–0.11 s (3,174 blocks, 152 KB at z10).
  - **The fetch** (`admin public-data-fetch SLUG --states KS,MO`) takes the newest `tl_YYYY_us_county.zip` of the last five years, `TIGER2020/TABBLOCK20` for each state and the newest `f861YYYY.zip` (current, then archive). The egress baseline lists both hosts; the egress lab (T8.14) is still pending.

### T7.34 GPX export — S
Add `gpx` to `geoformats.py` and `exports.py` for trails and reports (the T6.27 leftover).
- **Done 2026-12-23** (commits 43559de, 7e2a46a, 8c4acda, 7dc7531, f796b11, 95e127d, 27d2f6d) with `test_gpx` (5 tests) and GPX golden files in `test_exports`. Every file shape it writes was checked once by hand against topografix's GPX 1.1 XSD (no validator ships with the api, so the tests check structure). Where the build differs from the text above:
  - **GPX for every export layer.** A point is a waypoint, a line a track, a polygon a track of its closed rings (`<type>polygon</type>`), since GPX has no polygons. Values are in each `desc` (a GPS shows them) and again as `rs:field` extensions (namespace `https://rscribe.invalid/gpx/1`, a name only). Rows with no geometry are left out of GPX.
  - **A new `reports` export layer** (and OGC collection): the report pins, withdrawn ones left out, field workers their own (RLS), the author's name with `user.read`.
  - **`GET /exports/trails`** for device trails. Trails show where people were, so: a new action `trail.export` for oversight roles only; a `from`/`to` window of at most 7 days, required; refused (403) to a user limited to some territories, since trails aren't kept by territory. GPX gives one track per device, a new segment after 5 minutes without a fix or a phone restart; the other formats one point per fix. Audited. What a trail holds still depends on `shift_trail_upload` (SEC-29).
  - **`GET /reports/{rid}/gpx`**: one report for a GPS, with its pin, its photos with fixes as waypoints, and `getReport`'s trail window as a track. Whoever may read the report may have it; audited as `report.gpx`.
  - **Found on the way:** the repo-wide `*.csv`/`*.kml`/`*.gpx` ignore rules had kept test_exports' CSV and KML golden files out of git, so the test failed on a fresh checkout; the fixtures folder is now excepted. test_api's read-slot list lacked T7.32's and T7.33's operations, and a weather-pull assertion read another org's zone in a full run; both fixed.

---

## 9. Wave 7: console enablers and docs

### T7.35 Console backend gaps B1–B4 — M (start early)
These come from FUR §9.

- **B1:** Keycloak public client `fieldvoice-web` (PKCE S256, DPoP). `POST/GET/DELETE /web-keys` for browser WebCrypto keys, for oversight roles only. Needs a fresh sign-in, a per-user limit, and an audit entry for every registration.
- **B2:** `GET /me`.
- **B3:**
  - Caddy serves `/console/*` from `deploy/appliance/console/` with the CSP in FUR §1.2; `/` redirects to `/console/`;
  - `birdseye-release` takes the built console as input;
  - the egress check scans it.
- **B4:** `break_glass` dashboard stream type.
- **B5** still needs the user's choice.
- Add a **dispatcher** role (between field_worker and supervisor) carrying `message.send`, `recommend.read`, `roster.read` and `feed.read`. This also settles T6.4's open `crew_lead`/`ops_analyst` question if the user agrees.
- **Done 2026-12-23** (commits 997a5ae…6acc4bc; the Done note was added with T7.36). Tests: `test_webkeys`, `test_me`, the dispatcher rows in `test_access`, and break-glass stream tests in `test_breakglass`; a test keeps realm strings within 255 characters. Where the build differs from the text above:
  - **Web keys are for the four console roles** (dispatcher, supervisor, admin, auditor), held for real, not through break-glass (403 `web_key_role`); at most 5 live keys per user (409 `too_many_keys`); a phone's key can't be registered (409 `key_is_a_device`). Revoking a key ends its open streams (`reason: web_key_revoked`).
  - **B3:** `FV_CONSOLE_DIR` points Caddy at a local build for development; `birdseye-release build --console DIR` refuses a console that names an outside host. Caddy also sends Permissions-Policy and COOP.
  - **B4** sends `break_glass` events on request, decision and revocation, high while a request waits.
  - **The dispatcher** is a realm role and a break-glass grant may give it. Its permissions are as above plus `analysis.read`, `message.read` and the console stream; it can't play feed audio (`feed.audio` is supervisors and admins).
  - **Found on the way:** the `fieldvoice-web` client's description was longer than Keycloak's 255-character column and broke the realm import; shortened.

### T7.36 Rewrite the frontend requirements doc — M
Update `docs/frontend-ui-requirements.md` with:
- §8 reversed (D5);
- new screens and their APIs:
  - live feed and filters (T7.14);
  - roster and stats (T7.13);
  - recommendations and message composer (T7.16, T7.19);
  - report analysis page: groups, links, hotspots, density, timeline (T7.21–T7.24);
  - layer panel: satellite, clouds, scouters, reports, weather as-of, public customer data (T7.29–T7.33);
  - protocol references in report detail (T7.26).

Mark each with the ticket that must land first. The user builds the frontend from this doc.
- **Done 2026-12-23** (commits 576b6fb…f16453d). Every ticket the doc names has landed, so each piece names the ticket that built it instead. Where the work differs from the text above:
  - **The whole doc was rewritten**, not only the listed sections: Rscribe naming, the dispatcher in the role table and the nav, web-key sign-in (§3), the API rules and stream types of the new operations (§4, §5), report detail (transcript check, wider fields, location clouds, photos, procedures, notify suggestions, GPX), exports (GPX, reports layer, trails), public data and imagery imports, the weather pull, and break-glass from the stream. New screens are §7.22 live feed, §7.23 roster and statistics, §7.24 recommendations and the message composer, §7.25 report analysis, §7.26 protocol questions. §8 lists what D5 made real and what is still missing; §9 marks B1–B4 built and keeps B5 open; §10's checks cover the dispatcher, web keys, feed catch-up, messages and the labels (D1, approximate, machine-made, public estimate, UTC).
  - **Fixes found on the way:** the old draft said a reused idempotency key was 409; it is 422 everywhere. The faults tile layer gained `created_at` so the timeline can brush faults as well as reports and clouds (`test_tiles`). The OpenAPI text of the console stream and of `registerWebKey` left out the dispatcher.
  - **Protocol references in report detail** are §7.3's procedures, and free questions are §7.26 (`askProtocols`, every role).

---

## 10. M8: pilot readiness (the rest of the open inventory)

| Id | Work | Size | Blocker |
|---|---|---|---|
| T8.1 (= T6.16 phone) | Pick a nearby asset or say its number on the review screen (server API done) | M | — |
| T8.2 (= T6.17 phone) | Damage checklist and severity forms from the setup templates; the 10-second assessment | L | — |
| T8.3 (= T6.39, T6.24 phone) | Offline territory map on the phone: PMTiles basemap, assets, faults, the crew's patrol zone | L | — |
| T8.4 (= T6.12 rest) | Long-press to drop a pin; colour-blind screenshot tests | S | — |
| T8.5 (= X3) | Voice commands: "mark in progress", "fixed", "ETR two hours", "take photo", "pole 4417" | M | — |
| T8.6 (= T6.9) | Noise handling A/B: NoiseSuppressor vs UNPROCESSED vs VOICE_RECOGNITION; keep raw audio for STT | M | field audio helps |
| T8.7 (= T6.20 phone) | Closeout checklist and signature screen (server done) | M | the utility's re-energize procedure |
| T8.8 | Passkeys must not need a Google account: device-bound passkeys through Keycloak policy, or passkeys only as an extra on top of password + fingerprint | S | — |
| T8.9 | Remove the dead `push_token` Room table (v12 migration) and the `push.py` stub | S | — |
| T8.10 (= T5.13 / T6.30) | Distribution: install the LOB APK through the utility's MDM, or by sideload; no Managed Play | M | customer MDM |
| T8.11 (= T6.7) | In-app "update available" check against the appliance's release manifest; CI runs on GitHub | S | GitHub account |
| T8.12 (= T5.3) | Mirrored attestation revocation list import | S | — |
| T8.13 (= T5.9 rest) | TLS minimum, pin-failure tests, the customer's CA pin | S | customer PKI |
| T8.14 (= plan 6.7) | Egress lab passing run (needs ~4 GB Docker VM), including the llama.cpp image | S | raise the Docker memory |
| T8.15 (= T6.31, plan 2.4) | Accuracy loop on real field audio; shadow STT engine | M | field recordings |
| T8.16 (= plan 2.5) | Sizing figures on the Mac (from T7.4) and on any NVIDIA server; the "95% on the map within 5 min" test | M | hardware |
| T8.17 (= OPS-SEC-1) | Security pack for buyers: control mapping, pen-test summary, egress lab results | M | — |
| T8.18 (= B6.1) | Demo script on a drill scenario that exercises the full Rscribe flow (record → verify → feed → recommend → message → link → hotspot) | M | — |
| T8.19 | Remote wipe; reproducible builds and SBOM gates for the APK | M | — |
| T8.20 (= T6.27 rest) | covered by T7.34 | — | — |

**Done notes**
- **T8.1 — Done (2026-12-23).** Commits 4e8fcb6, 2aed477, d87f243, 1022fcd, 1ac8db9, and 34e13d9 (a fix along the way).
  - **Client:** `ReadClient.listAssets` takes a bounding box, with `AssetFeature` and `AssetPage` models. Geometry stays raw GeoJSON, because a span is a LineString.
  - **Id matching:** `core-model` `AssetIds` ports the verifier's `normalize_id` and `id_candidates`: spoken digit runs, "oh" as 0, up to three spelled letters as a prefix, and written ids. It adds a prefix match for typing. The server's spoken whole numbers ("twelve hundred") are not ported, because the picker only narrows a list.
  - **Lookup:** `sync` `AssetRepository` asks for a box 800 m each way around the report's pin. That is the verifier's `asset_far` distance, so anything listed won't be flagged as far. It lists nearest first, using the nearest vertex for spans and lots, with the report's `asset_type` ahead. It leaves out retired assets. It keeps the last answer in memory: the same spot within 10 minutes doesn't ask again, and an offline phone shows the last list marked "No connection".
  - **Screen:** the `asset_id` chip opens `AssetPickerDialog` through `LocalAssetFinder`. Tapping a row saves that id. Typing or dictating with the keyboard microphone narrows the list. Save keeps an id the register doesn't have, and the verifier flags it as `unknown_asset`. With no finder, the chip opens the old text editor.
  - **Tests:** `AssetIdsTest`, `AssetRepositoryTest`, the `ApiClientTest` listAssets case and `OpenApiCoverageTest`. `ReviewScreenTest` has three picker cases. `AssetPickerScreenshotTest` has two goldens.
  - **Deviations:**
    - The voice command "pole 4417" while recording stays with T8.5.
    - Assets are not stored on the phone. The offline territory map (T8.3) will do that.
    - The asked-for box is around the report's pin (`GeometryView.anchor`), not the phone's current position, because the verifier measures from the report.
  - **Fix found on the way:** 1a6b1d7 changed how a cloud is drawn but left the six cloud review goldens on the old drawing. They were re-recorded in 34e13d9.
- **T8.2 — Done (2026-12-23).** Commits 4318e53 and 10a96d3 (api), 4a598b3 and 889746e (core-model), d9182bb and 51d1293 (sync), df939b4 (ui), 0c674f2 (sdk), 3d3c730 (app).
  - **Server:** `getCatalogue` falls back to `extract.DEFAULT_HAZARDS` when an org has no `hazard_type` items. When it has no `damage_code` items, it falls back to five starting conditions: broken pole, downed wire, crossarm, transformer, and tree or vegetation. Fallback items carry `attrs.default: true`. Saving a list item, a material, a materials upload or a template emits a device `catalogue` event; it is added to `events.TYPES` and the StreamEvent enum.
  - **Phone data:** `core-model` `Catalogue` mirrors the endpoint. `sync` `CatalogueRepository` keeps it in one file, refreshes it with the last ETag, and works offline and after a restart. `CaptureSdk.catalogue` syncs at start, on the `catalogue` event and after a reconnect.
  - **Assessment:** `QuickAssessment` reads a condition, a hazard, materials with a quantity, and a spoken severity from taps or one sentence ("broken pole, wires down, two crossarms").
    - It writes `/fields/damage_code`, `/fields/hazard`, `/fields/safety_hazard` and `/fields/materials` (extraction's `{code, name, unit, quantity}` shape), plus `/severity`.
    - Severity is only raised. A hazard brings its own severity, a safety hazard is at least high (extract.py's rule), and a lower spoken severity is ignored because only a supervisor may lower one.
  - **Checklists:** `Checklists` picks the checklist template whose code is the report type's name (`utility.pole_damage@1.0.0` → `pole_damage`), else `damage_checklist`. Answers are stored at `/fields/checklist` as `{template, version, answers}`.
  - **Screen:** once the catalogue is on the phone (`LocalCatalogue`), the review screen shows a Quick assessment section. It has 56 dp chips for condition and hazard (safety hazards marked), materials with a −/+ quantity (six shown, the rest behind "More"), a "Describe in one sentence" box that shows what it understood, and the checklist dialog. The dialog offers yes/no, choice, a number stepper, text, and a photo hint; required items are counted but not enforced. Three taps make an assessment.
  - **Tests:** `QuickAssessmentTest` and `ChecklistsTest` (12 cases), `CatalogueRepositoryTest`, the `ApiClientTest` getCatalogue case, `OpenApiCoverageTest`, `AssessmentScreenTest` (6 cases), 3 goldens, and two `test_setup.py` cases.
  - **Deviations:**
    - Server extraction still doesn't fill `damage_code` or `checklist` from the recording. They are set on the phone and kept as ordinary fields.
    - The default hazards don't yet include APP-FRM-2's Blocked Road, Flooding, or Wire Down guarded/unguarded. An org adds them as `hazard_type` items, which extraction reads too.
    - "One sentence" is typed or dictated through the keyboard microphone. The spoken review dialog doesn't walk the checklist yet; `Checklists.fromSpeech` is ready for T8.5.
    - Photo items only say which photo to take.
- **T8.9 — Done (2026-12-23).** Commits 47514fd (api), adafc3d (openapi), 66bddd0 (phone).
  - **API:** `push.py` and the `FV_PUSH_SENDER` setting are gone, along with `app.state.push`. A result now announces itself only through the device event stream: `announce_result` sends one high-priority `session_result` event when a session moves from receiving to queued in stub mode. A revision by another user still sends a `report` event to the author. `tests/test_push.py` became `tests/test_result_notice.py`, which checks the `app.event` rows. The full API suite passed after the change.
  - **Kept on purpose:** `putPushToken` and the `device.push_token` column. Older phones still call the endpoint, so the server accepts it and stores the token but sends nothing. The operation is marked `deprecated: true`, as are `DeviceRegistration.fcm_token` and `PushMessage`.
  - **Phone:** Room went to v14, not v12, because v12 and v13 were used by tickets that landed in between. An auto-migration with `@DeleteTable("push_token")` drops the table. The spec is a top-level class because a nested one breaks KSP. `PushTokenEntity`, `PushTokenDao`, the repository methods and the sync model's `fcmToken` were removed.
- **T8.3 — Done (2026-12-23).** Commits c68af27, 767cfe6 and 027dcbb (api), 0df60dc (core-model), 2969aef and c4951d1 (sync), 29f9659 and 89fa3ef (ui), 7388a74 (sdk), 4c9370b and 4a60268 (app).
  - **Server:** `getBasemap` sets a strong ETag (size and mtime), answers `If-None-Match` with 304, and resumes a partial download with `Range` plus `If-Range` (a stale `If-Range` gets the whole file). `listPatrolZones?mine=true` returns the zones of the caller's current crews. A zone change emits the new device event `patrol_zone`, added to `events.TYPES` and the StreamEvent enum.
  - **core-model:** `Pmtiles.parse` reads the v3 header (bounds, zooms, tile type). `OfflineStyle` writes the MapLibre style: the Protomaps basemap schema from a `pmtiles://file://` source, with light and dark palettes, plus zone, asset, crew-alert, fault and position overlays. `MapFeatures` turns markers into GeoJSON.
  - **Phone data:** `OfflineMapRepository` keeps the basemap, assets and zones in `noBackupFilesDir/map`.
    - Zones sync on any network. The basemap and assets wait for an unmetered network, and the worker re-queues itself for Wi-Fi.
    - The basemap has a 2 GB budget and must leave 1 GB free. It refreshes with `If-None-Match` and resumes `.part` files with `If-Range`. Its header is checked before the file replaces the old one.
    - Assets inside the basemap's bounds are paged (5,000 a page) into GeoJSON keeping only id, type and name, without retired ones, capped at 400,000, and refreshed daily.
    - `CaptureSdk` syncs at start, on `patrol_zone` and after a reconnect.
  - **Screens:** Home has a Map card. The map screen shows a status line (synced time, asset count, or why the map is missing: waiting for Wi-Fi, no basemap on the server, too big, no space), the map, a legend, the crew's zone names and the attribution. Faults show from the fault cache at once with no signal, then from the server near the scouter. The review screen's small maps use the offline basemap once it is on the phone.
  - **Tests:** `OfflineMapTest` (6), `OfflineMapRepositoryTest` (8: mobile data, airplane mode, unchanged, budget, no space, resume, a changed archive, a non-PMTiles file, the asset cap), the `ApiClientTest` offline map case, `OpenApiCoverageTest`, `TerritoryMapScreenTest` (5) and three screenshots (light, dark, waiting for Wi-Fi). On the server, `test_tiles` covers 304 and resume and `test_patrol` covers `mine` and the event.
  - **Deviations:**
    - The map has no text labels. Glyphs would need a separate offline font download, so street and place names aren't drawn.
    - Faults come from the fault cache and the nearby query, not a whole-territory fault download.
    - Assets keep only id, type and name; a search for "pole 4417" is T8.5.
    - The phone finds its crew's zones with `mine=true` because it doesn't know its crew id.
    - The territory box comes from the basemap header, because briefing territories carry no geometry.
- **T8.4 — Done (2026-12-23).** Commits 81ce81b (core-model), 7faa2dd and 4c25229 (ui), 2166e43 (app).
  - **Pin:** on the map screen, press and hold a spot to drop a pin (a hollow dashed triangle). The fault types show under the map; picking one files the fault at the pin, not at the scouter's position, through the same duplicate check as the fault screen. A screen reader can't long-press a map, so the map offers an accessibility action, "Report a fault at the map center". Filing still needs a connection, as on the fault screen.
  - **Markers:** every marker now has an onSurface outline. The old surface-coloured edge had about 1:1 contrast with the basemap, and the light theme's fixed and alert fills reached only 2.6–3.0:1. The scouter is now a ring with a dot (a symbol icon), not a circle that could be taken for a fixed fault. The legend draws the map's own marker images.
  - **Colour-blind tests:** `ColourBlindMapTest` simulates protanopia, deuteranopia and tritanopia (Machado 2009, full severity, linear RGB), plus no colour at all (luminance only). In the light, dark and high-contrast themes it asserts:
    - the outline has at least 3:1 contrast against every basemap colour;
    - every pair of the five markers differs in at least 8% of pixels after the simulation, composited on the land colour.
    - It records goldens of the simulated marker sheets (5) and the map screen (3).
  - **Measured on the way:** the open, fixed and alert fills are within 1.0–1.3:1 of each other in luminance in every vision, so colour alone can't separate them; the shapes carry the meaning, as APP-FLT-1 requires.
  - **Deviations:** none on the server; a pin is an ordinary HazardFlag filed at the chosen point (T6.12's server tests cover that). Under Robolectric MapLibre doesn't draw, so the map-screen goldens show the legend, not markers on tiles.
- **T8.5 — Done (2026-12-23).** Commits 589d63a, c6f9594, 671de97, 90288f9 and 299f780 (grammar, event, keywords, tokens), 7b5e245, 16fcda6 and 9834843 (reducer and listener), 7b6c6e1, 2af7329 and 040a381 (sync, api), 23c2926, 454f073, 6687e37 and f87d08e (runner, hints, wiring, map search), and the KWS and eval commits after them.
  - **Grammar:** `VoiceGrammar` lists every way a command is said: "mark (it) in progress", "mark (it/as) fixed", "ETR two hours" (or "E T A"; ten durations from 30 minutes to 12 hours), "take a photo/picture", "road blocked"/"road is blocked", "road flooded"/"flooding here", and an asset as "pole 4417" (digit by digit, in pairs, "oh" for zero). `VoiceCommand.parse` reads the same from text, where an ETR may be any duration up to 24 hours. Each command is a `voice_command` session event (schema, Kotlin and Python).
  - **Listening:** the commands are keywords in the recording set (`VoiceCommandKeywords`), with sherpa tokens from `tools/kws-tokens.py` and spelled-out letters for ids. The listener re-hears the audio from the end of the wake phrase after the set switch, so "okay Rscribe, fixed" said in one breath is caught. While recording it listens for the register assets within 300 m (`AssetHints`, at most 25, looked up again after 100 m or a minute) from a points file the asset refresh now writes beside the GeoJSON.
  - **What each does** (`VoiceCommandRunner`, one short spoken line each, none holding a keyword phrase):
    - in progress, fixed, ETR: the work order nearest the scouter (the only active one, else the one with a flag nearest) moves to in progress or complete, or gets its restoration estimate; with no order, the nearest open fault within 100 m moves instead;
    - road blocked, flooding: a crew alert at the scouter's position to the crews near;
    - take photo: opens the camera when the app is on screen, else says to open it;
    - an asset: recorded as the report's asset. On the server, an asset the phone heard fills the extraction's asset when the words name none, preferring one the register knows, and the check doesn't flag it as missing from the transcript.
  - **Map search:** the map screen has "Find an asset": "pole 4417" typed or dictated searches the phone's register, exact ids first, nearest first, and picking one moves the map there.
  - **KWS:** `maxActivePaths` went from 4 to 16: with 4, long command phrases lost their path to shorter ones. The wake eval re-picked the start phrase at 16 paths as "okay our scribe" at 0.2 (worst clean 0.5, worst cab 0.833, mean 0.833; it was 0.083 / 0.583 / 0.479), with no false accepts.
  - **Command eval** (`CommandPhraseEvalTest`, evals/wakeword/commands-report.json; 12 macOS voices, clean and cab noise at 10 dB, near-alike report speech, general speech and 3 minutes of cab noise): job commands 0.15/1.5 (worst 0.5, mean 0.78), alerts 0.15/2.0 (0.75, 0.88), take photo 0.3/1.5 (0.83), assets 0.15/1.5 (0.33, 0.57, five near-alike ids listening), no wrong fires and no false accepts on general speech or noise. Alerts fire on near-command lines that say their words ("the road was blocked earlier"); they act only right after the wake phrase, so the pick rule ranks those fires after recall for job commands and alerts.
  - **Tests:** `VoiceGrammarTest`, `VoiceCommandKeywordsTest`, `GatedSpotterTest` (rehear), `SherpaKwsEngineTest` (tokens), `VoiceCommandReducerTest`, `RingListenerTest` (rehear, assets), `VoiceCommandRunnerTest` (13), `AssetHintsTest`, `WorkOrderRepositoryTest` (status), `OfflineMapRepositoryTest` (assets near, search), `TerritoryMapScreenTest` (search), and `test_pipeline` (the heard asset).
  - **Deviations:**
    - The checklist by voice is deferred: `Checklists.fromSpeech` is ready, but the spoken review dialog doesn't walk it.
    - Job commands and alerts act only right after the wake phrase, not anywhere in a report: "the road was blocked earlier" in a report is not an alert.
    - The ETR durations the KWS listens for are a fixed list of ten (30 minutes to 12 hours); the KWS has no numbers.
    - All recall numbers are synthetic voices and weak (assets worst 0.33); re-pick on M1's recordings.
    - "Take photo" needs the app on screen; Android doesn't let a background service open the camera.
    - Asset hints need the points file, which appears at the next asset refresh (daily, on Wi-Fi).
- **T8.8 — Done (2026-12-23).** Commits f3f5eec2 (sync), 590b8e2c (app), 590cfbfb (deploy README, feature docs).
  - **Chosen:** the plan's second option. A passkey is only an extra on top of the password: nothing in the realm requires one, and the password always signs in. Fingerprint unlock of the app stays the app lock (T5.6).
  - **Phone:**
    - `PasskeySupport.maybe` doesn't offer fingerprint sign-in on a phone with neither Google Play services nor Android 14. Android 14 and later take any passkey manager, such as Samsung Pass or one set up through MDM.
    - When a setup comes back without a passkey (cancelled, or `kc_action_status=error`, now `PasskeyDone.failed`), the offer screen says "No passkey was saved". It explains that a passkey needs a passkey manager and offers "Try again" and "Keep using my password". The second marks the person as unavailable on that phone, and the app stops asking.
    - The sign-in-again banner says to use the fingerprint or the password.
  - **Tests:** `SignInFlowTest` (the error status), `PasskeySupportTest`.
  - **Deviations:**
    - Device-bound keys through policy (resident key not required) weren't chosen. On Android they still go through Google Play services, and whether Play services keeps one with no Google account signed in is unconfirmed (reports disagree). It needs a test on a phone without a Google account [HW].
    - Whether a passkey manager is set up isn't visible to an app, so on phones that might have one the setup itself is the test.
    - The README's kcadm line now uses the realm's relying-party name, Rscribe.
- **T8.12 — Done (2026-12-23).** Commits a8aa0a63 (api), 75ddf53a (birdseye), 6ea22190 (compose, README), fbd380df (egress baseline).
  - **Import:** `birdseye attestation import FILE [--date YYYY-MM-DD]` checks the file is Google's status-list JSON (a non-empty `entries` map of hex serials to REVOKED or SUSPENDED). It writes `/etc/birdseye/attestation-status.json` and a `.meta.json` (sha256, entries, listing date, import time) atomically and logs it. The listing date comes from `--date`, else the file's mtime. A future date, or a list older than the one installed, is refused. `birdseye attestation status` shows what is installed.
  - **API:** the appliance compose points `FV_ATTESTATION_STATUS_FILE` at that path. `ImportedRevocationList` rereads the file when it changes, so no restart is needed, and keeps the last good copy if a write is half done. Age is counted from the listing date, not from when it was read. Each verdict records the list it was checked against (`status_list`: source, age, entries, stale).
  - **Preflight:** warns when no list is installed (with the download URL and the command) or the list is over 30 days old.
  - **Tests:** API `test_attestation.py` (34), birdseye `test_attestation.py` (8).
  - **Deviations:**
    - A list over 30 days old is still used, with a warning and `stale` in the verdict, rather than refusing enrolment. Refusing would stop all enrolment on an air-gapped site that missed a monthly import.
    - With no list installed, enrolment goes on with no revocation check, as before; the preflight warning is the prompt.
    - The egress baseline gained two identifiers that were missing: the GPX namespace (T7.34) and the Play services presence check (T8.8).
- **T8.14 — Done (2026-12-23), partly for the `ai` profile.** Commits 8059767d (Liquibase off), c2e0592c, 72b5fc99, ad7bbb63, e8741645 and 72bd3322 (lab), e6360bd9 (Prometheus start order), bd0ac59e (results).
  - **Docker VM:** now 4 GB (3.81 GiB usable), shared with other projects.
  - **Whole appliance without `ai`:** run b957cb passes all 7 checks with 0 outside lookups over a 600 s soak.
  - **Found and fixed:**
    - Run 35ea37 caught Keycloak's Liquibase looking up `config.liquibase.com` (usage analytics, on by default). It is now off in both compose files.
    - Prometheus looked up `ops-exporter` before that container existed. Lookups of the appliance's own names are now recorded apart (`service_name_lookups`), and Prometheus waits for what it scrapes.
  - **The `ai` profile:** run 2630ef passes all 9 checks with 0 outside lookups. The lab runs it on the CPU with these options and changes:
    - `--ai-gguf`, `--ai-embed-gguf` and `--ai-stt` select the models: llama.cpp `server-b10964` (the CPU build of the shipped tag) with small GGUFs, and Parakeet on the CPU. dcgm is left out.
    - The completion and embedding are asked from the api.
    - Direct addresses are tried from inside `ai` with a control.
    - `--without` leaves services out.
    - OOM-killed restarts are recorded.
  - **Deviations:**
    - The CUDA image, the production models and dcgm have not run under the lab, because there is no NVIDIA host.
    - The `ai` run left out monitoring and backups to fit 4 GB.
    - The stt-worker was OOM-killed 19 times while loading Parakeet, so only its start-ups are covered.
    - Rerun on a ≥ 8 GB VM or the first NVIDIA appliance.
- **T8.17 — Done (2026-12-23), without the independent pen test.** Commits aa59f31d and 435d0069 (realm), f2390780 (alert text), cc714c73, f242078f, 3c674cef, 9a0f407c and b17ffc04 (`docs/security-pack/`).
  - **Pack:** README (evidence a reviewer can rerun, SBOM), `control-mapping.md` (NIST 800-53 moderate, IEC 62443-4-2 CRs, NERC CIP-011-3, 7 gaps), `threat-model.md`, `assessment-summary.md`, `egress.md`.
  - **Realm fixes found while mapping IA and AU:**
    - The realm had no password policy. It now has `length(12)`, `maxLength(128)`, `notUsername`, `notEmail` and `passwordHistory(3)`.
    - Temporary lockout after 10 failures, up to 15 minutes.
    - Sign-in and credential events and admin events are kept for a year.
    - Checked by importing into Keycloak 26.8.2. Existing realms need the `kcadm` lines in the deploy README.
  - **Alert fix:** `alerts.yml` still said "Birdseye licence", so the promtool test had been failing since the T7.1 rename.
  - **Deviations:**
    - There is no independent penetration test. The "pen-test summary" is the internal red-team rounds and later findings, with a proposed scope for an outside test.
    - Gaps left open: MFA beyond passkeys, IdP federation and SCIM, remote wipe and the APK SBOM (both since built in T8.19; container images still unscanned), FIPS, the provisional role table, and data the product does not encrypt (audio without hardened mode, DB backups and WAL).
- **T8.18 — Done (2026-12-23), server side; not yet rehearsed on phones.** Commits ef09e4ed (scenario, guide), 3d68436b (dry run), ca207111 (presenter's script), and the feature-status line.
  - **Scenario:** `schemas/examples/drill-demo.json`, "Rscribe demo: wind storm on the east side".
    - Two crews and four scouters make ten calls.
    - Five faults cluster at Maple and Fifth.
    - A second report of the same Maple wire comes 25 m from the first, inside the 150 ft duplicate distance.
    - Two lone faults are far off, plus a leaning pole and an outage.
    - Expectations are pinned for the Maple wire (east-1 ranked first, east-2 told) and the County Road wire (west-1 first).
  - **Guide:** `docs/demo/storm-safety-guide.md`, synthetic.
  - **Dry run:** `services/api/tests/test_demo.py` plays the scenario through the real API and pipeline. It checks each step:
    - verify: the scouter corrects "fourteen" to "forty", and `customers_out` is 40;
    - feed items;
    - the recommendation's ranking;
    - a message from the suggestion reaching the phone, with its receipt;
    - the guide's section 2.1 cited with a checked quote;
    - the duplicate link suggested and confirmed;
    - the cluster's cells hot and the lone faults' cells not;
    - the drill result all ok.
  - **Script:** `docs/demo/README.md` has setup, a timeline, what to show and say at each step, fewer-phone options and fallbacks.
  - **Deviations:**
    - The phone app has no drill-script screen and doesn't play a call's `clip`, so scouters read printed lines.
    - The dry run uses scripted speech and the fake retrieval models. The real models and the phones are covered only by the rehearsal the script asks for, which hasn't been done.
    - The dashboard screens named in the script are the user's frontend (frontend-ui-requirements §7.14, §7.22–7.25). The API operations are named alongside them.
- **T8.19 Done (2026-12-23).** Remote wipe, SBOMs, the CVE gate and reproducible builds (10 §6.6, §8.4).
  - **Server:** migration 0051 adds revocation and wipe columns. `revocation.py` serves `listDevices`, `getDevice`, `revokeDevice` (admins, step-up; 409 `unsent_sessions` unless the count is confirmed) and `postWipeAck`. A wipe command is a JWS (`fv-wipe+jws`) by the org's receipt key over `{cmd, org_id, device_id, install_id, jkt, issued_at}`. Every `device_revoked` 403 and the event stream's `end` frame carry it with `endorsements`. Commits de2619fe, f76c30bc, c7edcb10.
  - **Phone:** `sync/trust/RemoteWipe.kt` verifies the order through the pinned key (device, install and key thumbprint must match), then runs: stop the shift, cancel work, erase data, sign the ack with the device key, erase the keys, send the ack (kept for the next start if it fails), show "Rscribe was reset", back to enrolment. Commits f61098f0, 9c140ad0, 9b2b3f2b, e1d8449a.
  - **Supply chain:** `<variant>Sbom` Gradle task (CycloneDX 1.6, hashes from verification metadata); `tools/sbom-gate.py` (OSV + CISA KEV, fails on KEV, allow-list with expiry); `apps/android/tools/repro-build.sh` + `apk-repro.py` (two clean builds compared entry by entry; SLSA v1 provenance); CI job `supply-chain`. Commits 3550977c, b4bb3298, eb21206d, 4f66f588.
  - **Measured:** two release builds identical (1573 entries). Gate: APK 192 components, API 65; one advisory each (Guava 33.3.1-android, pypdf 7.1.1), neither known exploited, so both pass.
  - **Deviations:**
    - The wipe is signed by the org's receipt key, not a separate wipe key: the phone already pins it.
    - `postWipeAck` has no token (the phone deleted it); the device key's signature is the proof.
    - Orgs on bearer tokens (no DPoP `jkt`) are matched on device and install id only.
    - Keycloak refresh tokens aren't revoked; the device key is, so they're useless to the phone.
    - Sessions lost to a wipe stay `receiving`; they are listed on the device.
    - Provenance is unsigned; container image OS packages aren't scanned; the release build needed the network once to cache a dependency.
    - Untested on a real phone. The "was reset" banner shows on the connect screen only.
- **T8.11 Done (2026-12-23).** In-app update from the appliance (= T6.7); the user's GitHub account runs CI on the fork.
  - **Server:** the API serves the imported phone build (`getAppRelease` manifest, the APK by its hash). `birdseye app import|status|remove` puts a signed build into `deploy/app-data`; import refuses an unsigned APK. Commits de891454, 40abaf2c, 61b1ec1f, dab7de6e.
  - **Phone:** `sync/update/AppUpdates.kt` asks for a newer version code, downloads over the pinned connection, and checks its size and SHA-256 before offering it; Android's installer refuses one signed by a different key. `UpdateCard` + `AppInstaller` (PackageInstaller session, non-exported status receiver) install it; Install is disabled during a shift. Commits 853fcf8f, 0378d3f7, 1f10503e.
  - **CI:** the unsigned release APK is kept as artifact `app-release-unsigned`; `apps/android/README.md` and `deploy/README.md` say how the utility signs and imports it. Commit d5424279.
  - **Fixes found on the way to a green CI:** a stale wake-word engine test, android.util.Log in the auth graph, lint (NewApi, MissingPermission, LocalContextGetResourceValueCall), the gitignored TLS test certificates, and the compose check's missing attestation allowlist.
  - **Deviations:** releases are unsigned until the utility signs them with its own key; not tried on a real phone; the macOS replay job seldom gets a GitHub runner, so it shows as cancelled.
- **T8.16 Mac half done (2026-12-23); NVIDIA half waits on a GPU server.** `evals/gpu-sizing/README.md` has the method, figures and limits; `loadgen.py` uploads synthetic reports as a phone does.
  - **Measured (M5 Pro, 48 GB, worker native):** p95 from upload to map 6.8 s at 12 reports/min and 60 s at 30/min, all within 5 minutes. Extraction is the limit, at 17 a minute (26 with two at a time, not the default).
  - **Docker Desktop's default VM (3.8 GB) is too small:** the speech worker was killed for memory repeatedly, and only 88 to 92% were within 5 minutes at 1 to 2 reports/min. `deploy/README.md` now asks for 8 GB.
  - **Bugs found:** two runs of the urgent fast path could collide (011114d6); a dead worker's jobs were never retried (7345149a; failed after ten dead workers, 1994289e and 2bae1228).
  - **Left:** NVIDIA figures (Linode wants a deposit and the account holder's details before it allows GPU servers) and a surge lasting an hour or more.

**Blocked; plan only when unblocked**
- **[HW]:** T1.8 earbud mic, T5.10 Samsung battery killer, T5.11 battery mitigations, T5.12 headset button, T6.1 offline sign-in on devices, T6.3 rugged use, M1 data review.
- **[EXT]:** T6.28 webhooks/ERP, T6.33 OMS bridge, T6.42 AD/LDAP/SCIM, T6.29 iOS.
- **[LEGAL]:** G5.0 consent and retention sign-off, T6.36 nearby crews (subsumed by D1 / T7.15), and enabling `live_positions` and `shift_trail_upload`.
- **[BIZ]:** B6.2 website, B6.3 data sheet, T6.45 gas restoration.
- **User decisions:** D1–D5 above; doc 15 D1–D14; OP-D2 (Compose vs Quadlets), OP-D3 (HA tier), OP-D4 (ship hardware or a parts list), OP-D6; Q1–Q5; FUR B5; SRV-OPS-3 Helm (only if an IOU asks); APP-PHO-6 gallery import (D11); X19 ESP32 recorder (after the pilot); T6.44 drone imagery (fits T7.31's importer once wanted).

---

## 11. Risks

| Risk | Mitigation |
|---|---|
| Verification delays slow the map during storms | Urgent sessions skip it (D2), the timeout extracts from the raw transcript, and the dashboard shows "unverified" |
| Scouters edit transcripts while driving | The editor is blocked while moving; voice read-back instead (T7.6) |
| llama.cpp drops schema features silently | The subset test plus full server-side validation (T7.3) |
| The Mac can't hold STT + LLM + VL + embeddings | The bake-off measures resident memory; one VL model for both jobs; captions optional (T7.4, T7.28) |
| Live positions are not legally cleared | Everything works on last-report positions; the setting stays off by default (D1) |
| Routing build too heavy for the appliance | Fall back to straight-line distance, labelled approximate; try Valhalla (T7.18) |
| Duplicate thresholds tuned on non-grid data | Tune on our own labelled pairs; suggestions only, never automatic merges (T7.22) |
| Outside data feeds go down or change terms | Last copy + `as_of` + file import; check the terms before enabling a fetch (T7.31, T7.32) |
| Speech over a recording ends up in the evidence | `SpeechScheduler` never speaks during a session (T7.8) |

---

## Appendix A: done, not re-planned

- **Phone:** T0.1–T0.7, T1.1–T1.7, T1.9, T1.10, T2.1–T2.10, T3.1–T3.7, T4.1–T4.7, T5.1–T5.8, T5.16–T5.18, T6.8, T6.10–T6.15, T6.18, T6.19, T6.21, T6.35, T6.37, X5. T5.15 was superseded by SSE.
- **Server plan:** 0.1–0.6, 1.1–1.6, 2.2, 2.3, 3.1–3.7, 4.1–4.3 (APIs), 4.5–4.8, 5.1–5.5, 6.1–6.6, 6.8. Ticket equivalents: T6.5, T6.6, T6.25 (server), T6.26, T6.27 (except GPX), T6.32 API, T6.34, T6.38, T6.40, T6.41, T6.43, T6.46, X14, X16, OGC/GIS keys.

## Appendix B: research status

**Verified** on 2026-12-22, each by adversarial vote:
- llama.cpp json_schema support and its gaps;
- Ollama `format`/`response_format`;
- the Qwen3-VL-30B-A3B GGUF size and licence;
- the Qwen3-Embedding licence and scores;
- pgvector 0.8 iterative scans;
- inline-quote grounding;
- Parakeet v3 WER and licence;
- Oracle NMS grouping;
- ST-DBSCAN vs graph clustering;
- PySAL Gi*;
- the OSRM/Valhalla matrix APIs and VROOM;
- NWS terms and retention;
- NAIP on AWS being Requester Pays.

**Not verified; measure or check inside the named ticket:**
- Metal throughput of Qwen3 30B-A3B vs 32B (T7.4);
- which text LLM is best for extraction (T7.4);
- Whisper-turbo on Metal (T7.4);
- the Piper licence and Kokoro on Android (T7.9);
- `isNetworkConnectionRequired` behaviour (T7.9);
- MapLibre uncertainty rendering (T7.29);
- the USGS imagery terms (T7.31);
- OSRM/Valhalla arm64 memory and build time (T7.18).
