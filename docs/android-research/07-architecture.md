# 07 — Recommended architecture

Status: proposal, 2026-12-10. Detailed models and security designs: 08–11; conflicts between them are settled in [12-reconciliation.md](12-reconciliation.md). This combines reports 01–06 into one design. Where those reports disagree, this document picks one option and explains why, in the "Decisions" table (§2). Numbers marked *[measure]* are estimates that need a Phase 0 test to confirm.

## 1. Principles that drive every choice

1. **The phone is the source of truth until the server acknowledges.** Nothing depends on connectivity at the moment of capture. Every step after capture is a queued, retryable, idempotent job keyed by a session ID generated on the phone.
2. **One clock.** Every piece of data (audio samples, GPS fixes, heading, button presses, transcript words) is placed on the session's monotonic clock, with UTC anchors. This is what lets "5 miles behind me", spoken at 00:42, be joined to the GPS track at 00:42. The current code can't do this (02 §3.3).
3. **Models extract words and a deterministic engine computes the answer.** The LLM turns speech into typed fields with quoted evidence. Geometry, numbers and units come from code. The LLM never outputs coordinates.
4. **Keep the raw audio for evidence and transcription. Clean audio is only for people listening.** Denoising before Whisper makes it worse (06 §1.2).
5. **One confirmation, not two.** The server runs extraction and location on the draft transcript before the user reviews it. The worker then confirms the result ("Transformer down, about 8 km back on NH-48, high severity — confirm?"), not raw text. That's one interaction instead of the brief's transcript-then-pin round trip.
6. **Safety reports never wait.** A hazard report goes to the dashboard at once, marked *unconfirmed*. AI may raise severity, never lower it. The raw audio is attached to every report.
7. **The core doesn't depend on any industry.** Utilities, construction and inspections are plugin packs: report types, spatial "conditionals", data sources and exporters. The core tables and the phone SDK never change for a new industry.
8. **Run as little infrastructure as possible.** Use one Postgres for everything (relational data, geometry, job queue, vectors), one object store, one API service and workers. Each extra service has to justify itself.

## 2. Decisions (where the reports differed)

| Topic | Decision | Rejected alternative and why |
|---|---|---|
| Wake word, MVP | **sherpa-onnx keyword spotting** for start, end, confirm and cancel phrases, all one engine, behind a `WakeWordEngine` interface | Porcupine is more accurate but costs about $6k/yr (unverified). Put an adapter behind the same interface, and choose by Phase 0 false-accepts per hour and missed-wake rate on field audio. openWakeWord's ready-made models are non-commercial |
| Which mic listens | **Phone built-in or wired headset mic** for idle listening | The Bluetooth earbud mic needs an SCO "call" link all shift: narrowband audio, music cut, earbuds dead mid-shift (03 §3.1) |
| Which mic records | Phone mic by default. **"Record via earbud" is a per-user setting**, decided by a Phase 0 test of the two mics | Earbud beamforming may beat a pocketed phone in wind. This is untested, so it's a setting, not an assumption |
| Triggers | Wake word **and** notification action, lock-screen widget, Quick Settings tile and media button. A visible **Start shift** is required | Android 14+ forbids starting a mic service from the background. The media button is only best-effort, because Spotify etc. take it |
| Stopping | End phrase confirmed by silence (VAD), **or** a silence timeout with a warning tone, **or** a maximum length, **or** a button | End word alone fails when it's forgotten or misheard (01, 03, 04) |
| Audio format | **16 kHz mono, `VOICE_RECOGNITION` source, FLAC**, in 30 s chunks | Opus is smaller, but its effect on Kannada accuracy is unmeasured. Revisit after the Phase 0 test |
| Upload | **Idempotent chunk PUTs to FastAPI** (`PUT /sessions/{id}/chunks/{seq}`, checked by sha256), streamed into object storage | tusd is a separate Go service. A 1-minute report is about 1 MB, and 30 s chunks already survive bad networks. Use tus only if construction needs hour-long sessions |
| Phone STT | **Optional draft** with sherpa-onnx (IndicConformer-kn or Omnilingual), used only when offline or as a preview | Making the phone draft the record would cap accuracy at what a phone model can do |
| Server STT | **`AsrEngine` interface, chosen per organisation.** Default: faster-whisper large-v3 with the existing `asr.py` heuristics and word timestamps. Candidate: Sarvam Saaras v4 (codemix) for organisations that accept a hosted Indian processor | Choose by the Phase 0 test on `testset/` plus earbud and phone clips, scoring WER, CER and numeric accuracy |
| Extraction model | **A local instruction LLM (8–32B) through an OpenAI-compatible endpoint** (vLLM in production, LM Studio in development) with JSON-schema-constrained output and two calls (triage, then extract) | Laya is a fixed-label classifier and can't extract slots (05 §1). Keep it as a possible later *triage* classifier once there are labelled examples |
| Location | Each phrase becomes a soft constraint on a **local probability grid**, multiplied together. Output is the most likely point plus 68%/95% regions, with a pin / cloud / several candidates / unresolved verdict | A single straight-line offset gives false precision on "behind me" |
| "Behind me" | **Distance back along the GPS trail.** The phone keeps a rolling trail of at least 60 min or 50 km | A straight-line bearing is wrong on any winding road |
| Map data | **Nightly OSM extract per organisation's service area into PostGIS.** The organisation's own asset GIS can be imported | Calling public Overpass live is throttled and not allowed for commercial load |
| Q&A over protocols | **pgvector + Postgres full-text search in the main DB**, bge-m3 embeddings, bge-reranker. Answers must quote the protocol verbatim, or the system refuses | sqlite-vec or LanceDB (05) would mean a second store. One database is simpler and gives row-level security per organisation for free |
| Job queue | **Procrastinate** (Postgres) | Celery/RQ need Redis. Procrastinate jobs are created in the same transaction as the row, so none are lost |
| Auth and roles | **OIDC (Keycloak)** with roles field_worker, supervisor, admin, auditor, plus **Postgres row-level security** by `org_id` | An auth system written in-house is where tenant data leaks happen |
| Pushing results to the phone | **FCM data message** to wake the app, then the app **fetches**. SSE while a screen is open | A WebSocket isn't needed until live audio streaming |
| Dashboard | **Vite + React + MapLibre GL JS**, self-hosted PMTiles vector tiles | Map tiles need no API key and work offline |
| Speaker ID | **Wearer verification only**, with opt-in consent. **No named voiceprints of other people** | `vrec enroll`-style named voiceprints of bystanders are biometric data under Illinois BIPA and Texas CUBI (01) |
| Phone encryption | Tink StreamingAead with an Android Keystore key, SQLCipher for Room | Jetpack Security is deprecated |
| Package name | `fieldvoice` (rename the `fieldai/` used in 05 and the skill drafts) | One namespace across Kotlin and Python |

