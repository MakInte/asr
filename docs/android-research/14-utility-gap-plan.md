# 14 — Utility field-operations gap plan (M6)

Status: draft 2026-12-14. Tickets for the gap list in [feature-list.md](../feature-list.md) sections J (phone app) and K (server and dashboard): what the utility field-operations requirements ask for that M0–M5 don't build. Format and tags follow [13-implementation-plan.md](13-implementation-plan.md) §3: each ticket lists **deps**, **does** and **test**; **[HW]** needs a real phone, earbuds or iPhone, **[EXT]** needs an outside account, decision or asset, **[LEGAL]** needs legal review. One new tag: **[BIZ]** is business work, not code. Terms follow [/GLOSSARY.md](../../GLOSSARY.md). Scope still follows [ADR-0001](../adr/0001-us-only-english-pilot.md): US only, US English only, no speaker identification.

This plan widens 13's P3 scope (Android plus the minimum server slice). Tickets T6.22–T6.28 are server and dashboard work that 13 §5 left to "the separate server plan"; they live here until that plan exists.

2026-12-17: [15-birdseye-requirements.md](15-birdseye-requirements.md) states each requirement with a test, its source and its status, and proposes decisions D1–D14 where a requirement conflicts with 12 or 13. Its exact values (status names, enumerations, timings, layers) are merged into the tickets below, and its new requirements and derived features are tickets T6.31–T6.46 in M6e. Defaults marked *(default)* are org settings (T6.25).

## 1. Decisions needed first

| # | Question | Blocks |
|---|---|---|
| Q1 | What are the six roles, and what may each one see and do? 15 D6 proposes an answer: the six are *work functions* (they pick Tools, templates and views); permissions come from seven *permission roles* (field technician, crew lead, operations analyst, supervisor, tenant administrator, security auditor, device) plus a territory. Still open: the permission table, which the pilot utility confirms | T6.4, and through it T6.13, T6.20, T6.22 |
| Q2 | Is photo attach in the pilot? (feature list, open questions) It changes the manifest schema on both sides. [02-15](../feature-research/02-15-photo-attach-and-redaction.md) says yes, minimal | T6.10, T6.11 |
| Q3 | Which OMS, GIS and ERP does the first pilot customer run? | T6.26, T6.28 |
| Q4 | Whose "safe to re-energize" procedure does the closeout checklist follow? | T6.20 |
| Q5 | Is iOS in scope for the pilot, or only researched? | T6.29, T6.30 |

## 2. Tickets

### M6a — Finish what is partial

**T6.1 Offline sign-in on a device.** deps: T2.5, T2.9. **[HW]**
- Does: proves a signed-in worker can cold-start the app, start a shift and record with no network, with an expired access token and a valid refresh token, and with both expired. Uploads queue and send once online. A first sign-in with no network shows a clear "needs a connection" screen instead of a spinner. Fixes whatever the device run finds.
- Test: an emulator test in airplane mode for each token state; the same run on a Pixel and a Samsung.

**T6.2 Real speech-to-text behind the result endpoint.** deps: T4.1, research 06 bake-off. **[EXT]** (STT vendor account, or a self-hosted model decision)
- Does: the "M4 → server handoff" in 13 §3. Run the 06 bake-off on the replay clips, pick an engine, and produce `ReportDraft.transcript` from the uploaded audio. The canned fixtures move behind a dev flag. Extraction stays stubbed until its own ticket; the transcript is real.
- Test: a server test that a known clip yields a transcript within the bake-off's WER; `tools/e2e-hands-free.sh` passes with the flag off.

**T6.3 Rugged usability check.** deps: T4.6. **[HW]**
- Does: WCAG AA contrast (4.5:1 text, 3:1 graphics) checked in the light, dark and high-contrast screenshot sets; an outdoor high-brightness theme; touch targets re-checked at 72 dp with glove-sized hit slop; the widget and notification actions reviewed against the same rules. A field check in direct sun with work gloves on a Pixel and a Samsung.
- Test: a screenshot test that fails under AA contrast; the field check's notes in 13-progress.

**T6.4 The six roles.** deps: Q1. **[EXT]** (the role list)
- Does: per 15 D6, add the permission roles `crew_lead` and `ops_analyst` to `KNOWN_ROLES` (`services/api/src/fieldvoice_api/auth.py`) and the Keycloak realm next to today's four (`field_worker` = field technician, `supervisor`, `admin` = tenant administrator, `auditor` = security auditor). Add the six work functions (storm assessment, storm restoration, substation inspection, asset management, tech services, COM & control) as a user attribute, and territories as a second attribute. Write the permission table (role × action), starting from the pitch's table in 15 §4.6. Row-level security filters by org and territory.
- Test: a server test per role × endpoint that allowed calls pass and the rest get 403; an RLS test that one org's role never sees another org's rows.

