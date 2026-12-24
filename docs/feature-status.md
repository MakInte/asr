# Feature status: utility field-operations requirements

2026-12-15. Checked against `android-app` at `4db4db1` by reading the code, progress log and git log. Nothing was built or run for this check.

**Status**

- **Exists**: the requirement is met in code.
- **Partial**: some of it is in code; the gap is stated.
- **Missing**: nothing that meets it.

Ticket numbers (T6.x, B6.x) refer to `docs/android-research/14-utility-gap-plan.md`, a draft that is not yet committed and lives in the `feature-research` worktree.

The web console has its own page: [console-status.md](console-status.md) (2026-12-23).

## Phone app

### Platform and architecture

| Requirement | Status | Notes |
|---|---|---|
| Android support | Exists | Native Kotlin and Compose, minSdk 29. Runs on the emulator; real-phone checks are still open. |
| iOS support | Missing | T6.29 is a research spike. |
| Listed on Apple App Store | Missing | No iOS app. T6.30. |
| Listed on Google Play | Missing | Waits on a Play Console account (T5.13). The research recommends private distribution through Managed Google Play, because a public listing likely falls under Play's stalkerware policy. |
| React Native or Flutter, one codebase | Missing | The app is native Kotlin. See "Decisions to make". |
| Offline sync with PowerSync, WatermelonDB or CouchDB | Partial | None of those libraries are used. The goal is met by Room (SQLCipher), an own uploader, a revision outbox with conflict handling and WorkManager. |

### Login

| Requirement | Status | Notes |
|---|---|---|
| User login | Exists | Keycloak sign-in with DPoP-bound tokens. |
| Biometric login | Done | Fingerprint or device credential unlocks content screens (T5.6). Signing in again can use a Keycloak passkey with the fingerprint (T6.8). The passkey is only an extra on top of the password: it needs a passkey manager on the phone, and it isn't offered where there can be none (T8.8). |
| Login with no network | Partial | A signed-in user keeps working and uploads queue. A first sign-in needs a connection. T6.1. |

### Audio, transcription and location

| Requirement | Status | Notes |
|---|---|---|
| Record audio | Exists | Wake word or button, layered stop, encrypted FLAC chunks, cancel. |
| Noise cancellation | Missing | Capture uses `VOICE_RECOGNITION`. Echo cancellation runs only during the spoken read-back. T6.9. |
| See the transcription in the app | Partial | The phone makes its own draft transcript (T5.16, T5.17). The server transcript is still a stub. T6.2. |
| Edit the transcription | Partial | Word fixes and field edits work on the review screen, against stub reports. |
| Approve and store until it can be pushed | Partial | "Confirm and send" and the offline outbox work, against stub reports. |
| Record location with audio | Exists | Location trail and per-session events, uploaded to the server. |

### Issue reporting and photos

| Requirement | Status | Notes |
|---|---|---|
| Report app problems and get support feedback | Missing | T6.21. |
| Geotagged photos | Missing | No camera permission. T6.10. |
| Arrows, boundaries and text notes on photos | Missing | T6.11. |
| Approve and save photos until pushed | Missing | T6.10, T6.11. |
| Before and after photos | Missing | T6.11. |

### Faults and alerts

| Requirement | Status | Notes |
|---|---|---|
| Red fault pin, sent to the server and shown on a map | Partial | A location-stamped hazard report reaches the server, and the review screen draws that one report's location. No red fault pin or fault map. T6.12. |
| Load faults near me | Missing | T6.12. |
| View approaching faults with an audible alert | Missing | T6.14. |
| Select and resolve a fault | Missing | T6.13. |
| Status: assigned, in progress, remediated/verified | Missing | T6.13. |
| Roadblock alerts from other crews | Missing | T6.15. |
| Flooding alerts from other crews | Missing | T6.15. |
| Offline caching, queueing and background sync | Exists | Covers recordings, events, location and revisions, with recovery after process death and reboot. |

### Forms, guides and usability

| Requirement | Status | Notes |
|---|---|---|
| Tie pins, photos and notes to a pole, span, circuit or substation | Missing | T6.16. |
| Tap-friendly damage checklists and severity tags | Missing | A Hazard button and "Mark urgent" exist. T6.17. |
| Structured inputs: asset condition, hazard priority, material needed | Missing | T6.17. |
| Download how-to guides | Missing | T6.18. |
| ETR timers with a 15-minute warning | Missing | T6.19. |
| Rugged use: glare, wet screens, weak signal, little typing | Partial | Large targets, a high-contrast setting, a widget, notification actions and hands-free capture. Not tested outdoors, wet or with gloves. T6.3. |
| 10-second assessment with large high-contrast targets | Partial | Large targets and high contrast exist. There is no assessment flow. T6.17. |

### Closeout

