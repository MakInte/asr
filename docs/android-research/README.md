# Android field-voice app — research summary

Branch `android-app`, 2026-12-09. Six research agents worked in parallel; this page combines what they found and makes recommendations. Each detailed report cites its sources and marks which claims are verified and which are not.

| # | Report | Question it answers |
|---|---|---|
| 00 | [00-brief.md](00-brief.md) | The brief every agent received |
| 01 | [01-red-team.md](01-red-team.md) | Where the idea breaks and what to do instead (ranked top 10) |
| 02 | [02-current-state-audit.md](02-current-state-audit.md) | What the repo actually does today: commands run, bugs, what to keep |
| 03 | [03-android-and-wake-word.md](03-android-and-wake-word.md) | Android architecture, wake/end word, Bluetooth earbuds, battery |
| 04 | [04-ux-ui.md](04-ux-ui.md) | Voice-first UX, review flow, uncertainty on maps, manager dashboard, wireframes |
| 05 | [05-geo-resolution-and-ai.md](05-geo-resolution-and-ai.md) | What Laya is, turning spoken places into a map pin or cloud, plugin framework, Q&A over protocols, report schema |
| 06 | [06-audio-stt-backend.md](06-audio-stt-backend.md) | Denoising, choice of STT engine, backend stack, library design, roadmap |
| 07 | [07-architecture.md](07-architecture.md) | **The recommended architecture**: decisions, components, data model, build order |
| 08 | [08-android-app-model.md](08-android-app-model.md) | Implementation-ready phone app model: modules, interfaces, state machine, Room, WorkManager, audio threads, event schemas, manifest |
| 09 | [09-server-model.md](09-server-model.md) | Implementation-ready server model: OpenAPI, Postgres DDL with RLS, job pipeline, packages, Compose, SLOs, tests |
| 10 | [10-android-security.md](10-android-security.md) | Phone threat model (STRIDE) and security design mapped to MASVS v2 |
| 11 | [11-server-security.md](11-server-security.md) | Server, dashboard and AI-pipeline threat model mapped to ASVS 5.0, API Top 10 and LLM Top 10 |
| 12 | [12-reconciliation.md](12-reconciliation.md) | **Where 08–11 disagreed and the decision for each; takes precedence over them** |
| 13 | [13-implementation-plan.md](13-implementation-plan.md) | **Android implementation plan (US-only, English); takes precedence over 01–12** |
| 14 | [14-utility-gap-plan.md](14-utility-gap-plan.md) | Utility field-operations gap tickets (M6, draft) |
| 15 | [15-birdseye-requirements.md](15-birdseye-requirements.md) | Birdseye requirements for the app, server and dashboard, each with a test, source and status; decisions on conflicts; features derived from what is built (draft) |
| — | [skills-draft/](skills-draft/) | Draft Claude skills: `add-spatial-conditional`, `add-report-type`, `eval-geo-resolver` |

## The findings that change the plan

1. **Wake-word hardware is real, but third-party apps can't use it.** "Hey Siri" and "OK Google" run on a low-power DSP. Android exposes that DSP (Sound Trigger HAL, `HotwordDetectionService`) only to system or default-assistant apps. Our app has to listen with ordinary `AudioRecord` inside a `microphone` foreground service, and listening must start from a visible screen ("Start shift"). Android 14+ won't let a mic service start from the background or at boot. (03)
2. **Don't listen through the Bluetooth earbud mic all shift.** The earbud mic only works over HFP/SCO, which drops audio to 8 or 16 kHz call quality, cuts music, and drains the earbuds. The plan instead:
   - Listen for the wake word on the phone's built-in mic, or on a wired headset.
   - The earbud's button is an equally valid trigger.
   - After the wake word, optionally switch to the earbud mic for the recording itself; this needs a field test.
   - No app can use the hotword chips built into AirPods or Galaxy Buds. (01, 03, 04)
