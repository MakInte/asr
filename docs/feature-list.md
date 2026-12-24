# Feature list

2026-12-14. Everything the field-voice product does or could do, grouped by area. Terms follow [GLOSSARY.md](../GLOSSARY.md). Scope follows [ADR-0001](adr/0001-us-only-english-pilot.md): US only, US English only, no speaker identification.

**Where things stand.** M0 to M4 are built, and so is every M5 ticket that needs only code and the emulator (T5.1–T5.8, T5.16–T5.18). The tickets left are waiting on something outside the code:

| Waiting on | Tickets |
|---|---|
| Real phones or earbuds **[HW]** | T1.8 earbud route, T5.10 Samsung battery-killer flow, T5.11 battery mitigations, T5.12 media-button trigger; also the hardware attestation chains of T5.3 |
| An outside account or decision **[EXT]** | T5.9 network hardening (production domain and CA), T5.13 distribution (Play Console), T5.14 Play Integrity (after T5.13), T5.15 real FCM (Firebase project) |
| Legal review **[LEGAL]** | G5.0 sign-off: consent text, retention periods, all-party-consent states. Nobody outside the team uses the app before it |

The server's AI pipeline (STT, extraction, geo engine) and the manager dashboard have not started. The API still returns canned stub Reports.

The gap against the utility field-operations requirements (storm events, assets, the fault workflow, photos, roles, the dashboard and closeout) is in sections J (phone app) and K (server and dashboard) and ticketed as M6 in [14-utility-gap-plan.md](android-research/14-utility-gap-plan.md).

**Status key**

| Mark | Meaning |
|---|---|
| ✅ | Built (a commit on `android-app` lands it) |
| 📋 | Planned in [13-implementation-plan.md](android-research/13-implementation-plan.md) (ticket in brackets) |
| 🔭 | Planned as scope only, or named in the research but not ticketed |
| 💡 | New idea, not in any plan yet |

---

## Part 1 — The feature list

The middle column explains each feature in everyday terms.

### A. Shift and capture (phone)

| Feature | In plain words | Status |
|---|---|---|
| Visible "Start shift" / "Stop shift"; listening never starts from the background, at boot or remotely | The phone only listens after the worker presses Start. Nobody else can switch it on, and it doesn't turn itself on. | ✅ T1.7, T2.7 |
| Foreground service (`microphone\|location`) with an ongoing notification and Stop action | While a shift is on, a notification stays on screen, so the worker always knows the app is listening and can stop it from there. | ✅ T1.7 |
| Record from an app button or a notification action | A Report can also be started with a tap, not only by voice. | ✅ T1.7 |
| "Faults near me": nearby faults plotted around the worker (red triangles open, green circles fixed), nearest first, kept for offline use; report a fault here, start work, mark fixed | The worker sees what is broken around them, even without signal, and updates it from the truck. No map tiles yet: a base map needs a map server the utility hosts (T6.39). | ✅ T6.12 (no base map) |
| Approach alert: an earcon and "Downed wire, about 500 feet ahead" near an open fault ahead, once per fault per shift, silent in quiet mode | The phone warns the worker as they drive toward a known hazard. | ✅ T6.14 (JVM tested, not driven on a device) |
| 16 kHz mono capture (`VOICE_RECOGNITION`), one `AudioRecord` per audio epoch, with clock anchors | Records speech at a quality suited to speech recognition, and keeps exact timing for every recording. | ✅ T1.3 |
| RAM-only pre-roll ring buffer (8.19 s ring, at most 2 s ever saved, 0.5 s by default) | The phone holds the last few seconds of sound in memory, never on disk, so the start of a sentence isn't cut off. Only half a second is kept when a Report starts. | ✅ T1.2 |
| Zero-run, route-change and silencing detection | Notices when the microphone goes dead, switches to another mic, or is muted by the phone. | ✅ T1.3 |
| 30 s FLAC chunks with crash recovery (MediaCodec backend, encoder self-test) | Audio is saved in small compressed pieces, so a crash loses at most a few seconds. | ✅ T1.4 |
| Session package on disk: manifest, chunks, `events.jsonl`, trail slice; idempotent sealer | Each recording is stored as one bundle: the audio, where the worker was, and what happened, with a summary file listing it all. | ✅ T1.6 |
| Full state machine: Off / IdleListening / Recording / Finalizing / Paused, table-driven | Clear rules for what the app is doing at any moment (off, waiting, recording, finishing, paused), so it can't get confused. | ✅ T2.1 |
| Recording length cap (5 min default, 15 min compiled maximum) | A recording stops by itself after 5 minutes so it can't run forever by accident. | ✅ T2.1 |
| Wake phrase starts a Session, with pre-roll | Saying "okay Rscribe" starts a Report, hands-free ("okay field voice" still works for one release). | ✅ T3.2, T7.10 |
| Layered stop: end phrase + short silence, silence timeout with warning tone, length cap, button | A recording ends when the worker says "stop recording", goes quiet for a while (after a warning beep), hits the time limit, or presses a button. | ✅ T3.3 |
| Earcons and haptics for start, stop, confirm, error | Short sounds and vibrations tell the worker what's happening without looking at the phone. | ✅ T3.4 |
| Interruptions: phone call, other app taking the mic, headset unplugged | Handles a phone call or another app using the mic sensibly, without losing what was recorded. | ✅ T3.5 |
| Hazard button and spoken "urgent" hint | Saying "this is urgent" or pressing the Hazard button marks a Report as urgent, so it's sent first. | ✅ T3.6 |
| Earbud mic option (opens SCO on trigger, tags the route in the manifest) | Lets the worker speak through Bluetooth earbuds instead of the phone's mic. | 📋 T1.8 [HW] |
| Headset media-button trigger (off until the security test passes) | Start a Report by pressing the button on the earbuds, if it proves safe. | 📋 T5.12 [HW] |
| Process death, reboot and airplane-mode recovery | If the phone kills the app, restarts or loses signal, nothing recorded is lost and work picks up where it left off. | ✅ T2.9 |