| Requirement | Status | Notes |
|---|---|---|
| Before and after photo capture | Missing | T6.11. |
| Digital sign-off | Missing | T6.20. |
| "Safe to re-energize" checklist before closing | Missing | T6.20. Needs the customer's procedure. |

## Map and web dashboard

| Requirement | Status | Notes |
|---|---|---|
| Critical loads layer (hospitals, police, fire, water, industrial, chronic and critical care customers) | Missing | T6.23. Customer data must come from the utility. |
| Customer counts layer | Missing | T6.23. |
| Weather layer | Missing | T6.23. |
| Prisons layer | Missing | T6.23. |
| Web dashboard with pins and work-order queues | Missing | T6.22. |
| Patrol zones or districts | Missing | T6.24. |
| Live roadblock and flooding overlays | Missing | T6.15, T6.23. |

## Server

| Requirement | Status | Notes |
|---|---|---|
| RC files to enable or disable features | Missing | Server settings are environment variables only. T6.25. |
| RC files to configure feature behaviour | Missing | T6.25. |
| Queue of real-time field reports for control center and crews | Missing | A worker sees their own reports on the phone. There is no endpoint that lists reports. T6.22. |
| Import poles, transformers and circuits (GeoJSON, Shapefile, CSV) | Missing | T6.26. |
| Revoke a lost phone and erase it remotely | Built | Admins revoke from the API (`revokeDevice`) and can order a wipe the phone verifies against the org key it pinned; it erases its data and keys and confirms. A phone that stays offline is not erased. Not yet tried on a real phone. T8.19. |
| Supply chain: SBOMs, CVE gate, reproducible APK | Built | CI builds the APK twice and compares it, writes CycloneDX SBOMs for the APK and the API, and fails on a component in CISA's known-exploited list. Container image OS packages are not scanned. T8.19. |
| Entities: StormEvent, Asset, DamageReport, HazardFlag, Crew, WorkOrder | Partial | `Report` could serve as DamageReport. The other five don't exist. T6.5, T6.6. |

## Reporting and exports

| Requirement | Status | Notes |
|---|---|---|
| Faults by area | Missing | T6.27. |
| Faults identified by user | Missing | T6.27. |
| Faults resolved by user | Missing | T6.27. |
| One-click CSV, GeoJSON and storm summary PDF export | Missing | T6.27. |

## Updates, demo and business

| Requirement | Status | Notes |
|---|---|---|
| Publish updates to GitHub | Done | CI runs on GitHub (the fork). The supply-chain job builds the release twice, checks that the two builds match, and keeps the unsigned APK as an artifact. The utility signs it with its own key; CI never holds one. T8.11. |
| A way for IT to deliver updates to users | Done | `birdseye app import` puts a signed build on the appliance. The app offers it on Home, downloads it with resume and hash checks, and installs it after the shift with Android's prompt. Not tried on a real phone yet. T8.11. Play or MDM (T5.13) waits on accounts. |
| Public data to stage | Partial | Stub report and audio fixtures exist. `feature-research` has a study of public map layers. No utility dataset is staged. |
| Data to simulate | Partial | Simulated reports and synthetic-voice audio exist. No simulated assets, crews or storm. |
| Demo method | Built | `docs/demo/`: a wind-storm drill scenario (`schemas/examples/drill-demo.json`), a synthetic guide, the presenter's script, and a server-side dry run (`services/api/tests/test_demo.py`). Not yet rehearsed on phones. T8.18 (B6.1). |
| Website | Missing | B6.2. |
| Data sheet | Missing | B6.3. |

## Roles

| Requirement | Status | Notes |
|---|---|---|
| Storm Assessment, Storm Restoration, Substation Inspections, Asset Management, Tech Services, COM & Control | Missing | The server recognises `field_worker`, `supervisor`, `admin` and `auditor`. T6.4. |

## Utility integration

| Requirement | Status | Notes |
|---|---|---|
| Clean CSV and GeoJSON import and export with GIS | Missing | T6.26, T6.27. |
| Webhook bridge from the OMS | Missing | T6.28. |
| Setup tool for circuit names, asset IDs and damage codes | Missing | No ticket names a setup tool. T6.25 and T6.26 are the closest. |
| Custom ERP implementation | Missing | T6.28. |

## Decisions to make

1. **One codebase or native Android.** React Native or Flutter would mean rewriting or bridging the Android capture code. The alternative is to keep it and build iOS separately.
2. **Noise cancellation.** The research found neural denoising raises transcription error. Its advice is to keep raw audio for transcription and clean only a copy for listening.
3. **Public or private store listing.** The requirement asks for public stores; the research advises private distribution for Android pilots.
4. **Inputs needed from the utility.** The role permissions, OMS, GIS and ERP systems, and the re-energize procedure block several tickets.