**T6.5 Storm data model: schema and migration.** deps: T6.4.
- Does: JSON schemas in `schemas/` and a migration for `StormEvent` (name, area, start, end, status), `Asset` (type, external id, geometry, attributes, source), `HazardFlag` (location, type, severity, status, Report and Asset links), `Crew` (members, current zone) and `WorkOrder` (HazardFlag, Crew, status, ETR). Also the supporting entities from 15 SRV-DM-2 (`PatrolZone`, `CrewAlert`, `Guide`, `Template`, `SupportTicket`, `CriticalLoad`, `MaterialItem`, `SignOff`) and the asset hierarchy substation → circuit → span → pole/equipment (SRV-DM-5). A HazardFlag records both its identifier and its resolver (15 APP-FLT-6). PostGIS geometry with spatial indexes; RLS by org and territory; history tables like `report_revision`.
- Test: the schemas validate their fixtures; a migration up/down test; a Kotlin ↔ Python round-trip like T0.6.

**T6.6 Storm data model: API.** deps: T6.5.
- Does: OpenAPI v1 operations to create, read, update and list the five entities, with `If-Match` versioning as for Reports. A confirmed hazard Report creates a `HazardFlag`. The T0.7 contract test still holds: no operation can start capture.
- Test: server tests per operation and per role (T6.4); the OpenAPI contract test.

**T6.7 CI on GitHub and an update path.** deps: T0.4. **[EXT]** (which remote CI runs on, and pushing to it)
- Does: run `.github/workflows/ci.yml` on GitHub and fix what fails there (the progress log notes the `say` voices and the macOS runner are unverified). Until T5.13 gives Managed Google Play, publish signed internal builds as CI artifacts with an in-app "update available" check against the API.
- Test: a green run on GitHub; an emulator test that the app sees a newer build number.

### M6b — Phone features

**T6.8 Biometric sign-in.** deps: T2.5, T5.6.
- Does: after the first password sign-in, unlock the stored refresh slot with `BIOMETRIC_STRONG` (device credential as fallback) instead of asking for the password again. Reuses the T5.6 Keystore gate; handles `KeyPermanentlyInvalidatedException` by falling back to the password.
- Test: emulator tests with an enrolled fingerprint: unlock works, a new fingerprint forces the password, cancel leaves the worker signed out of content but capture still works.

**T6.9 Noise handling.** deps: T3.7, T6.2.
- Does: measure `NoiseSuppressor`, `UNPROCESSED` and the current `VOICE_RECOGNITION` source on the replay suite for keyword recall, false accepts and STT WER. Turn noise suppression on only where it doesn't hurt the wake phrase or the STT result. Raw audio still goes to STT (research 06); an optional denoised copy for human listening is separate.
- Test: the replay suite as a release gate with the chosen setting; a report in `evals/` comparing the three.

**T6.10 Photo capture.** deps: Q2, T1.6, T2.6.
- Does: CameraX capture from the app and by voice ("take photo") during an open Session; the photo is encrypted like the audio, stamped with the Session clock and location, listed in the manifest and uploaded as its own part. `CAMERA` permission with its own notice; no photo is taken without a tap or the phrase. Manifest schema bump on phone and server.
- Test: schema round-trip; JVM tests for the manifest entry; an emulator test with the virtual camera that the photo reaches the server.

**T6.11 Photo annotation and before/after.** deps: T6.10, T6.13.
- Does: draw arrows, circles and text on a photo (stored as a separate layer, the original kept); pair a "before" photo with an "after" photo on the same HazardFlag when its status moves to verified.
- Test: screenshot tests of the editor; a server test that a verified HazardFlag carries both photos.

**T6.12 Fault map and nearby faults.** deps: T6.6, a tile style (13 §3 T4.6).
- Does: a map screen with red pins for open HazardFlags, green pins for remediated ones ("Fault resolved", 15 APP-FLT-4), told apart by shape as well as colour, and the worker's own position. A fault pin can be dropped by voice, the Hazard button or a long-press. `GET /hazard-flags?near=lat,lon&radius=` loads the ones within 5 miles *(default)* and caches them for offline use. Tap a pin for its Report, photos and status.
- Test: a server test for the radius query; screenshot tests of the map with pins at 1× and 2× font; an offline test that cached pins still show.