### B. Wake word and end word

| Feature | In plain words | Status |
|---|---|---|
| Pluggable keyword engine (`wakeword-api`) | The part that listens for trigger phrases can be swapped for a different one later. | ✅ T1.9 |
| sherpa-onnx keyword spotter that logs detections only (timestamp, keyword, score), never audio | Recognizes trigger phrases on the phone itself. It writes down only that a phrase was heard, never the sound. | ✅ T1.9 |
| Host replay of WAV fixtures, with a false-accepts-per-hour report | Plays test recordings to the phrase detector to count how often it wrongly thinks it heard a phrase. | ✅ T1.9 |
| Keyword sets per state (wake, end, "urgent", "confirm", "cancel", "change"); phrases provisional until M1 data | The app listens for different phrases depending on what it's doing, such as "stop recording" while recording or "yes confirm" during review. | ✅ T3.1 |
| Silero VAD for end of speech, and gated listening | Detects when someone is actually speaking, so the app knows when the worker has finished talking. | ✅ T3.1, T3.3 |
| Fixture replay suite as a release gate | A set of test recordings every new version must pass before it ships. | ✅ T3.7 |
| Porcupine as an alternative engine, chosen from M1 data | A commercial phrase detector we might switch to if real-world tests show it works better. | 🔭 waits on M1 hardware data |

### C. Context logged with each Session

| Feature | In plain words | Status |
|---|---|---|
| Rolling location trail with odometer, Douglas–Peucker thinning, boot-boundary slicing | The phone keeps a short history of where the worker has been, stored compactly. | ✅ T1.5 |
| 30–60 s fixes while idle, 1 Hz while recording; keeps max(90 min, 50 km) | Checks location now and then while waiting and every second while recording, and keeps the last 90 minutes or 50 km. | ✅ T1.5 |
| Time anchors so audio, trail and events share one monotonic clock | Audio and location are lined up to the same clock, so "here" in a recording matches the right place on the map. | ✅ T1.1 |
| Trail upload in batches | The location history is sent to the server with the Report. | ✅ T2.6 |
| Heading, speed, motion state (driving / walking / stopped) for "behind me" | Knowing which way the worker faces and whether they're driving, so phrases like "behind me" can be placed on a map. | 🔭 research 05 |
| Barometer and activity recognition as extra location context | Extra phone sensors that could make locations more accurate. | 💡 |

### D. Sync and storage