## 3. System overview

```
┌──────────────────────── Android phone ────────────────────────┐
│ CaptureService (FGS: microphone|location)                     │
│  AudioRecord 16k ─► ring buffer (2 s pre-roll)                │
│     ├─► KWS (start/end/confirm/cancel) + Silero VAD           │
│     └─► FLAC chunk writer (30 s)                              │
│  ContextSources: fused-location trail (always, thinned),      │
│     heading, activity, audio route, battery ─► events.jsonl   │
│  State reducer (pure Kotlin)  ─► earcons / TTS / notification │
│ Room (encrypted) session queue ◄─► WorkManager UploadWorker   │
│ Optional on-device draft STT (sherpa-onnx)                    │
│ Review UI (Compose + MapLibre Native) / voice review          │
└───────────────┬───────────────────────────────▲───────────────┘
   HTTPS PUT chunks, events, trail slice        │ FCM "result ready" → GET
                │                               │
┌───────────────▼──────────── Server ───────────┴───────────────┐
│ Caddy (TLS) ─► FastAPI core-api ─► Postgres 18                │
│                 │   PostGIS · pgvector · Procrastinate jobs   │
│                 │   row-level security per org · audit log    │
│                 └─► Object store (S3 API): raw FLAC,          │
│                     playback copies, protocol docs            │
│ Workers (Procrastinate):                                      │
│   cpu: assemble ─► align ─► extract (LLM) ─► geo ─► report    │
│   gpu: asr (faster-whisper | Saaras adapter) · llm (vLLM)     │
│   nightly: osm-extract, retention, embeddings                 │
│ Keycloak (OIDC) · PMTiles server · OpenTelemetry              │
└───────────────┬───────────────────────────────────────────────┘
                │ REST + SSE
┌───────────────▼──────────────────┐
│ Manager dashboard (React+MapLibre)│  feed · map · timeline · report detail
│ Exporters: GeoJSON/KML, webhook,  │  (ArcGIS, work-order systems) later
└──────────────────────────────────┘
```

## 4. End-to-end flow