**T6.13 Fault status workflow.** deps: T6.6, T6.4.
- Does: HazardFlag and WorkOrder status `reported → assigned → in_progress → remediated → verified`, plus `cancelled` and `duplicate` from any state before `verified` (15 §3.5). *remediated* is the crew's "fixed" (green pin) and needs an after photo *(default)*; *verified* is the QA/QC check and needs the signed closeout (T6.20). Who may move each step comes from the T6.4 table. Changeable by voice ("mark in progress", "fixed") and on screen; every change is a revision with who, when and where. A fault can be identified by one crew and resolved by another, and both are credited.
- Test: table-driven tests of the state machine; server tests that a disallowed role or step is refused.

**T6.14 Audible approach alert.** deps: T6.12.
- Does: while a shift is on, an earcon and a spoken line ("Downed wire, about 500 feet ahead") when the worker comes within 500 ft *(default)* of an open HazardFlag ahead on their route, using the existing location trail. Once per flag per shift; off in quiet mode.
- Test: JVM tests replaying recorded trails past fixed flags; an emulator test with a mock location route.

**T6.15 Alerts from other crews.** deps: T6.6, T5.15.
- Does: a worker reports a roadblock ("road blocked") or flooding ("flooding here") by voice or button; the server sends a content-free `{"t":"sync"}` push to crews within 10 miles *(default)*, and their phones fetch it, show it on the map and speak it with an earcon. Roadblocks expire after 12 h and flooding after 24 h *(defaults)*; any crew can mark one cleared. An urgent hazard Session raises the same alert at once, unconfirmed (15 X4).
- Test: server tests for who gets the push; an emulator test that a fetched alert shows and expires.

**T6.16 Asset-anchored reporting.** deps: T6.6, T6.26.
- Does: a Report can be attached to an `Asset`: the phone offers the nearest assets of the right type, and the worker picks one by tap or by its number spoken aloud ("pole 4417"). The server stores the link and snaps the HazardFlag to the asset.
- Test: a server test for nearest-asset lookup; JVM tests for spoken asset numbers; an emulator test of the pick list.

**T6.17 Damage checklists and severity forms.** deps: T6.6, T4.6.
- Does: per-Report-type templates (feature list idea 16): a damage checklist and a severity form the worker fills by voice or on screen, stored as structured fields on the Report. Templates are data, delivered with the Tool config. Starting values (15 APP-FRM-2): asset condition Broken Pole, Downed Wire, Crossarm, Transformer, Tree/Vegetation; hazard Wire Down – Guarded, Wire Down – Unguarded, Blocked Road, Fire/Smoke, Flooding; material from the org catalogue (T6.32) with a quantity; severity `info`/`low`/`medium`/`high`/`critical`. Safety hazards are marked urgent automatically. The **10-second assessment** target: at most 3 taps or one sentence, median 10 s or less with gloves.
- Test: schema validation of the templates; screenshot tests of each form; a voice-dialog test that fills one.

**T6.18 How-to guide downloads.** deps: T6.25.
- Does: the org uploads guides (PDF or HTML); the phone downloads the current set while online and opens them offline. Search by title. No Q&A over them yet (feature list idea 22 is separate).
- Test: a server test for versioned guide lists; an offline emulator test that a downloaded guide opens.

**T6.19 ETR timers.** deps: T6.13.
- Does: an estimated time of restoration on each WorkOrder, set and updated by the crew or a supervisor, shown as a countdown on the phone and the dashboard, with an audible alert **15 minutes before it expires** and again at expiry. Settable by voice ("ETR two hours"). Every change is kept.
- Test: JVM tests for the countdown and reminder; server tests for the history.