3. **The end word can't be the only way to stop.** Stop on whichever comes first: the end phrase plus a short silence, a silence timeout with a warning tone, a maximum length, or a button. (01, 03, 04)
4. **Laya can't extract the details.** It's a small classifier (322M/421M parameters, Apache-2.0) that picks from fixed labels and can't pull out "5 miles" or "near a lake". At most it could later sort reports by type or severity. Extraction should use a local instruction LLM with schema-constrained JSON output; LM Studio is already wired up this way in `vrec/understand.py`. The schema has no lat/lon fields, so the LLM can never invent coordinates. A separate, deterministic location engine computes the geometry. (05)
5. **"Behind me" means back along the GPS track, not a straight line.** The phone must keep a rolling location trail from before the wake word (at least 60 min or 50 km). The engine turns each phrase into a soft constraint and multiplies them, then snaps to mapped assets (power lines, transformers, water) from OSM or the utility's own GIS. The output is a pin, a cloud with 68% and 95% regions, several candidates, or "unresolved". On the map, a corridor along the road already travelled works better than a cone or circle. (05, 04)
6. **Don't denoise before speech-to-text by default.** 2025–26 studies found neural denoising raises Whisper's error rate. Keep the raw audio for STT and evidence, and use DeepFilterNet3 only on a copy for people to listen to. Good capture (the `VOICE_RECOGNITION` source at 16 kHz) matters more. (06, 03)
7. **Kannada-English narrows the STT choices.** Parakeet/Canary and Kyutai don't cover Kannada. Before choosing, test these on `testset/` plus new earbud recordings: faster-whisper large-v3 (the current engine, ported), Sarvam Saaras v4, IndicConformer, ElevenLabs Scribe and Google Chirp 3. Score number accuracy as well as word error rate. (06)
8. **The review step works against hands-free.** Read a short summary aloud and ask for "confirm" only when the system is unsure. Batch low-stakes reviews for later. **Hazard reports go out immediately marked "unconfirmed"**, never held back waiting for a tap. The AI may raise severity but never lower it. (01, 04)
9. **Transcribe on the phone first, server second.** Rural coverage and storm outages make a server round trip before review unreliable. The phone (sherpa-onnx) makes a draft, the server produces the final transcript, and everything queues offline. (01, 06)
10. **Legal risk is the most serious.** The current code stores named voiceprints (`vrec enroll`), which counts as biometric data under Illinois BIPA and Texas CUBI. Recording bystanders in all-party-consent states is a known lawsuit risk; Otter.ai is being sued on that theory. Employee location tracking needs a notice and a policy. Get legal review before any pilot. (01)
11. **The existing code is a Mac batch tool with no time alignment.** The firmware cuts out silences and the batch job joins files with 1-second gaps, so audio positions no longer match clock time. There are no tests, and the two server copies are 8/13 identical. Keep the number parser, the "check every model output against the transcript" approach, speaker splitting, the map writers, and the receiver's "reply only once safely stored" behaviour. Rebuild around a **session model on one monotonic clock**. (02)

## Recommended direction

**Product:** one vertical, one region, one report type for the first pilot, for example storm-damage or hazard reports for utility line crews. Integrate with what customers already run (Esri Field Maps / ArcGIS, work-order systems) rather than competing with it. Extract the library once a second vertical (such as construction daily logs) is actually being built. (01)

**Android app** (Kotlin + Compose):
- A foreground service with type `microphone|location`. Its states are Idle-listening → Recording → Finalising → Queued → Review → Submitted.
- Wake word: Porcupine if licensing fits (about $6k/yr, unverified; confirm with Picovoice). Otherwise sherpa-onnx keyword spotting, which is Apache-2.0.
- End word: sherpa-onnx keyword spotting plus Silero VAD.
- A 2 s buffer before the wake word, plus a rolling location trail.
- Each session is a folder holding audio, a manifest and a JSONL event log on one monotonic clock with UTC anchors.
- Room for local storage and WorkManager with tus uploads.
- Gradle modules with swappable engines and a published SDK.
- Battery: roughly 8–16% over 9 h on the phone mic. This is an estimate that needs measuring. (03)

**Server:**
- FastAPI, tusd uploads to S3-compatible storage, a Procrastinate queue, and Postgres + PostGIS.
- Login via Keycloak or Zitadel, plus row-level security per organisation.
- SSE to the open app and FCM push when it's in the background.
- MapLibre with self-hosted PMTiles for maps, and nightly Overpass extracts for overlays such as hospitals and substations. (06)

**Library layout:** a uv workspace with `fieldvoice-core` (session, event and report model, plugin registry) and the packages `-audio`, `-asr`, `-llm`, `-geo` and `-api`. Plugins cover spatial conditionals, report types, STT engines and exporters, and are loaded via entry points. Versioned JSON Schemas drive both the Kotlin and Python SDKs. The Claude skills in `skills-draft/` add new conditionals and report types, each with test cases checked against frozen map data. (02, 05, 06)

**Roadmap** (from 06; the red team's scope advice applies):

| Phase | Time | Deliverables |
|---|---|---|
| 0 | Week 0–1 | STT and wake-word bake-off on real field and earbud audio; battery test on Pixel, Samsung and Xiaomi; legal review |
| MVP | Weeks 1–6 | Session data model + tests; upload path; Android recorder with GPS trail; wake/end word; review/confirm; geo engine for "here", distance+direction and "along the road"; simple map dashboard; Docker Compose deploy |
| Pilot | Months 2–4 | On-phone drafts; Q&A over protocols (RAG with mandatory citations, refuses when not covered); overlays; status workflow; second vertical |
| Product | Months 4–9 | Multi-tenant SaaS, SDKs, published Claude skills, fine-tuning on corrected transcripts |

## Open questions to settle with real users and tests

- Which trigger works in practice for gloved crews in trucks: wake word, earbud button, or phone button?
- What do crews actually mean by "behind me"?
- Can managers read uncertainty clouds correctly?
- Is Porcupine's price acceptable, or is sherpa-onnx keyword spotting accurate enough?
- How long does the earbud SCO link take to open, and what does it cost in earbud battery?
- How good is OSM's coverage of distribution assets in the pilot region?
- HIFLD data has apparently moved behind a login; check availability.
- Legal: consent flow, voiceprints (BIPA), employee location notice, India's DPDP Act.

## Bugs found in the existing code (02)

- `translate --recheck` crashes when no conversations exist yet.
- `numbers.py` reads "two and a half lakh" as 2 and 50,000.
- The WAV `ICMT` GPS position is taken when the file ends, but the map labels it as the start.
- A failed transcription leaves a half-built folder behind.
- The default model `whisper-large-v3-mlx` isn't downloaded, and port 8765 is already in use on this Mac.