```
1  Shift start (visible tap) ─► CaptureService: IdleListening; location trail running
2  "Hey <word>" or button ─► earcon ─► Recording (pre-roll included; GPS high accuracy)
3  End phrase + 0.7 s silence | 8 s silence tone, then 20 s auto-stop | max length | button
      ─► Finalizing (FLAC, manifest, events) ─► Queued ─► back to IdleListening right away
4  UploadWorker: PUT chunks + events.jsonl + trail slice [t0-90min, t_end] (idempotent)
5  Server pipeline (one job chain per session):
     assemble ─► asr (word timestamps) ─► align (words ↔ mono clock ↔ UTC ↔ GPS)
       ─► triage (report | question | command; report type; urgent?)
       ─► extract (fields + spatial constraints, each with a quoted evidence span)
       ─► validate (quote is in the transcript, numbers re-parsed, units allowed, no coordinates)
       ─► geo (likelihood grid ─► best point, 68/95% regions, verdict)
       ─► draft FieldReport   [urgent hazards: shown on dashboard now as UNCONFIRMED]
       ─► FCM to phone
6  Review on the phone, ONE step:
     high confidence and not a hazard ─► auto-accept after short spoken summary (veto by saying "cancel")
     otherwise ─► spoken summary "Transformer down, about 8 km back on NH-48, high. Confirm?"
                  "confirm" | "change location" | "cancel" | later on screen (batch review)
     edits (drag pin, fix field, fix word) ─► POST /reports/{id}/revisions ─► re-run from extract
7  Confirmed ─► status New on dashboard ─► Acknowledged ─► Dispatched ─► Resolved
   Questions instead branch at triage ─► RAG ─► cited answer read back by TTS, or a refusal
```

If the phone is offline at step 5, it shows the on-device draft, marked *pending location*. The report stays queued, and step 6 happens when the result arrives. Hazards still reach the dashboard first, because their upload is expedited.

## 5. Android app

### 5.1 Gradle modules

```
apps/android/
  core-model/        Kotlin JVM. Generated schema classes, the session state reducer
                     (State, Event) -> (State, Effects), and the ToolConfig API. Unit tests only, no device.
  core-audio/        AudioRecord capture, ring buffer, audio routing (built-in/wired/BT SCO),
                     FLAC writer, AudioTimestamp anchors
  wakeword-api/      interface WakeWordEngine { fun detections(frames): Flow<Detection> }
  wakeword-sherpa/   sherpa-onnx keyword spotting + Silero VAD (+ draft ASR)
  wakeword-porcupine/ optional; keeps the licensed dependency out of the core
  context-sensors/   location trail, heading, activity, clock anchors, audio route; ContextSource plugins
  storage/           Room + SQLCipher, Tink file encryption, session repository
  sync/              WorkManager upload/fetch, API client generated from OpenAPI, FCM handler
  capture-sdk/       public facade: CaptureSdk.configure(ToolConfig) + CaptureService + earcons/TTS
  ui-components/     review screen, map preview (MapLibre Native), onboarding + OEM battery checklist
  app-fieldcrew/     reference app for utilities: branding + ToolConfig
```

A new tool, such as a construction daily log, is a thin `app-*` module that supplies a `ToolConfig`: wake, end and command phrases; report types to offer; extra context sources; the pipeline ID on the server. Kotlin, Compose (Material 3), Hilt, coroutines and Flow. minSdk 26, targetSdk 36. All native `.so` files must be 16 KB-page aligned.

### 5.2 Capture state machine

The service handles only **Off / IdleListening / Recording / Finalizing / Paused**. Everything after Queued is a Room row driven by WorkManager, so if the process is killed, no report is lost. During a phone call, or when the system mic toggle is off, the state becomes Paused, with a spoken notice and auto-resume. If an OEM battery killer stops the service, a "Tap to resume listening" notification appears. Onboarding walks through that phone maker's battery exemption steps.

### 5.3 Session package (the contract with the server)

```
sessions/<ulid>/
  manifest.json   schema_version, tool_id, user/device, mic route, codec/rate, engine ids,
                  start/end reasons, tz (IANA)
  audio/0001.flac … (30 s chunks)
  events.jsonl    {t_mono_ns, type, …}: clock_anchor, audio_anchor, wake, end, location,
                  heading, activity, route_change, vad, button, command
  trail.jsonl     location trail slice covering [t_start − 90 min, t_end]
  draft.json      optional on-device transcript
```

The JSON Schema in `/schemas` is the source of truth. Kotlin classes (kotlinx.serialization) and Python models (pydantic) are both generated from it. Readers ignore unknown event types, so adding sensors never breaks older servers.

### 5.4 Location trail

