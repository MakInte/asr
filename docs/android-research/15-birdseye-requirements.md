# 15 — Birdseye requirements: phone app, server and dashboard

Status: draft 2026-12-17. This page turns the Birdseye planning material into testable requirements for the phone app, the server and the web dashboard. It also lists features that follow from things already built. Tickets for the requirements are in [14-utility-gap-plan.md](14-utility-gap-plan.md) (M6), which this page extends with T6.31–T6.46. Terms follow [/GLOSSARY.md](../../GLOSSARY.md), and scope follows [ADR-0001](../adr/0001-us-only-english-pilot.md) unless a decision in §2 says otherwise.

## 1. Sources and how to read this page

| Code | Source | What it contributes |
|---|---|---|
| **R** | `RAID - BirdsEye.xlsx`, Sheet1 (97 requirement rows, design and test columns empty) | The main requirement list. Each row below quotes or closely paraphrases one or more RAID rows |
| **RS** | `RAID - RScribe.xlsx` | Identical to R plus one section, "Constant lessons learned": compare the AI transcript with the user-corrected text to measure accuracy and improve the model |
| **ON** | `BirdsEye One Note.one`, sections "Storm Assessment and Remediation notes", "GIS info", "Gas Application", "Competition", "SBIR/STTR Submission" | A 12-week build order, mutual-aid onboarding, smart prioritization, drone and aerial inputs, OSM power-grid extraction, the gas-restoration workflow, and the buyer's audit expectations (SOC 2, NERC CIP) |
| **P** | `SBIR STTR pitch Technical Promise and DOE support-All.docx` (the 2_5 version is a subset) | Accuracy targets, the role table, security controls, service-level objectives, the settings layers and integrations |
| **S** | `Fault Detection and Resolution.jpg` | One crew identifies a fault along a road (red X), and a crew coming from the other direction resolves it (green "Fault resolved") |
| **T8** | `FY26-Phase-I-Topics.pdf`, Topic 8 (CESER) | Electric, oil and natural gas systems; situational awareness, operational readiness, restoration after disruption |

The `Ilumig` folder holds expense records and a bank statement. It contains no product requirements and is not used here.

**Requirement IDs.** `APP-` for the phone app, `SRV-` for the server, `WEB-` for the web dashboard, `INT-` for integrations, `OPS-` for delivery and operations, `BIZ-` for business work. Each requirement gives the behaviour, a test that shows it is met, its source, its status in code on `android-app` (head `a8228db`, 2026-12-16), and its ticket.

**Status.** ✅ met in code · ◐ partly met (the gap is stated) · ✗ nothing meets it yet.

**Numbers.** Where a source gives a number (15-minute ETR warning, 90 percent accuracy, 5-minute map latency), it is used as written. Where it gives none, this page proposes a default, marked *(default)*. Every default is an org setting (SRV-CFG-1) unless the row says otherwise.

## 2. Decisions on requirements that conflict with the current plan

Some requirements contradict decisions already taken in [12-reconciliation.md](12-reconciliation.md), [13-implementation-plan.md](13-implementation-plan.md) or the feature research. Each one below gives the proposed decision. **These are proposals until the team confirms them**; until then, 12 and 13 still apply.