| Feature | In plain words | Status |
|---|---|---|
| Encryption at rest (Keystore → Tink keyset → key per Session), SQLCipher database | Everything stored on the phone is encrypted, with a separate key for each recording. | ✅ T2.2 |
| Room storage with compare-and-set Session lifecycle and migration tests | The phone keeps a reliable list of every recording and where it is in the process (recorded, sending, sent). | ✅ T2.3 |
| Enrolment and auth | Each phone is registered to the organization and the worker signs in. | ✅ T2.5 |
| Resumable chunk uploader, runs in the service during a shift, WorkManager as fallback | Sends recordings to the server in pieces, and carries on where it stopped if the signal drops. | ✅ T2.6 |
| Hazard fast path: urgent Sessions upload first | Urgent Reports jump the queue. | ✅ T3.6 |
| Signed manifest (phone) and signed finalize receipt (server), receipt key pinned at enrolment | The phone signs each recording so the server knows it's genuine, and the server signs a receipt so the phone knows it really arrived. | ✅ T5.4 |
| Crypto-shred of local audio after a verified receipt; never deletes an un-acked Session (replaces the seven-day rule) | Once the server confirms it has a recording, the phone's copy is made permanently unreadable. Nothing is deleted before that confirmation. | ✅ T5.5 (retention period set by G5.0) |
| Hardened mode on API 35+: Session keys wrapped to an unlock-only key and the org's upload key; chunks upload as ciphertext and the server test-decrypts before the receipt | On newer phones, recordings stay encrypted all the way to the server, and can't be played back on a locked phone. | ✅ T5.7, T5.8 |

### E. Review and confirmation

| Feature | In plain words | Status |
|---|---|---|
| Stub report endpoint returning canned `ReportDraft` fixtures | A stand-in server that returns sample Reports, so the app can be built and tested before the real AI exists. | ✅ T4.1 |
| Confirmations and revisions endpoints (history is kept, never overwritten) | The server records every confirmation and correction, and keeps the full history. | ✅ T4.1 |
| Result fetch, with a content-free push message to wake it | The phone collects the finished Report from the server. A notification nudges it to check, but carries no details itself. | ✅ T4.2 (20 s poll until real FCM) |
| Real FCM push (Firebase project, server sender, token deleted on sign-out) | Turning on Google's real notification service so results arrive instantly. | 📋 T5.15 [EXT] |
| Voice review dialog: confirm, change, cancel | The app reads the Report back and the worker answers by voice: confirm it, change something, or cancel it. | ✅ T4.3 |
| Text-to-speech read-back | The phone speaks the Report aloud. | ✅ T4.4 |
| Revision outbox that works offline | Corrections made without signal are saved and sent later. | ✅ T4.5 |
| On-screen review and edit | The worker can also check and fix a Report on the screen. | ✅ T4.6 |
| Hands-free end-to-end flow (scripted emulator run against the dev stack) | An automatic test that runs a whole shift: wake phrase, Report, upload, read-back, confirm, with no hands. | ✅ T4.7 |
| Draft transcript shown on the review screen until the server's arrives | The phone shows its own rough text of what was said while waiting for the server's better version. | ✅ T5.17 |
| Batch low-stakes reviews for later; read back aloud only when unsure | Ask the worker to check only the Reports that need it, and save minor ones for later. | 🔭 research 04 |

### F. Server and AI (separate server plan)