- **Idle:** balanced power, a fix every 30–60 s, more often when moving, thinned with Douglas–Peucker. Keep 90 min.
- **Recording:** high accuracy at 1 Hz.

This trail is the single most important input for relative locations. It's covered by the `location` type on the same foreground service, so no background-location permission is needed.

### 5.5 Battery budget

About 8–16 % of a 5000 mAh battery over 9 h on the phone mic *[measure on Pixel, Samsung and Xiaomi]*. If it goes over 15 %, cut it by:
- gating keyword spotting behind an energy/VAD check;
- pausing listening when the phone is face-down or outside shift hours;
- using a hardware trigger instead. The retired ESP32-S3 board running microWakeWord, sending a BLE "start", is an option for a future wearable.

## 6. Server

### 6.1 Repository layout (Python uv workspace)

```
packages/
  fieldvoice-core/    pydantic models (generated from /schemas), timeline.py (mono↔UTC↔audio offset,
                      "context at time t"), quantities.py (from vrec/numbers.py + distance units,
                      "and a half" fix), grounding.py (evidence-span checks, from check_amount),
                      registry.py (plugin entry points)
  fieldvoice-audio/   io, VAD/segment, playback enhancer (DeepFilterNet3), wearer verification
  fieldvoice-asr/     AsrEngine protocol; faster-whisper, mlx (dev on Mac), saaras adapters;
                      postprocess.py (asr.py loop/hallucination heuristics)
  fieldvoice-llm/     OpenAI-compatible client, triage/extract/answer tasks, prompts as files
  fieldvoice-geo/     grid engine, LikelihoodField, conditionals, data sources (PostGIS OSM,
                      geocoder, org asset GIS), exporters (from gpsmap.py)
  fieldvoice-rag/     ingest (docling), chunking by heading, hybrid retrieval, cited answers
  packs/utilities/    report types (hazard, vegetation_contact, pole_damage), utility conditionals,
                      asset-class data sources
  packs/construction/ (later) daily_log report type, on_site resolver
services/
  api/                FastAPI app (routers: sessions, chunks, reports, revisions, protocols,
                      admin, sse), Alembic migrations, Procrastinate tasks
  dashboard/          Vite + React + MapLibre GL JS
apps/android/         §5.1
schemas/              JSON Schema 2020-12 (session, events, field-report, report types) + OpenAPI
evals/                testset/ → ASR (WER/CER/numbers), extraction, geo golden set (metres error),
                      RAG (citation precision, refusal recall), wake word (false accepts/h)
deploy/               docker-compose.yml, Caddyfile, OpenTofu later
legacy/               both ESP32 firmwares + frozen vrec + importer for the old Drive data
.claude/skills/       add-spatial-conditional, add-report-type, eval-geo-resolver, add-context-source
```

### 6.2 Data model (Postgres)

```
org ─< user(roles) ─< device
org ─< session(id ULID from phone, user, device, tool_id, trigger, state, tz,
               t0_utc, mono→utc fit, tstzrange)
session ─< audio_chunk(seq, object_key, sha256, codec, rate, route, offset_ms, dur_ms)
session ─< context_event(t_ms on session clock, utc, kind, payload jsonb, accuracy)  -- incl. trail
session ─< transcript(engine+version+params, kind draft|final|human, parent_id,
                      segments jsonb with words[{w, t_ms, conf}])
session ─< report(report_type@version, fields jsonb validated by schema, severity,
                  status, confirmed_by/at, urgent)
report  ─< report_revision(diff, actor, reason)          -- corrections = training/eval data
report  ─< geometry(geography, kind point|region68|region95|corridor, verdict,
                    method, evidence[] → constraint + span + data source)
org ─< protocol_doc ─< protocol_chunk(section_path, text, tsvector, embedding vector)
audit_event(append-only, hash-chained)
```

Row-level security keyed by `org_id` applies to every table. Report payloads that differ by industry live in `fields jsonb`, validated against a versioned report-type schema, so a new industry needs no migration.

### 6.3 Plugin points (the "conditionals" framework)

| Plugin | Contract | Registered via |
|---|---|---|
| `Conditional` | pydantic constraint schema, prompt fragment, few-shot examples, required context, `resolve(c, ctx) -> LikelihoodField` | entry point `fieldvoice.conditionals` |
| `ReportType` | fields schema, prompt fragment, examples, `severity()` (may only raise severity), `notify()` routing, target pin radius | `fieldvoice.report_types` |
| `DataSource` | `query(class, bounds)`, `completeness(class, region)` | `fieldvoice.sources` |
| `AsrEngine` / `Enhancer` / `Answerer` / `Exporter` | as in 06 §4.2 | matching groups |
| `ContextSource` (Kotlin) | emits typed events into `events.jsonl` | `ToolConfig` |