| # | Requirement (source) | Conflicts with | Proposed decision |
|---|---|---|---|
| D1 | One codebase for iOS and Android with React Native (Expo) or Flutter (R) | M0–M5 are built in native Kotlin. The capture service, wake word, pre-roll and Keystore code would need native modules under either framework | **Keep native Android.** Build iOS as a separate native Swift app on the shared JSON schemas and OpenAPI, as [42-ios-app.md](../feature-research/42-ios-app.md) recommends. The aim behind the requirement (one feature set, offline storage, camera and GPS on both platforms) is kept as APP-PLT-1 to APP-PLT-3 |
| D2 | Offline sync with PowerSync, WatermelonDB or PouchDB/CouchDB (R) | Room with SQLCipher, an in-house resumable uploader and a revision outbox are built | **Requirement restated as behaviour** (APP-OFF-1 to APP-OFF-3). No library change |
| D3 | Listed on the Apple App Store and Google Play (R) | R11: private distribution through Managed Google Play, because a public listing likely falls under Play's stalkerware policy | **Private listings for the pilot**: Managed Google Play, and an Apple custom app through Apple Business Manager. Both are store listings that IT departments install from. A public listing only after legal review |
| D4 | Noise cancellation on the recorded audio (R) | Research 06: neural denoising before speech-to-text raises the word error rate | **Requirement restated as an accuracy target** (APP-CAP-2, SRV-ASR-2). Raw audio goes to speech-to-text. A denoised copy is made only for people to listen to. Android's `NoiseSuppressor` is turned on only where T6.9 measures that it doesn't hurt |
| D5 | Web dashboard in React/Next.js with Mapbox GL or Leaflet (R) | Research 06: MapLibre with self-hosted PMTiles | **React with MapLibre GL JS.** MapLibre is the open-source fork of Mapbox GL JS and keeps its API. Mapbox GL JS v2 and later needs a Mapbox account and licence. Leaflet, used in the prototype, needs plugins to draw tens of thousands of points smoothly, while MapLibre draws them with WebGL. Next.js is optional |
| D6 | Six roles: Storm Assessment, Storm Restoration, Substation Inspections, Asset Management, Tech Services, COM & Control (R) | The code knows four roles. The pitch's table has seven permission roles | **Two separate axes.** A *permission role* says what a person may do: field technician, crew lead, operations analyst, supervisor, tenant administrator, security auditor, plus the device's service identity (P). A *work function* is one of the six R roles. It picks the Tool, templates, checklists and dashboard views a person gets. A *territory* limits where they may see data (P). This answers 14's Q1 except the final permission table, which the pilot utility confirms |
| D7 | Speech in English and Spanish (P, question 2) | ADR-0001: US English only | **English only for the pilot.** Keep locale as data (feature-list idea 41). The pitch must not claim Spanish until a Spanish test set has been run |
| D8 | Mutual TLS with a per-device X.509 certificate (P) | R5 and T5.1: DPoP-bound tokens plus key attestation, no mTLS | **Requirement restated** as "a hardware-bound credential per device that can be revoked on its own" (SRV-SEC-4). DPoP plus attestation meets it. Fix the pitch's architecture text to match |
| D9 | Resumable uploads with the tus protocol (P) | The built uploader uses its own chunk protocol (`PUT/HEAD /sessions/{sid}/chunks/{seq}`) | **No change.** The requirement is resumable, verified uploads, and those are built |
| D10 | Publish the latest updates to GitHub (R) | Sideloaded APKs bypass Managed Play and MDM | **Source and release notes go to GitHub**; CI builds there. Apps reach phones only through Managed Play, Apple Business Manager or the customer's MDM (OPS-REL-1, OPS-REL-2) |
| D11 | Upload photos from the phone's gallery (R) | [02-15](../feature-research/02-15-photo-attach-and-redaction.md): in-app capture only, because gallery files have editable time and location and sit unencrypted elsewhere | **In-app capture for the pilot.** Gallery import comes later, and imported photos are marked "imported: time and place not verified" and placed by the worker's pin, never by EXIF (APP-PHO-6) |
| D12 | Critical-care and chronic-condition residential customers as a map layer (R) | No rule yet covers health-related customer data | **A restricted layer.** Supervisors and COM & Control see premises. Field roles see counts per feeder or zone, and premises only on an assigned WorkOrder. The layer is never cached on phones beyond the assigned job and never exported by default. Needs legal review [LEGAL] |
| D13 | The ESP32 recorder as a capture device (P) | 13 covers Android only | **Out of the pilot.** When added, the recorder uploads to the same Session and manifest schema (X19) |
| D14 | Gas restoration workflow (ON, T8) | The feature list names a construction daily log as the second vertical (idea 36) | **Recommend gas restoration as the second Pack** (X18), because Topic 8 names natural gas and the buyers overlap. The team decides |

## 3. Phone app requirements

### 3.1 Platform

| ID | Requirement | Test | Src | Status | Ticket |
|---|---|---|---|---|---|
| APP-PLT-1 | The app runs on Android 10 (API 29) and later | CI builds and the emulator suite pass on API 29 and the newest API | R | ✅ | — |
| APP-PLT-2 | An iOS app offers the same capture, review, fault and closeout features, within the limits in 42-ios-app.md | Feature-parity checklist signed off on an iPhone | R | ✗ | T6.29, then an iOS build plan |
| APP-PLT-3 | Both apps are in the stores as private listings (D3) | The listing passes review on the internal track | R | ✗ | T5.13, T6.30 |
| APP-PLT-4 | Offline storage, camera and GPS use only the platform's own APIs (Room/SQLCipher, CameraX, Fused Location on Android) | Dependency review in CI | R | ◐ camera missing | T6.10 |

### 3.2 Sign-in

| ID | Requirement | Test | Src | Status | Ticket |
|---|---|---|---|---|---|
| APP-AUTH-1 | A worker signs in with the organization's account, through the customer's identity provider via Keycloak (OIDC or SAML) | Emulator sign-in against the dev Keycloak; a brokered sign-in against a test Entra ID or Okta tenant | R, P | ◐ Keycloak works; brokering untested | T2.5, T6.42 |
| APP-AUTH-2 | After the first password sign-in, the worker can turn on fingerprint or face unlock (`BIOMETRIC_STRONG`, device PIN as fallback) instead of typing the password | T6.8's emulator tests | R | ◐ content lock only | T6.8 |
| APP-AUTH-3 | A worker who has signed in once can open the app, start a shift, capture, review, read cached faults and fill forms with no network, including with an expired access token. Work queues and sends when a connection returns. A first sign-in with no network shows "Needs a connection" | T6.1's airplane-mode tests | R | ◐ untested on devices | T6.1 [HW] |

### 3.3 Capture and transcription