| Feature | In plain words | Status |
|---|---|---|
| FastAPI, Postgres 18 + PostGIS with row-level security, Garage object store | The server, its database (with built-in map support) and file storage. Each organization can only see its own data. | ✅ T2.4 |
| OpenAPI v1 with a contract test that no operation can start capture | A written specification of everything the server can do, with a check that nothing in it can turn on a phone's mic. | ✅ T0.7 |
| Schemas for events, trail, manifest, session-open, review bundle, draft transcript, phone metrics | Agreed formats for every piece of data exchanged between phone and server. | ✅ T0.5, T5.17, T5.18 |
| Speech-to-text engine chosen from a bake-off on real earbud audio | Picking the best service for turning speech into text, by testing them on real field recordings. | 🔭 research 06 |
| Draft on-device transcript (sherpa-onnx, after the Session ends, never on the idle stream), uploaded as `draft.json`; the server stores it but doesn't extract from it | The phone makes its own rough transcript of each finished Report. The server keeps it for reference but doesn't rely on it. | ✅ T5.16, T5.17 |
| Schema-constrained extraction (type, severity, distance, direction, landmarks) | AI pulls the key facts out of what was said (what, how serious, where) into fixed fields. | 🔭 research 05 |
| Deterministic geo engine: pin, cloud with 68% / 95% regions, several candidates, or "unresolved" | Works out where the problem is. Shows an exact pin, an area of likely locations, several options, or says it can't tell. | 🔭 research 05 |
| "Behind me" resolved along the GPS trail, not a straight line | "Two hundred feet behind me" is measured back along the road the worker travelled. | 🔭 research 05 |
| Snap to mapped assets (OSM, utility GIS) | Places a Report on the nearest known pole, transformer or street from existing maps. | 🔭 research 05 |
| Severity can be raised by the AI, never lowered | The AI may treat something as more serious than the worker said, never less. | 🔭 research 01 |
| Question answering over the customer's own protocols (RAG, mandatory citations, refuses when not covered) | Workers can ask questions about their company's rules and get answers that cite the source, or "not covered". | 🔭 research 05 |
| Optional denoised copy for human listening only; raw audio goes to STT | A cleaned-up copy of the audio that's easier for people to listen to. | 🔭 research 06 |
| Faults (HazardFlags): file a red pin, list faults within 5 miles, status `reported → assigned → in_progress → remediated → verified` (+ cancelled, duplicate) with who, when and where for each move; identifier and resolver both credited; a confirmed hazard Report files its fault | A shared list of problems in the field that every crew can see, each one moving from reported to fixed to checked, with a record of who did what. The permission table uses today's four roles until the utility confirms its own. | ✅ T6.5 (faults only), T6.6, T6.13 |
| Duplicate check: an open fault of the same type within 150 ft asks "Add to the existing report?" | Stops two crews reporting the same downed wire twice. | ✅ T6.37 |

### G. Manager dashboard (not started)

| Feature | In plain words | Status |
|---|---|---|
| Live map of Reports with pins and uncertainty clouds | A map showing every Report, with a shaded area where the location isn't exact. | 🔭 research 04 |
| Report list with status workflow (new → acknowledged → dispatched → resolved) | A list of Reports that managers move through stages until each is dealt with. | 🔭 |
| Critical-load overlays (hospitals, prisons, substations) | Shows sensitive sites on the map so nearby problems stand out. | 🔭 research 05 |
| Playback of the audio with transcript and trail | Listen to a Report while reading its text and seeing where the worker was. | 🔭 |
| Revision history per Report | See every change made to a Report and who made it. | 🔭 |
| Export: CSV, GeoJSON, KML, GPX | Download Reports as spreadsheets or map files. | 🔭 (existing map writers in `legacy/`) |
| Push to Esri Field Maps / ArcGIS or a work-order system | Send Reports straight into the mapping or job systems customers already use. | 🔭 research 01 |

### H. Security, privacy and compliance

| Feature | In plain words | Status |
|---|---|---|
| Structural baseline: pre-roll never serialisable, no remote start | Built so the few seconds of memory audio can never be saved by mistake, and nobody can start recording remotely. | ✅ T1.2, T0.7 |
| Logging hygiene and screen policy | The app's internal logs never contain what was said, and sensitive screens can't be screenshotted. | ✅ T2.10 |
| DPoP-bound tokens at Keycloak and on every API call | Sign-in passes only work from the phone they were issued to, so a stolen pass is useless. | ✅ T5.1, T5.2 |
| Key attestation checked at enrolment | When a phone registers, the server checks it's a genuine, unmodified phone running our app. | ✅ T5.3 (emulator chain; Pixel and Samsung chains [HW]) |
| Play Integrity as a signal (never blocks a hazard Report) | Google's check that the phone and app haven't been tampered with. A failed check flags a Report but never blocks a hazard. | 📋 T5.14 [EXT] |
| Network hardening: TLS 1.2+, Certificate Transparency, CA-level pins | The app only talks to our real server over secure connections, so it can't be tricked into sending data elsewhere. | 📋 T5.9 [EXT] |
| Hardened upload mode (API 35+) | Recordings stay encrypted from the phone to the server (see section D). | ✅ T5.7, T5.8 |
| App lock on content screens (voice confirm and cancel still work while locked) | Viewing Reports needs the phone's PIN or fingerprint after a few idle minutes. Voice confirm still works. | ✅ T5.6 |
| Private distribution via Managed Google Play, models in the signed app | The app is installed only on the organization's phones through Google Play, not public. | 📋 T5.13 [EXT] |
| Consent notice and location notice shown in onboarding | Before the first shift, the worker reads and accepts what's recorded and why. | ✅ T2.8 (notice text is a draft until G5.0) |
| Per-state all-party-consent behaviour (extra cue or disabled) | In US states where everyone in a conversation must agree to recording, the app behaves differently. | 📋 G5.0 [LEGAL] |
| Retention policy per organization, with automatic deletion | Each organization decides how long recordings are kept, and they're deleted automatically after that. | 🔭 (phone side ✅ T5.5; periods from G5.0) |