Each conditional or report type ships with **golden test cases** (an utterance, a frozen context and map-data fixture, and the expected geometry within a tolerance in metres). The Claude skills scaffold the schema, resolver, prompt fragment and tests together, then run `eval-geo-resolver`. A new phrase type therefore can't merge without a measured error figure. Drafts are in [skills-draft/](skills-draft/); they move to `.claude/skills/` when `fieldvoice-geo` exists.

### 6.4 Deployment

- **Development:** Docker Compose with Postgres+PostGIS+pgvector, a Garage or SeaweedFS S3 store (check MinIO's licence before using it), Keycloak, api, worker-cpu, dashboard, PMTiles and Caddy. On a Mac, run the GPU worker natively (mlx-whisper, LM Studio).
- **Pilot:** the same Compose file on one GPU VM, or on a Mac Studio on-site for the existing Kannada users, with nightly `pg_dump` and object-store replication.
- **Product:** managed Postgres and S3, containers on a PaaS or Kubernetes, a separate autoscaled GPU pool (or hosted ASR per organisation), OpenTofu.

## 7. Cross-cutting

- **Privacy and legal:**
  - Recording indicator and start/stop earcons, so bystanders know.
  - A configurable consent notice per organisation.
  - Recording happens only between wake and end; idle audio is never stored: it lives only in a RAM ring buffer (8 s), and at most 2 s of pre-roll (0.5 s default) is saved with a recording. See [12-reconciliation.md](12-reconciliation.md) R1.
  - Location retention is set per organisation. "Location while on shift only" is the default.
  - Raw audio retention defaults to 90 days, with a legal-hold flag.
  - PII redaction (regex, then Presidio or a local LLM) on dashboard text. Audio can be bleeped using word timestamps.
  - Legal review (BIPA, all-party consent, India's DPDP Act) must happen **before the pilot**.
- **Observability:** OpenTelemetry. For each session: time from end of speech to draft report (target under 60 s when online), queue lag, ASR real-time factor, extraction validation failure rate, geo verdict distribution, and the drift from user corrections.
- **Quality loop:** every confirmed edit (transcript word, field, pin drag) is stored as a revision and, with consent, becomes an eval case. The numbers that matter: ASR numeric accuracy, extraction precision, median and 90th-percentile pin error in metres, wake-word false accepts per hour, and battery % per shift.

## 8. Build order

| Phase | Scope | Exit criteria |
|---|---|---|
| **0 — measure** (1–2 wk) | Bake-off of STT engines and wake-word engines on field and earbud clips; battery and SCO tests on 3 phones; legal review; characterisation tests and bug fixes for `vrec` (02 §4.4) | Engines chosen from data; battery under 15 %/shift; legal sign-off on the consent model |
| **1 — skeleton** (wk 2–4) | `/schemas`, `fieldvoice-core` timeline and models, FastAPI chunk upload + session API, Android capture with **button trigger**, location trail, upload queue | A button-triggered recording appears on the server with an aligned GPS trail and survives airplane mode |
| **2 — MVP** (wk 4–7) | Wake/end words, server ASR, triage + extraction, geo engine with `here` / `distance_direction` / `along_trail` / `near_feature_class`, one-step voice review, dashboard map + feed, hazard fast path | Both example utterances from the brief resolve on golden fixtures within their target radius; a crew can file a report with no hands |
| **3 — pilot** (mo 2–4) | One utility region, one report family; Q&A over protocols with refusals; overlays (critical loads via OSM extract); status workflow; on-device draft STT; OEM hardening | Pilot metrics from §7 tracked weekly |
| **4 — platform** (mo 4–9) | Second pack (construction), published Kotlin SDK + Python packages, multi-tenant SaaS, exporters (ArcGIS, work orders), published Claude skills | A new pack built without touching core |

## 9. Risks this architecture doesn't remove

- How well and how cheaply the wake word works on a pocketed phone mic in wind and in trucks is still unmeasured. The button trigger is the fallback, which is why Phase 1 builds it first.
- The distance back along the trail is only as good as the trail. When the phone was off or the trail was killed, "behind me" falls back to routing backwards along the current road (Valhalla, Phase 3) or to an "unresolved" cloud.
- OSM coverage of distribution assets varies by region, so the asset-snapping step is only as good as the organisation's own GIS import.
- Kannada-English STT quality limits everything downstream. The engine is set per organisation so it can be replaced as models improve.