| ID | Requirement | Test | Src | Status | Ticket |
|---|---|---|---|---|---|
| APP-CAP-1 | The worker records by wake phrase, a button or a notification action, hands-free from start to finish | T4.7's scripted hands-free run | R, ON | ✅ | T3.2–T3.6 |
| APP-CAP-2 | Speech recorded in field noise (wind, traffic, machinery, rain, radio) is transcribed with at least 90 % word accuracy (D4) | SRV-ASR-2's field-noise test sets | R, P | ✗ no real STT | T6.2, T6.9 |
| APP-CAP-3 | The worker sees the transcript on the review screen: the phone's draft at once, replaced by the server's when it arrives | T5.17's tests plus a test with a real server transcript | R | ◐ server side is a stub | T5.17, T6.2 |
| APP-CAP-4 | The worker can correct words and fields in the transcript, by voice ("change …") or on screen. Each correction is a Revision | T4.3, T4.6 tests | R | ◐ against stub Reports | T4.3, T4.6 |
| APP-CAP-5 | The worker approves the Report ("confirm" or the button). An approved Report stays on the phone, encrypted, until the server's signed receipt arrives | T4.5 outbox tests; T5.5 receipt tests | R | ◐ against stub Reports | T4.5, T5.5 |
| APP-CAP-6 | Location and time are recorded with every Session, on the same clock as the audio | T1.5, T1.6 tests | R | ✅ | — |
| APP-CAP-7 | One spoken note fills the structured fields (asset condition, hazard, material, asset ID), flags a public-safety hazard, and keeps the audio clip attached as evidence, with no typing | SRV-EXT-1's extraction test set, then a scripted run | ON | ✗ | T6.2, T6.17, SRV-EXT-1 |

### 3.4 Photos

Follows the pilot scope in [02-15](../feature-research/02-15-photo-attach-and-redaction.md): in-app capture, at most 5 photos per Session, about 2 MP, EXIF removed, encrypted with the Session key, no automatic face or plate detection.

| ID | Requirement | Test | Src | Status | Ticket |
|---|---|---|---|---|---|
| APP-PHO-1 | Each photo is stamped with time and location from the Session clock and trail, and they are recorded in the signed manifest, not in EXIF | Manifest schema test; a server test that the stored photo's location matches the trail | R | ✗ | T6.10 |
| APP-PHO-2 | The worker can draw arrows, boundaries (circles and freehand outlines) and text notes on a photo. Drawings are a separate layer, and the original is kept | Screenshot tests of the editor; a test that the original's hash is unchanged | R | ✗ | T6.11 |
| APP-PHO-3 | The worker approves each photo, edited or not. Approved photos queue on the phone until the server's receipt | Outbox test with photos | R | ✗ | T6.10, T6.11 |
| APP-PHO-4 | "Before" and "after" photos are paired on the same HazardFlag. An after photo is required before a flag can move to *remediated* *(default; an org can make it optional)* | Server test that the transition is refused without an after photo | R | ✗ | T6.11, T6.13 |
| APP-PHO-5 | A photo can be taken by voice ("take photo") or one tap while a Session is open | Emulator test with the virtual camera | ON | ✗ | T6.10 |
| APP-PHO-6 | Gallery import (later, D11): imported photos are marked unverified and placed by the worker's pin | Server test for the flag | R | ✗ | after the pilot |

### 3.5 Faults

A *fault* is a `HazardFlag` (14 T6.5). Its status values are fixed here, which extends 14 T6.13:

`reported → assigned → in_progress → remediated → verified`, plus `cancelled` and `duplicate` from any state before `verified`.

*remediated* means the crew says it is fixed (the green pin in S). *verified* means a second person, or the QA/QC step, has checked it and the closeout checklist is signed (APP-CLS-1 to APP-CLS-3).

| ID | Requirement | Test | Src | Status | Ticket |
|---|---|---|---|---|---|
| APP-FLT-1 | The worker drops a **red** pin for a fault location by voice, the Hazard button or a long-press on the map, and it is sent to the server and shown on the dashboard map. Pins are also told apart by shape, never by colour alone | Server test that a pin creates a HazardFlag; screenshot test in the colour-blind palettes | R | ◐ hazard Report only | T6.12 |
| APP-FLT-2 | On arrival in an area, or when asked, the phone loads the open faults within 5 miles *(default)* and keeps them for offline use | Server radius-query test; offline emulator test | R | ✗ | T6.12 |
| APP-FLT-3 | While a shift is on, the phone sounds an earcon and speaks a line ("Downed wire, about 500 feet ahead") when the worker comes within 500 ft *(default)* of an open fault ahead on their route. Once per fault per shift; respects quiet mode | Replayed-trail JVM tests; mock-route emulator test | R | ✗ | T6.14 |
| APP-FLT-4 | The worker selects a fault and resolves it. The pin turns **green** at *remediated* and is labelled "Fault resolved" | Screenshot test; server test of the transition | R, S | ✗ | T6.13 |
| APP-FLT-5 | The worker moves a fault through the statuses above, by voice ("mark in progress", "fixed") or on screen, as far as their permission role allows. Every change is a Revision with who, when and where | Table-driven state-machine tests; per-role server tests | R | ✗ | T6.13 |
| APP-FLT-6 | A fault reported by one crew can be resolved by another. Both people are credited: one as the identifier, the other as the resolver | Server test; feeds SRV-RPT-2 and SRV-RPT-3 | S | ✗ | T6.13 |
| APP-FLT-7 | Before filing a new fault within 150 ft *(default)* of an open one of the same type, the phone asks "Add to the existing report?" (one spoken yes or no) | Server duplicate-check test | — (X13) | ✗ | T6.37 |

### 3.6 Alerts from other crews