### I. Platform and developer features

| Feature | In plain words | Status |
|---|---|---|
| Tool configuration (trigger phrases, Report types, extra context) | Set the app up for a particular kind of work by choosing its phrases and Report types. | 📋 08 |
| Pack on the server (Report types, spatial phrases, map data, exporters) | An add-on for one industry: its Report types, map data and export formats. | 🔭 |
| Claude skills: `add-spatial-conditional`, `add-report-type`, `eval-geo-resolver` | Ready-made instructions that help an AI assistant add new Report types or location rules. | 🔭 `skills-draft/` |
| Battery bench sampler and export | A special test build that measures how much battery a shift uses. | ✅ T1.10 |
| Observability: end of speech → result latency (phone and API), upload queue lag, battery % per shift, to an OpenTelemetry collector | Measures how long Reports take to come back, how long uploads wait, and battery use per shift, with no recording content. | ✅ T5.18 |
| Report a problem to support, with support's replies in the app | A "Report a problem" button sends what the worker writes, the app version, a cleaned-up recent log and how many uploads are waiting. Never recordings, transcripts or locations. Support answers from the admin tool and the reply shows in the app. | ✅ T6.21 |
| Samsung battery-killer onboarding | Walks Samsung users through settings so the phone doesn't shut the app down to save battery. | 📋 T5.10 [HW] |
| Battery mitigations (energy-gated keyword spotting), only if M1 measures over 15 % per shift | Ways to save battery, such as listening less when the phone is face-down. Only built if the battery tests show a problem. | 📋 T5.11 [HW] |
| Remote wipe and `device_revoked`; reproducible builds and SBOM gates | Erasing a lost phone's data remotely, and checks that the app we ship is exactly the code we wrote. | ✅ T8.19 (the wipe needs the phone to come online; untested on a real phone) |

### J. Gap against the utility field-operations requirements: phone app

Checked against the code on 2026-12-14. Every item is ticketed in [14-utility-gap-plan.md](android-research/14-utility-gap-plan.md) (M6). Server and dashboard items are in section K.

2026-12-17: [15-birdseye-requirements.md](android-research/15-birdseye-requirements.md) restates every item as a testable requirement (APP-, SRV-, WEB-, INT- IDs) with its source in the Birdseye planning material, proposes decisions D1–D14 where a requirement conflicts with the current plan (React Native or Flutter, public store listings, noise cancellation, Mapbox, the six roles, Spanish), and adds the rows marked M6e in J and K.

#### Partial

| Feature | Where it stands | Status |
|---|---|---|
| Sign in with no network | A worker who is already signed in keeps working, because tokens are stored and uploads queue. A first sign-in needs a connection. Not tested on a device. | 📋 T6.1 [HW] |
| Review, edit and approve | The phone's review, edit and approve screens are built (T4.3–T4.7), but against canned stub Reports, because the server has no real speech-to-text yet (section K). | 📋 T6.2 [EXT] |
| Fault pin to the server | A location-stamped hazard Report reaches the server, and the review screen draws one Report's pin (T4.6, no tile style set). There is no red fault pin, no fault map, and no way to load nearby faults. | 📋 T6.12 |
| Rugged usability | Large screens and 72 dp targets, a home-screen widget, notification actions and hands-free capture. Nothing has been checked for glare, gloves or contrast. | 📋 T6.3 [HW] |
| App updates | CI runs on GitHub. The appliance serves a signed build (`birdseye app import`), and the app offers, downloads and installs it after the shift. Play and MDM delivery (T5.13) wait on accounts. | ✅ T8.11, 📋 T5.13 [EXT] |