**T6.20 Closeout and "safe to re-energize".** deps: T6.13, Q4. **[EXT]** (the customer's procedure) **[LEGAL]**
- Does: before a WorkOrder can be verified, a closeout checklist (the customer's safe-to-re-energize steps) is completed and signed by the worker, with name, time and location, and the signature is a revision that can't be edited. Optionally a second sign-off by a supervisor role.
- Test: server tests that a WorkOrder can't reach verified without a complete, signed checklist; a screenshot test of the checklist.

**T6.21 Report a problem to support.** deps: T2.10.
- Does: "Report a problem" in settings sends a description, app and OS version, recent redacted logs (through the existing `Redactor`) and the upload queue state to the API, which stores it for support. Never audio, transcripts or locations. The worker sees the ticket's status and the support team's replies in the app (the RAID row asks to "get feedback from support team").
- Test: a JVM test that the bundle carries no content (like T5.18's); a server test for storage.

### M6c — Dashboard and server

**T6.22 Web dashboard with a map.** deps: T6.6, T6.4.
- Does: a web app for supervisor roles: a live map of Reports and HazardFlags (pins and uncertainty clouds), a list with the T6.13 statuses, and Report detail with audio playback, transcript and revision history. Sign-in through Keycloak.
- Test: Playwright tests for sign-in, the map, the list and a status change; a role test that a field worker can't open it.

**T6.23 Map layers.** deps: T6.22. **[EXT]** (data sources and their terms)
- Does: toggleable layers for critical loads (hospitals; police and fire stations; critical water and wastewater treatment; critical-load industrial customers; chronic-condition residential customers; critical-care residential customers), prisons, substations, customer counts per feeder or area (from the customer), and weather (NWS alerts and radar). Public sources follow [33-34](../feature-research/33-34-public-data-layers.md) (HIFLD Open shut down in August 2025; prisons from the frozen archive). The two residential layers are restricted per 15 D12 **[LEGAL]**. Each layer shows its source and when it was last updated.
- Test: importer tests for each source's sample file; Playwright screenshots with each layer on.

**T6.24 Patrol zones.** deps: T6.22, T6.5.
- Does: a supervisor draws polygons on the dashboard and assigns them to Crews within a StormEvent; the phone shows its crew's zone on the T6.12 map.
- Test: server tests for zone assignment; a Playwright test that draws and assigns a zone.

**T6.25 Feature flags (RC files).** deps: T6.4.
- Does: signed per-org remote config files the phone fetches at check-in (keyword sets, Report types, thresholds, feature switches). Signed with the org key like T5.4's receipt key. A flag can turn features off or on but can never start capture (T0.7).
- Test: a JVM test that an unsigned or wrongly signed file is refused; the T0.7 contract test extended to the config schema.

**T6.26 Importer and GIS import.** deps: T6.5, Q3. **[EXT]** (the customer's GIS export)
- Does: `fieldvoice-admin import-assets` for GeoJSON, Shapefile, CSV and File Geodatabase (via GDAL) into `Asset`, with a field mapping file per customer, re-runnable without duplicates (keyed on external id). Target: 100 000 assets in under 10 minutes. Without a customer export, seed from an OSM state extract (`power=*` with `voltage`, `circuits`, `operator`, `ref`), labelled with its source and patchy coverage (15 SRV-DM-4).
- Test: import tests on sample files of each format; a re-import test that changes nothing.

**T6.27 Exports and reports.** deps: T6.6.
- Does: export Reports and HazardFlags as CSV, GeoJSON, KML, GPX and Shapefile (reusing the map writers in `legacy/`), and a per-StormEvent summary report (counts by type, severity and status, ETRs, photos) as PDF for FEMA and regulators. Three standing reports: faults by area (zone, circuit or drawn polygon), faults identified per user, faults resolved per user. Available from the dashboard and the API.
- Test: golden-file tests per format; a schema check that exports carry no fields a role may not see.

**T6.28 OMS webhook and ERP.** deps: T6.13, Q3. **[EXT]**
- Does: signed outbound webhooks (HMAC, retries, a dead-letter list) on confirmed Reports, status changes and ETR changes (15 X20), as the generic path into an OMS. The RAID's "webhook bridge **from** OMS" (inbound) is T6.33. ERP work-order sync (Maximo, SAP PM) is a follow-on ticket once the customer's system is known.
- Test: server tests for signing, retry and ordering; a webhook capture test end to end.

### M6d — Platforms and business

**T6.29 iOS research spike.** deps: Q5. **[EXT]** (Apple developer account) **[HW]** (an iPhone)
- Does: feature list idea 42. Test whether a visible-start, foreground-only shift can keep the mic and wake-word detection running on iOS, and at what battery cost. Writes a go/no-go note; no app yet.
- Test: a spike build on an iPhone running a 1 h shift; the numbers in the note.

**T6.30 Store listings.** deps: T5.13, T6.29 (for the App Store). **[EXT]**
- Does: the Play listing assets (screenshots, data safety, privacy policy URL) on top of T5.13's private Managed Play app; an App Store listing only if T6.29 says go.
- Test: the listing passes review on the internal track.

**B6.1 Demo methodology.** deps: T6.2, T6.12. **[BIZ]**
- Does: a repeatable demo script with recorded audio, a scripted route and expected results, so every demo shows the same, measured behaviour. States which results are synthetic.

**B6.2 Website.** deps: none. **[BIZ]**
- Does: a one-page site that describes only built features (the feature list's ✅ rows).

**B6.3 Data sheet.** deps: B6.1. **[BIZ]**
- Does: a two-page data sheet with measured numbers from `evals/` and T5.18, each labelled with how it was measured.

### M6e — From the Birdseye requirements (15)

New requirements and derived features from [15-birdseye-requirements.md](15-birdseye-requirements.md). The ID in brackets is the requirement or feature each ticket meets.

**T6.31 Accuracy loop: lessons learned.** deps: T6.2, T4.1. (SRV-ASR-2 to SRV-ASR-4, SRV-EXT-1, SRV-EXT-2, X1)
- Does: keep every pair of AI transcript and worker-corrected transcript (from Revisions); report word accuracy, number and asset-ID accuracy, and failure types per org and per week; build a custom vocabulary list from corrections. Add the release gate: no speech or extraction model ships if accuracy falls more than 1 percentage point on any labelled field-noise set (quiet, wind, traffic, machinery, radio). New models run in shadow mode first.
- Test: a fixture set of pairs yields the expected report; CI fails on a seeded 2-point regression.

**T6.32 Setup tool.** deps: T6.25, T6.5. (SRV-CFG-4, APP-FRM-2)
- Does: an admin screen to enter circuit names, asset ID formats, damage codes and the material catalogue, saved as the signed config of T6.25. Imports a CSV of each list.
- Test: Playwright test of the flow; the saved config validates against the template schema.

**T6.33 Inbound OMS bridge.** deps: T6.6, Q3. **[EXT]** (INT-2)
- Does: a signed inbound webhook that accepts outage events from the OMS and creates or enriches a StormEvent, marking affected circuits. A generic JSON mapping first; one vendor adapter when the pilot's OMS is known.
- Test: signature, replay and idempotency tests with an OMS fixture.

**T6.34 Smart prioritization.** deps: T6.5, T6.23. (SRV-TRI-3, WEB-6, X8)
- Does: a priority score per WorkOrder from customers affected (customer-count layer through the circuit hierarchy), critical loads on the circuit, place in the hierarchy and estimated repair time per damage code. The score's reasons are stored and shown. Weights are org settings.
- Test: scoring tests on fixtures; a Playwright test that the reasons show.

**T6.35 Mutual-aid onboarding and pre-job briefing.** deps: T2.5, T6.24, T4.4. (X11, X12)
- Does: a time-limited enrolment code scoped to one StormEvent and territory for visiting crews, which expires with the event; on first shift the phone reads a safety briefing and shows the territory map and job queue. At every shift start the phone reads open hazards and critical loads near the day's work. Read-only; nothing starts capture.
- Test: server tests that a guest credential expires and can't see outside its territory; an emulator test of the briefing.

**T6.36 Nearby crews.** deps: T2.6, T6.22. **[LEGAL]** (X6)
- Does: crew positions on the dashboard from trail batches, only during shifts; on the phone, other crews shown coarsely (zone level) unless the org allows more. Needs its own notice, and fits the rules in [10-lone-worker-safety.md](../feature-research/10-lone-worker-safety.md) about trail uploads.
- Test: server tests that positions outside a shift are never returned; a role test for coarse vs exact.

**T6.37 Duplicate fault check.** deps: T6.6. (APP-FLT-7, X13)
- Does: before a new fault is filed within 150 ft *(default)* of an open one of the same type, ask "Add to the existing report?"; a yes adds the Session to that HazardFlag.
- Test: server spatial tests; a voice-dialog test.

**T6.38 Storm drill and simulated data.** deps: T4.7, T6.6. (OPS-DATA-1, OPS-DATA-2, BIZ-1, X10)
- Does: a simulated StormEvent flagged as an exercise (never mixed into real reports): public layers staged per 33-34, simulated damage Reports with synthetic voice, crews, routes and customer counts. A script plays it through the emulator and the dashboard.
- Test: two runs give the same counts; exercise data never appears in non-exercise exports.

**T6.39 Offline territory map.** deps: T6.12. (APP-OFF-4, X21)
- Does: download self-hosted PMTiles for the worker's territory, plus assets, open faults and zones, while on Wi-Fi; the map works with no signal.
- Test: an airplane-mode emulator test; a size budget per territory.

**T6.40 Material roll-up.** deps: T6.17. (X7)
- Does: totals of material needed per StormEvent, circuit and zone on the dashboard and in exports.
- Test: golden-file counts.

**T6.41 Patrol coverage.** deps: T6.24, T6.26. (X5)
- Does: the share of each zone's spans that a crew has passed within a set distance, from trail batches.
- Test: replayed trails against fixed spans.

**T6.42 Customer identity provider, MFA and SCIM.** deps: T2.5. **[EXT]** (APP-AUTH-1, SRV-SEC-1, SRV-SEC-2)
- Does: Keycloak brokering to the customer's OIDC or SAML provider; MFA required for everyone and FIDO2 for administrators; SCIM provisioning so a removed person loses access within 15 minutes *(target)*.
- Test: brokered sign-in against a test Entra ID or Okta tenant; a SCIM deprovision test.

**T6.43 Restoration KPIs.** deps: T6.13, T6.22. (WEB-7, X9)
- Does: per StormEvent, counts by status (reported → verified) and customers still out, live on the dashboard and in the summary PDF.
- Test: golden-file counts from the drill data (T6.38).

**T6.44 Aerial and drone input.** deps: T6.10. (X17)
- Does: import geotagged drone photos and video as Reports with source `aerial`, placed by their own metadata and marked as such.
- Test: import test on sample drone files.

**T6.45 Gas restoration Pack: research.** deps: none. **[EXT]** (D14, X18)
- Does: a research note on the gas workflow: CGI tracking, meter barcode or OCR scan before shut-off or relight, the funnel (affected meters → shut off → ready for relight → relit → remaining CGIs), and PHMSA and API RP 1173 traceability. Ends with a go/no-go for gas as the second Pack.
- Test: the note exists and cites primary sources.

**T6.46 Audit, break-glass and retention on the server.** deps: T6.4, G5.0. (SRV-SEC-5 to SRV-SEC-7)
- Does: SIEM export of the audit hash chain, the hourly anchor from [26](../feature-research/26-tamper-evident-audit-log.md), break-glass access with a second approver and automatic expiry, retention per tenant and data type with verified deletion, and legal hold.
- Test: anchor verification; break-glass expiry; a retention job that deletes and logs, and skips held data.

## 3. Order and blockers

| Group | Tickets | Can start now? |
|---|---|---|
| Code and emulator only | T6.8, T6.21; T6.5 → T6.6 → T6.12, T6.13, T6.17, T6.27; T6.13 → T6.14, T6.19 | T6.8 and T6.21 yes. T6.5 waits on Q1 (through T6.4) |
| Need a decision **[EXT]** | T6.4 (Q1), T6.10, T6.11 (Q2), T6.20 (Q4), T6.26, T6.28 (Q3), T6.29, T6.30 (Q5) | Once the question is answered |
| Need an outside account or data **[EXT]** | T6.2 (STT), T6.7 (CI remote), T6.15 (after T5.15), T6.23 (data sources) | Code against fakes; done only with the real thing |
| Need hardware **[HW]** | T6.1, T6.3, T6.29 | Emulator part now; done on devices |
| Business **[BIZ]** | B6.1, B6.2, B6.3 | B6.2 yes |
| M6e, code only | T6.32, T6.34, T6.37, T6.39, T6.40, T6.41, T6.43, T6.44; T6.31 after T6.2; T6.38 after T6.6 | After T6.5/T6.6, like the rest of the fault workflow |
| M6e, need a decision or account | T6.33 (Q3), T6.42 (a test identity-provider tenant), T6.45 (D14), T6.46 (G5.0), T6.35 (T6.24) | Once answered |
| M6e, legal | T6.36 | After legal review |

Suggested order for one developer: answer Q1, then T6.4, T6.5, T6.6 (everything in the fault workflow builds on the data model), then T6.12, T6.13, T6.22, then T6.14, T6.17, T6.19, T6.27. T6.8 and T6.21 fit in anywhere. T6.2 starts as soon as an STT engine is chosen.

The same tickets in the OneNote's 12-week phases (15 §9): weeks 1–3 data model and asset import (T6.4–T6.6, T6.26, T6.32); weeks 4–7 offline field app (T6.10–T6.14, T6.16, T6.17, T6.37, T6.39, T6.8); weeks 8–10 dispatch dashboard (T6.22–T6.24, T6.15, T6.19, T6.20, T6.34, T6.43); weeks 11–12 storm drill and export (T6.27, T6.28, T6.38, B6.1). T6.2 and T6.31 run beside all four.