| ID | Requirement | Test | Src | Status | Ticket |
|---|---|---|---|---|---|
| APP-ALR-1 | A worker reports a roadblock by voice ("road blocked") or button. Crews within 10 miles *(default)* get a spoken alert and a map marker | Server test for who is notified; emulator test of the alert | R | ✗ | T6.15 |
| APP-ALR-2 | The same for flooding ("flooding here") | As APP-ALR-1 | R | ✗ | T6.15 |
| APP-ALR-3 | Roadblock alerts expire after 12 h and flooding alerts after 24 h *(defaults)*. Any crew can mark one cleared, and clearing is credited | Expiry test | — | ✗ | T6.15 |
| APP-ALR-4 | Push messages carry no content (`{"t":"sync"}`); the phone fetches the alert | Contract test on the push payload | (10) | ✅ pattern exists | T5.15 |

### 3.7 Offline operation

| ID | Requirement | Test | Src | Status | Ticket |
|---|---|---|---|---|---|
| APP-OFF-1 | Recordings, photos, revisions, fault changes, forms and sign-offs are stored encrypted on the phone and queued | T2.9 recovery tests extended to the new types | R | ◐ audio, trail, revisions only | T6.10, T6.13, T6.17, T6.20 |
| APP-OFF-2 | The queue sends in the background when a connection returns, safety-critical items first | T3.6 fast-path test extended | R, P | ✅ for Sessions | T3.6 |
| APP-OFF-3 | When two people change the same fault offline, the server keeps both changes as Revisions and the later status wins only if the transition is allowed; otherwise the phone shows the conflict | `If-Match` conflict tests | R | ◐ Reports only | T6.6, T6.13 |
| APP-OFF-4 | The map works offline over the worker's territory: base map tiles, assets, open faults and zones | Airplane-mode emulator test | — (X21) | ✗ | T6.39 |

### 3.8 Assessment forms

| ID | Requirement | Test | Src | Status | Ticket |
|---|---|---|---|---|---|
| APP-FRM-1 | Every pin, photo and note can be tied to a pole number, span, circuit or substation before it is posted to the map. The phone offers the nearest assets, and the worker picks one or says its number ("pole 4417") | Nearest-asset server test; spoken-ID JVM tests | R, ON | ✗ | T6.16 |
| APP-FRM-2 | Tap-friendly damage checklists with these values, editable per org: **Asset condition**: Broken Pole, Downed Wire, Crossarm, Transformer, Tree/Vegetation. **Hazard**: Wire Down – Guarded, Wire Down – Unguarded, Blocked Road, Fire/Smoke, Flooding. **Material needed**: from the org's catalogue (for example "45 ft Class 3 Pole", "25 kVA Transformer"), with a quantity | Template schema validation; screenshot tests | R, ON | ✗ | T6.17, T6.32 |
| APP-FRM-3 | A severity tag on every Report, using the existing values `info`, `low`, `medium`, `high`, `critical`. The AI may raise it, never lower it | Schema test; extraction rule test | R | ◐ field exists in the review bundle | T6.17 |
| APP-FRM-4 | **10-second assessment**: from opening the form to saving takes at most 3 taps or one spoken sentence, and a median of 10 s or less in a usability test with gloves | Timed usability test with 5 or more workers | R | ✗ | T6.17, T6.3 |
| APP-FRM-5 | Safety hazards (downed primary line, fire or smoke, blocked road, flooding) are marked *urgent* automatically and go out at once as unconfirmed, never held back for review | Extraction rule test; fast-path test | ON | ◐ urgent hint exists | T3.6, T6.17 |

### 3.9 Guides and timers

| ID | Requirement | Test | Src | Status | Ticket |
|---|---|---|---|---|---|
| APP-GDE-1 | While on the network, the phone downloads the how-to guides for the worker's work function, and opens them offline | Versioned guide-list server test; offline open test | R | ✗ | T6.18 |
| APP-GDE-2 | The crew or a supervisor sets an ETR (estimated time of restoration) on a WorkOrder. The phone shows a countdown and gives an audible alert **15 minutes before it expires**, then again at expiry | JVM countdown tests with a fake clock | R | ✗ | T6.19 |
| APP-GDE-3 | The ETR can be set and changed by voice ("ETR two hours") | Keyword-set and parser tests | — (X3) | ✗ | T6.19 |

### 3.10 Closeout

| ID | Requirement | Test | Src | Status | Ticket |
|---|---|---|---|---|---|
| APP-CLS-1 | A "before" and an "after" photo are captured for the fault (APP-PHO-4) | As APP-PHO-4 | R | ✗ | T6.11 |
| APP-CLS-2 | The worker signs off with a digital signature that records name, time and location and cannot be edited afterwards | Server test that the sign-off Revision is immutable | R | ✗ | T6.20 |
| APP-CLS-3 | A "Safe to Re-Energize" checklist, taken from the customer's procedure, must be complete before the fault can be closed | Server test that *verified* is refused without it | R | ✗ | T6.20 [EXT] [LEGAL] |

### 3.11 Usability and support