#### Doesn't exist

| Feature | Where it stands | Status |
|---|---|---|
| iOS and the app stores | No iOS app and no store listing work. | 📋 T6.29 [EXT] [HW], T6.30 [EXT] |
| Biometric login | The app lock (T5.6) accepts a fingerprint for content screens. Signing in again can use a passkey with the fingerprint, on top of the password (T6.8, T8.8). | ✅ T6.8, T8.8 |
| Noise cancellation | None. Capture uses `VOICE_RECOGNITION` (AEC only during the read-back, T4.4). | 📋 T6.9 |
| Photos | No camera permission, annotation or before/after capture. | 📋 T6.10, T6.11 |
| Fault workflow | No status flow (reported → assigned → in progress → remediated → verified), no red and green fault pins, no nearby-fault loading, no audible approach alert. The server enforces the status rules (section K, data model). | 📋 T6.12, T6.13, T6.14 |
| Alerts from other crews | No roadblock or flooding notifications. | 📋 T6.15 |
| Forms and guides | No asset-anchored reporting, damage checklists, severity forms, how-to downloads or ETR timers. | 📋 T6.16–T6.19 |
| Closeout | No sign-off or "safe to re-energize" checklist. | 📋 T6.20 [EXT] |
| Issue reporting to support | None. | 📋 T6.21 |
| Mutual-aid onboarding and briefing (M6e) | No short-lived enrolment for visiting crews, no spoken safety briefing, no pre-job briefing. | 📋 T6.35 |
| Duplicate faults and offline map (M6e) | No "add to existing report?" prompt; the map isn't available offline. | 📋 T6.37, T6.39 |

### K. Gap against the utility field-operations requirements: server and dashboard

Checked and ticketed as in section J. The matching requirements are 15 §4 (server), §5 (dashboard) and §6 (integrations).

#### Partial

| Feature | Where it stands | Status |
|---|---|---|
| Speech-to-text | The confirm and revise endpoints exist and keep history, but each transcript comes from canned fixtures, not a real speech-to-text engine. | 📋 T6.2 [EXT] |
| Roles | The server reads roles from the token and recognises four: `field_worker`, `supervisor`, `admin`, `auditor`. None of the six requested roles are modelled. | 📋 T6.4 [EXT] |
| Data model | `Session`, `Report`, `Device`, `Org` and `User` exist. `StormEvent`, `Asset`, `HazardFlag`, `Crew` and `WorkOrder` don't. | 📋 T6.5, T6.6 |
| Customer sign-in, MFA, SCIM, audit export, retention (M6e) | Keycloak and a hash-chained audit log exist. No brokering to the customer's identity provider, MFA policy, SCIM, SIEM export, break-glass or server-side retention. | 📋 T6.42 [EXT], T6.46 |

#### Doesn't exist

| Feature | Where it stands | Status |
|---|---|---|
| Feature flags (RC files) and setup tool | Server settings are environment variables only. No way for an administrator to enter circuit names, asset IDs, damage codes or materials. | 📋 T6.25, T6.32 (M6e) |
| Asset import | No importer for GeoJSON, Shapefile or CSV, and no OSM seed. | 📋 T6.26 [EXT] |
| Exports and reports | No CSV, GeoJSON, KML or Shapefile export; no faults by area or by user; no storm summary PDF. | 📋 T6.27 |
| OMS and ERP | No outbound webhooks, no inbound bridge from the OMS (M6e), no ERP work. | 📋 T6.28, T6.33 [EXT] |
| Web dashboard and map layers | No web dashboard or fault map; no critical-load, customer-count, weather or prison layers; no patrol zones. | 📋 T6.22–T6.24 |
| Lessons learned (M6e) | No comparison of AI transcripts with workers' corrections, no accuracy report, no 90 % accuracy gate. | 📋 T6.31 |
| Smart prioritization (M6e) | No ranking of work by customers affected, critical loads, circuit hierarchy and repair time. | 📋 T6.34 |
| Nearby crews (M6e) | No crew positions on the dashboard. | 📋 T6.36 [LEGAL] |
| Storm drill and simulated data (M6e) | No simulated storm to demo or rehearse with. | 📋 T6.38 |
| Logistics and coverage (M6e) | No material totals per storm, no patrol coverage, no restoration KPIs. | 📋 T6.40, T6.41, T6.43 |
| Drone input and gas restoration (M6e) | No aerial imports; no gas workflow. | 📋 T6.44, T6.45 [EXT] |