| ID | Requirement | Test | Src | Status | Ticket |
|---|---|---|---|---|---|
| APP-UX-1 | Usable in bright sun, on a wet screen, with a weak signal and with little typing: WCAG AA contrast (4.5:1 text, 3:1 graphics), an outdoor high-brightness theme, touch targets of at least 72 dp | Contrast screenshot test; field check in sun and gloves | R | ◐ untested outdoors | T6.3 [HW] |
| APP-UX-2 | Large, high-contrast targets for rain, darkness and work gloves | As APP-UX-1, plus a night check | R | ◐ | T6.3 |
| APP-SUP-1 | "Report a problem" sends a description, app and OS version, redacted logs and queue state, never audio, transcripts or locations | JVM no-content test | R | ✗ | T6.21 |
| APP-SUP-2 | The worker sees the support team's replies and the ticket's status in the app | Server test for replies; emulator test | R ("get feedback") | ✗ | T6.21 |

## 4. Server requirements

### 4.1 Configuration

| ID | Requirement | Test | Src | Status | Ticket |
|---|---|---|---|---|---|
| SRV-CFG-1 | Signed per-org configuration files (the RAID "RC files") switch features on or off and set their behaviour: keyword sets, Report types, templates, alert distances, expiry times, thresholds | Unsigned or wrongly signed files are refused | R | ✗ | T6.25 |
| SRV-CFG-2 | Settings come in four layers (platform, tenant, work function or program, device and user). A lower layer can tighten a value but never loosen one set above it | Layer-merge tests | P | ✗ | T6.25 |
| SRV-CFG-3 | No setting can start capture (T0.7) | The OpenAPI contract test extended to the config schema | (12 R10) | ✅ for the API | T6.25 |
| SRV-CFG-4 | A setup tool lets an administrator enter circuit names, asset ID formats, damage codes and the material catalogue without a developer | Playwright test of the setup flow; the result validates against the template schema | R | ✗ | T6.32 |

### 4.2 Data model and asset import

| ID | Requirement | Test | Src | Status | Ticket |
|---|---|---|---|---|---|
| SRV-DM-1 | Core entities: `StormEvent`, `Asset`, `DamageReport` (a Report with the APP-FRM-2 fields), `HazardFlag`, `Crew`, `WorkOrder` | Schema fixtures; migration up/down; Kotlin ↔ Python round-trip | R | ◐ Report only | T6.5, T6.6 |
| SRV-DM-2 | Supporting entities the requirements imply: `PatrolZone`, `CrewAlert` (roadblock, flooding), `Guide`, `Template` (checklists and forms), `SupportTicket`, `CriticalLoad`, `MaterialItem`, `SignOff` | As SRV-DM-1 | — | ✗ | T6.5 |
| SRV-DM-3 | Import poles, transformers, spans, circuits and substations from GeoJSON, Shapefile or CSV (and File Geodatabase through GDAL). 100 000 assets import in under 10 minutes *(target)*. Re-importing changes nothing (keyed on the external ID) | Import tests per format; a timed import; a re-import test | R | ✗ | T6.26 |
| SRV-DM-4 | Where a utility has no GIS export, seed assets from OpenStreetMap (`power=*`: line, minor_line, cable, tower, pole, substation, transformer, switch), keeping `voltage`, `circuits`, `operator` and `ref` (pole numbers). Mark the source and its coverage, because OSM distribution coverage is patchy | Import test on a state extract | ON, (33-34) | ✗ | T6.26 |
| SRV-DM-5 | Asset hierarchy substation → circuit (feeder) → span → pole and equipment, so faults roll up by circuit | Hierarchy query tests | ON | ✗ | T6.5 |

### 4.3 Speech, extraction and verification

| ID | Requirement | Test | Src | Status | Ticket |
|---|---|---|---|---|---|
| SRV-ASR-1 | A real speech-to-text engine produces each Report's transcript, on premises or in the customer's cloud boundary | T6.2 server test | R, P | ✗ stub | T6.2 |
| SRV-ASR-2 | At least 90 % word accuracy (word error rate 10 % or less) on labelled field-noise test sets: quiet, wind, traffic, machinery, radio | Accuracy report in `evals/` | P | ✗ | T6.2, T6.31 |
| SRV-EXT-1 | At least 90 % correct asset and quantity extraction on the same sets | As SRV-ASR-2 | P | ✗ | T6.17, T6.31 |
| SRV-EXT-2 | Every number and asset ID in the extracted fields is checked against the spoken words and the asset register. Anything unverified is flagged, never silently accepted | Verifier tests (the `legacy/` number checker is the starting point) | P | ✗ in the new server | T6.16, T6.31 |
| SRV-ASR-3 | **Lessons learned:** every pair of AI transcript and worker-corrected transcript is kept, and the server reports word accuracy and failure types per org and per week. Corrections feed a custom vocabulary (equipment and street names) | Pair-storage test; a report built from fixtures | RS | ✗ | T6.31 |
| SRV-ASR-4 | No release of a speech or extraction model if accuracy falls by more than 1 percentage point on any test set. New models run in shadow mode first | CI gate | P | ✗ | T6.31 |

### 4.4 Triage, dispatch and notifications

| ID | Requirement | Test | Src | Status | Ticket |
|---|---|---|---|---|---|
| SRV-TRI-1 | A real-time queue of field reports for the control center and crews, filtered by StormEvent, territory, status and severity | API tests; SSE stream test | R | ✗ | T6.22 |
| SRV-TRI-2 | 95 % of uploads are processed and on the map within 5 minutes of arrival | Load test with a post-storm burst | P | ◐ met on a Mac in short bursts up to 30/min (`evals/gpu-sizing/README.md`); no NVIDIA or hours-long run | T6.22, T8.16 |
| SRV-TRI-3 | **Smart prioritization:** each WorkOrder gets a priority score from customers affected, critical loads on the circuit (hospitals, water, emergency services), place in the circuit hierarchy and estimated repair time. The score shows its reasons | Scoring tests on fixtures; reasons shown on the dashboard | ON | ✗ | T6.34 |
| SRV-TRI-4 | Push notifications to crews in range for alerts and assignments, content-free | Push tests | R | ◐ the sender is a stub | T5.15, T6.15 |

### 4.5 Reporting and exports

| ID | Requirement | Test | Src | Status | Ticket |
|---|---|---|---|---|---|
| SRV-RPT-1 | Faults by area (patrol zone, circuit or drawn polygon) | Golden-file report tests | R | ✗ | T6.27 |
| SRV-RPT-2 | Faults identified, per user | As SRV-RPT-1 | R | ✗ | T6.27 |
| SRV-RPT-3 | Faults resolved, per user | As SRV-RPT-1 | R | ✗ | T6.27 |
| SRV-RPT-4 | One-click exports: CSV, GeoJSON, KML, Shapefile, and a storm summary PDF for FEMA and regulators. The PDF lists damage by type, location and date with photos and costs where known. FEMA Public Assistance applies to public power and co-ops, not investor-owned utilities [U: confirm against the FEMA PA guide] | Golden files per format; a role test that exports omit fields the caller may not see | R, P | ✗ | T6.27 |

### 4.6 Security and compliance (from the pitch)

| ID | Requirement | Test | Src | Status | Ticket |
|---|---|---|---|---|---|
| SRV-SEC-1 | Sign-in through the customer's identity provider (OIDC or SAML), MFA for everyone, phishing-resistant MFA (FIDO2) for administrators | Keycloak realm tests | P | ◐ Keycloak; no brokering or MFA policy | T6.42 |
| SRV-SEC-2 | SCIM provisioning: someone removed from the customer's directory loses access within 15 minutes *(target)* | SCIM test | P | ✗ | T6.42 |
| SRV-SEC-3 | Access = permission role × territory × work function (D6), enforced in the API and by row-level security | Per-role and per-territory tests | P | ◐ RLS by org only | T6.4 |
| SRV-SEC-4 | Each device has its own hardware-bound credential that can be revoked on its own (D8) | Revocation test | P | ✅ DPoP + attestation | T5.1–T5.3 |
| SRV-SEC-5 | Append-only, tamper-evident audit log of sign-ins, views, edits, exports, role changes and device events, kept at least 1 year and exportable to a SIEM | Audit tests; export format test | P | ◐ hash chain built; no SIEM export or anchor | T6.46 |
| SRV-SEC-6 | Break-glass access needs a second approver, expires by itself and is flagged in the audit log | Server tests | P | ✗ | T6.46 |
| SRV-SEC-7 | Retention per tenant and data type with verified deletion, and legal hold | Retention job tests | P | ◐ phone side only | G5.0, T6.46 |
| SRV-SEC-8 | Evidence that a buyer's audit needs: control mapping to NIST SP 800-53 moderate, IEC 62443-4-1/4-2 and NERC CIP-011 handling, an SBOM per release; SOC 2 Type II after the first paid pilot | Documents exist and match the code | ON, P | ✗ | OPS-SEC-1 |

### 4.7 Operations

| ID | Requirement | Test | Src | Status | Ticket |
|---|---|---|---|---|---|
| SRV-OPS-1 | 99.9 % monthly API availability | Uptime monitoring | P | ✗ no production | after T5.9 |
| SRV-OPS-2 | Backups with a 15-minute recovery point and a 4-hour recovery time; a monthly restore test | Restore drill | P | ✗ | after T5.9 |
| SRV-OPS-3 | Deployable with Docker Compose for small sites and on Kubernetes for large ones, in the customer's data center or a government cloud region | Compose deploy exists; a Helm chart test | P | ◐ Compose only | later |

## 5. Web dashboard requirements

| ID | Requirement | Test | Src | Status | Ticket |
|---|---|---|---|---|---|
| WEB-1 | A web map (React with MapLibre, D5) that renders thousands of poles and circuits, live status pins and the work-order queue | Playwright test; a rendering test with 100 000 assets | R | ✗ | T6.22 |
| WEB-2 | Map layers that can be switched on: **critical loads** (hospitals; police and fire stations; critical water and wastewater treatment; critical-load industrial customers; chronic-condition residential customers; critical-care residential customers), **customer counts**, **weather**, **prisons**. Each layer shows its source and date. The two residential layers are restricted (D12) | Importer tests per source; Playwright screenshots | R | ✗ | T6.23 |
| WEB-3 | Supervisors draw patrol zones or districts and assign them to crews within a StormEvent | Playwright drawing test | R | ✗ | T6.24 |
| WEB-4 | Live roadblock and flooding overlays from crew reports | Playwright test with a fixture alert | R | ✗ | T6.15, T6.23 |
| WEB-5 | A live restoration view: a map and a queue of field reports, so dispatch doesn't depend only on customer outage calls | Playwright test | ON | ✗ | T6.22 |
| WEB-6 | Triage and dispatch: assign a fault to a crew, set an ETR, see the priority score and its reasons | Playwright test | R, ON | ✗ | T6.22, T6.34 |
| WEB-7 | Restoration KPIs per StormEvent: faults reported, assessed, assigned, in progress, remediated and verified, and customers still out | Golden-file test of the counts | ON | ✗ | T6.43 |
| WEB-8 | Report detail with audio playback, transcript, photos, the trail and revision history | Playwright test | feature list §G | ✗ | T6.22 |