Business items (demo method, website, data sheet) are neither app nor server work: 📋 B6.1–B6.3.

---

## Part 2 — Ideas for more features

Each idea notes what it builds on and what to watch out for. Ordered roughly from cheapest and safest to biggest and riskiest within each group.

Desk research for ideas 2, 10, 12, 14, 15, 26, 33, 34 and 42 is in [feature-research/](feature-research/README.md), with a verdict for each.

### Field worker experience

1. **Quick tags by voice.** After a Report, say "tag it: downed line, road blocked" to add structured tags without a full dialog. Builds on the Tool keyword sets (T3.1). Cheap.
2. **Photo attach.** One tap, or "take photo", attaches a picture to the open Session and stamps it with the same clock and location. Likely the single biggest gain in report quality for crews. Needs a policy for faces and licence plates (see idea 15).
3. **"Same as last" and duplicate hints.** If a Report lands within a few hundred feet of an open one, offer "add to existing" instead of creating a second one. Server-side check, one spoken yes/no.
4. **Dictated follow-ups.** "Update the last report: crew on site" appends a Revision without a new Session.
5. **Shift handoff note.** At "Stop shift", the app reads back a short summary (Reports filed, anything still unconfirmed) and offers to record a handoff note for the next crew.
6. **Glove and loud-truck modes.** Large-target UI, volume and earcon profiles for loud cabs, and an automatic "listen on the wired headset" preference when one is plugged in.
7. **Quiet mode.** Haptic-only feedback for places where beeps are unwelcome (inside a customer's property, a night call-out).
8. **Wear OS companion.** A watch tile with Start/Stop, the open-Report count, and a confirm/cancel tap for the review dialog. Avoids reaching for the phone. Large work, so after the pilot.
9. **"Where I've been" map.** A small map of the shift trail and Report pins so crews can see what they've already covered. Reuses the stored trail.
10. **Safety check-in.** If a worker is silent and stationary longer than a set time during a hazard job, prompt with an earcon, then escalate to a supervisor if there's no answer. Strong selling point, but it is a location-tracking feature, so it needs its own notice, an opt-in and legal review.

### Capture quality

11. **Noise-profile selection.** Choose gain and VAD sensitivity from a short ambient-noise probe at shift start. Test with the fixture suite before enabling.
12. **Per-device wake-word tuning.** A 30-second enrolment to adjust keyword thresholds. This is not speaker identification and keeps no voiceprint, but check with legal that it can't be read as biometric data before building.
13. **Spoken-number guard.** Read numbers, distances and units back ("fifteen feet, one five?") whenever extraction is unsure, because the research flags number accuracy as the main STT risk.
14. **Bystander-safe capture.** Detect speech that isn't from the person nearest the mic (level and direction cues only, no speaker ID) and trim or flag it for review. Lowers the all-party-consent risk.
15. **Automatic redaction.** Mask phone numbers, names and addresses of private individuals in transcripts and exports unless the Report type needs them.

### Reports and intelligence

16. **Report templates per Tool.** A utility crew gets storm-damage, pole, transformer, vegetation and wire-down templates; a construction vertical gets daily-log, delay, safety-observation and RFI templates. The questions the dialog asks come from the template.
17. **Auto-severity with explanation.** Show managers why a Report got its severity (matched phrase, nearby critical load, wire down plus road). Makes the "AI may only raise severity" rule visible.
18. **Cluster and storm view.** Group Reports that look like one event (same circuit, same tree line) into a merged incident with a count. Also feeds restoration planning.
19. **Daily digest.** An end-of-shift summary per crew and region, emailed or posted to chat, built from confirmed Reports only.
20. **Trend and recurrence.** Flag locations with repeated Reports (the same pole three times in a month). Needs history, so after the pilot.
21. **Natural-language dashboard search.** "Show wire-downs near hospitals since Tuesday." Constrain the model to a query builder over a fixed schema so it can't invent data.
22. **Offline protocol Q&A.** Cache the customer's protocols on the device so "what's the clearance for a 12 kV line?" works with no signal. Always cites the section, otherwise says "not covered".
23. **Pre-job briefing.** At shift start, read out open hazards near the day's job sites. Read-only, so it doesn't conflict with the no-remote-start rule.
24. **Voice work-order lookup.** "What's the next job?" reads from the customer's work-order system. Needs the integration first.

### Evidence and compliance

25. **Evidence pack export.** One signed zip per Report: audio, transcript, Revision history, trail, photos, hashes and the signed receipt. Useful for insurance, regulators and disputes.
26. **Tamper-evident audit log.** Hash-chain the server's audit events and anchor the head in an Object Lock bucket (research 12, open question 4).
27. **Consent receipts.** Record, per worker, which notice version they accepted and when.
28. **Retention dashboard.** For admins: what's stored, for how long, and what auto-deletes next week, with a legal-hold flag that suspends deletion.
29. **Data subject requests.** An admin tool to find, export and delete everything about one person.

### Integrations

30. **Esri ArcGIS / Field Maps writer.** First integration to build, because the research names it as what customers already run.
31. **Work-order and outage systems.** Create a ticket from a confirmed Report (ServiceNow, Maximo, a utility OMS). Provide a generic webhook first.
32. **Chat alerts.** Post hazard Reports to Slack or Teams with a map snapshot and an acknowledge button.
33. **Weather overlay.** NWS alerts and radar behind the Report map, with conditions (wind, rain) attached to each Report automatically.
34. **Public data layers.** Transmission lines and substations (HIFLD, with the availability caveat in the research), PHMSA pipelines, OSM power assets.
35. **Webhooks and an export API.** Let customers pull confirmed Reports into their own tools without a custom integration each time.

### Platform and business

36. **Second vertical: construction daily log.** Already the reason for the 15 minute cap. The first proof that the Tool/Pack split works.
37. **Admin console.** Manage Tools, keyword sets, Report types, devices, enrolment and a kill-switch for lost devices, without a developer.
38. **Fleet health.** Per-device battery use, last upload, queue depth and app version, with a "needs attention" list for supervisors. The phone already exports battery per shift and queue lag (T5.18), but without a device id, so this needs a decision on per-device metrics.
39. **Staged keyword rollouts.** Ship a new wake-phrase set to 5% of devices first and watch false accepts and misses before wider release.
40. **Learning from corrections.** Use confirmed transcript corrections to improve domain vocabulary (equipment names, local street names). Start with a custom vocabulary list, not fine-tuning. Needs consent and a retention rule.
41. **Other locales.** Out of the pilot per ADR-0001, but keep locale as data in the keyword and TTS layers so adding Spanish later isn't a rewrite.
42. **iOS app.** Background microphone limits are much stricter on iOS, so the visible-start wake-word approach is harder. Research it separately before promising anything.

### Highest-value picks

If only a few ideas make it in, these move the pilot most for the least risk:

1. **Photo attach (2)**, because a Report with a picture is far more useful to a manager.
2. **Report templates per Tool (16)**, because it makes the second vertical a configuration change.
3. **Evidence pack export (25)** and **consent receipts (27)**, because they make the legal gate easier to pass.
4. **Spoken-number guard (13)**, because it addresses the known weak spot in the pipeline.
5. **Esri and webhook integration (30, 35)**, because adoption depends on fitting the tools customers already run.

---

## Open questions that decide scope

The research in [feature-research/](feature-research/README.md) proposes an answer to the first, second and fourth: photo attach in, minimal (02-15); lone-worker safety out of the pilot (10); ideas 12 and 14 stay inside ADR-0001 if built as described, with questions for counsel (12-14).

- Is photo attach in or out of the pilot? M4 shipped without it, so adding it now means a manifest schema change on both phone and server; decide before G5.0 closes.
- Does the pilot customer want lone-worker safety (idea 10)? It changes the legal and notice work.
- Which integration does the first pilot customer actually use? That decides idea 30 versus 31.
- Do any ideas conflict with ADR-0001 (no speaker identification)? Ideas 12 and 14 are written to stay inside it, but legal should confirm.