## 6. Integration requirements

| ID | Requirement | Test | Src | Status | Ticket |
|---|---|---|---|---|---|
| INT-1 | Clean CSV and GeoJSON import from, and export to, the utility's GIS | SRV-DM-3 and SRV-RPT-4 tests | R, ON | ✗ | T6.26, T6.27 |
| INT-2 | **Inbound** webhook bridge from the OMS: outage events create or enrich a StormEvent and mark the affected circuits | Signed-webhook tests with an OMS fixture | R | ✗ | T6.33 |
| INT-3 | **Outbound** webhooks on confirmed Reports and fault status changes, signed, retried, with a dead-letter list | T6.28 tests | ON, P | ✗ | T6.28 |
| INT-4 | Custom ERP work-order sync (Maximo, SAP PM), per customer | Customer acceptance test | R | ✗ | T6.28 follow-on [EXT] |
| INT-5 | An open REST API (OpenAPI 3.1) for every dashboard function | Contract tests | P | ◐ v1 covers capture and review | T6.6 |

## 7. Delivery, demo and business

| ID | Requirement | Test | Src | Status | Ticket |
|---|---|---|---|---|---|
| OPS-REL-1 | Source, CI and release notes on GitHub (D10) | A green CI run on GitHub | R | ◐ runs there and passes, except the macOS replay job, which gets no runner | T6.7 |
| OPS-REL-2 | A documented way for the customer's IT to deliver updates: Managed Google Play (Android), Apple Business Manager (iOS) or their MDM, with an in-app "update available" notice | Emulator test of the notice | R | ✗ | T6.7, T5.13 |
| OPS-SEC-1 | A security pack for buyers: control mapping, SBOM, threat model, pen-test summary | Documents reviewed | ON, P | ✗ | after M6 |
| OPS-DATA-1 | Stage public data: OSM power assets, EIA, NCES, USGS and CMS critical loads, NWS weather (per 33-34) | Nightly loader test | R | ◐ research done | T6.23, T6.38 |
| OPS-DATA-2 | Simulate what can't be public: a storm, damage Reports with synthetic voice, crews and routes, customer counts | A simulated StormEvent loads and plays | R | ◐ synthetic audio exists | T6.38 |
| BIZ-1 | A repeatable demo with a script, recorded audio and a set route; synthetic results labelled | Two dry runs give the same result | R | ◐ | B6.1, T6.38 |
| BIZ-2 | A website that names only built features | Review against the feature list | R | ✗ | B6.2 |
| BIZ-3 | A data sheet with measured numbers, each labelled with how it was measured | Review against `evals/` | R | ✗ | B6.3 |

## 8. Features that follow from what is already built

Each of these reuses something on `android-app` today. They are not in the RAID list, but a buyer reading it would expect most of them.

### 8.1 Phone app

| # | Feature | Builds on | Why it matters | Ticket |
|---|---|---|---|---|
| X3 | **Voice commands for every new workflow**: "mark in progress", "fixed", "ETR two hours", "road blocked", "flooding", "take photo", "pole 4417" | Keyword sets per state (T3.1), the review dialog (T4.3) | Keeps the new features hands-free for gloved crews | T6.13–T6.19 |
| X11 | **Mutual-aid onboarding.** A time-limited enrolment code scoped to one StormEvent and territory; the visiting crew gets the territory map, a spoken safety briefing and its job queue | Enrolment (T2.5), TTS read-back (T4.4), zones (T6.24) | ON names fast onboarding of visiting crews as a key need | T6.35 |
| X12 | **Pre-job briefing.** At shift start, the phone reads out open hazards and critical loads near the day's work | TTS (T4.4), cached faults (T6.12) | Read-only, so it keeps the no-remote-start rule | T6.35 |
| X19 | **ESP32 recorder as a capture device** on the same Session schema | Legacy firmware with pinned TLS and encrypted NVS (red-team rounds) | Truck-mounted or wearable capture without a phone | after the pilot |
| X21 | **Offline territory map** (APP-OFF-4) from self-hosted PMTiles | MapLibre and PMTiles (research 06) | The fault map must work where the storm took out the cell towers | T6.39 |

### 8.2 Server and dashboard

These run on the server or the web dashboard. Some show results on the phone too (X4, X6, X13), but the work and the data are server-side.

| # | Feature | Builds on | Why it matters | Ticket |
|---|---|---|---|---|
| X1 | **Correction learning loop.** Accuracy per org and per week from AI-versus-corrected transcript pairs, a custom vocabulary from the corrections | Draft transcript (T5.16/T5.17), Revisions that keep history (T4.1) | Meets the RScribe "lessons learned" row and the 90 % target's evidence | T6.31 |
| X2 | **Spoken asset IDs checked against the register** ("pole 4417" must exist near the worker) | The number checker (`legacy/`), the importer (T6.26) | Wrong pole numbers are the likeliest costly error | T6.16 |
| X4 | **Hazard fast path to every crew.** An urgent Session creates an unconfirmed HazardFlag at once and alerts nearby crews | Urgent hint and placeholder (R7, T3.6) | A downed live wire reaches other crews in minutes, not after review | T6.15 |
| X5 | **Patrol coverage.** The share of a zone's spans that a crew has driven past, from uploaded trail batches (between reports only when the org turns `shift_trail_upload` on, SEC-29) | Trail with odometer (T1.5), trail upload (T2.6), zones (T6.24) | Storm assessment needs to know what hasn't been patrolled | T6.41 |
| X6 | **Nearby crews.** Crew positions on the dashboard and, coarsely, on the phone, only during shifts | Trail upload (T2.6) | Requested in ON for mutual-aid crews. It is location tracking, so it needs a notice and legal review | T6.36 [LEGAL] |
| X7 | **Material roll-up.** Totals of material needed per StormEvent, circuit and zone ("12 × 45 ft Class 3 poles") | APP-FRM-2 material field | Logistics can stage trucks before crews arrive | T6.40 |
| X8 | **Customers affected per fault**, from the customer-count layer and the circuit hierarchy | SRV-DM-5, WEB-2 | Input to smart prioritization and ETR messaging | T6.34 |
| X9 | **Restoration funnel** for electric, mirroring the gas funnel in ON | The fault statuses (§3.5) | One number set for the control room and for regulators | T6.43 |
| X10 | **Storm drill mode.** A simulated StormEvent, flagged as an exercise, played through real phones with synthetic voice | The scripted hands-free run (T4.7), synthetic audio fixtures | ON weeks 11–12 ("Storm drill and export"), and the demo (B6.1) | T6.38 |
| X13 | **Duplicate fault check** (APP-FLT-7) | Server spatial queries (PostGIS) | Many crews converge on the same damage after a storm | T6.37 |
| X14 | **Evidence pack per WorkOrder**: audio, transcript, Revisions, before and after photos, sign-off, hashes and the signed receipt | Signed manifest and receipt (T5.4), audit hash chain (red-team round 2) | Insurance, FEMA and regulator disputes | feature-list idea 25 |
| X15 | **Before and after imagery** per StormEvent from Sentinel-2 and aerial layers | The prototype's imagery layers (`legacy/`) | Shows the extent of damage beside field reports | after T6.23 |
| X16 | **Fleet health**: last upload, queue depth, battery per shift and app version per device | Phone metrics (T5.18) | The pitch's device inventory; supervisors see devices that need attention | feature-list idea 38 |
| X17 | **Drone and aerial patrol input.** Geotagged drone photos and video imported as Reports with source `aerial` | The photo pipeline (T6.10) | ON: multi-source inputs beside ground patrols | T6.44 |
| X18 | **Gas restoration Pack.** Can't-Get-In (CGI) tracking, meter barcode or OCR scan to confirm the premise before a shut-off or relight, and the funnel: affected meters → shut off → ready for relight → relit → remaining CGIs; traceability for PHMSA and API RP 1173 | Tool/Pack split, photos, the fault workflow | Topic 8 covers natural gas (D14) | T6.45 |
| X20 | **ETR roll-up** per circuit and area, sent to the OMS and customer messaging | ETR (T6.19), outbound webhooks (T6.28) | Customers ask "when will power be back?" | T6.28 |

## 9. Build order from the OneNote plan

The OneNote gives a 12-week order. Mapped onto tickets, with the decisions each phase needs first:

| Weeks | ON phase | Tickets | Needs first |
|---|---|---|---|
| 1–3 | Data model and asset import | T6.4, T6.5, T6.6, T6.26, T6.32 | D6 confirmed; a sample GIS export (or SRV-DM-4's OSM seed) |
| 4–7 | Offline field assessment app | T6.10–T6.14, T6.16, T6.17, T6.37, T6.39, T6.8 | Photo scope (02-15); template values (APP-FRM-2) |
| 8–10 | Dispatch and remediation dashboard | T6.22, T6.23, T6.24, T6.15, T6.19, T6.20, T6.34, T6.43 | Data sources (33-34); the re-energize procedure (Q4) |
| 11–12 | Storm drill and export | T6.27, T6.38, T6.28, B6.1 | A real STT engine (T6.2) for a credible drill |

T6.2 (real speech-to-text) and T6.31 (accuracy loop) run beside all four phases, because SRV-ASR-2 is the pitch's main feasibility claim.

## 10. Open questions this page adds

1. Confirm or change decisions D1–D14.
2. The permission table in D6: which actions each of the six work functions needs (14 Q1, narrowed).
3. The defaults marked *(default)*: alert radius, approach distance, alert expiry, duplicate distance, nearby-fault radius.
4. Is the after photo mandatory before *remediated* (APP-PHO-4)?
5. Which FEMA or state regulator format should the storm summary PDF follow (SRV-RPT-4)?
6. Gas restoration or construction daily log as the second Pack (D14)?
