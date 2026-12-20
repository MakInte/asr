# Birdseye server: implementation plan for features that need no utility system link

## Context (read first)

**Product.** Birdseye (code name FieldVoice) is a voice-first, offline-first Android app (Kotlin/Compose) plus a server, used by line crews for storm damage assessment and restoration. Buyers are small and mid-sized US electric co-ops and municipal utilities, later investor-owned utilities. Two-developer team. US English only.

**Hard constraint: on-premises only.** The buyers accept nothing hosted outside the utility and no outside services. The server runs as one appliance on the utility's own hardware or VMs (Docker Compose, no Kubernetes), updated from signed offline bundles. It makes **no outbound internet connections**: no phone-home, no telemetry, no FCM, no Play Integrity, no cloud STT/LLM, no hosted map tiles, no AWS anchors. Public data (OSM, critical-load datasets, imagery) arrives as signed offline imports.

**Scope of this plan.** Only server and dashboard features that work **without any connection to the utility's operational systems**: SCADA, ADMS/DMS, OMS, AMI/meter data, CIS/billing, IVR, ERP/work management (Maximo, SAP), or a live GIS server. Where a feature can use the utility's data, it gets it from a **file the utility exports and an admin uploads** (CSV, GeoJSON, Shapefile, File Geodatabase), never from a live link.

**Where things are.**
- Code: `~/Projects/asr-android-app`, branch `android-app`. Server: `services/api` (FastAPI, `src/fieldvoice_api/`, Alembic migrations in `src/fieldvoice_api/migrations/versions/`, tests in `services/api/tests/`). Build env for Android: `JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"`, `ANDROID_HOME=~/Library/Android/sdk`.
- Spec (uncommitted drafts): `~/Projects/asr-feature-research/docs/android-research/15-birdseye-requirements.md` (requirement IDs APP-/SRV-/WEB-/INT-, derived features X1–X21), `14-utility-gap-plan.md` (tickets T6.x), `docs/feature-list.md` §K.
- Architecture: `~/Projects/asr/reports/Birdseye on premises server architecture.md` (component table, egress statement, conflicting spec rows).

**Stack today.** FastAPI; Postgres 18 + PostGIS with row-level security per org; Procrastinate queue; Garage S3 (to be replaced by SeaweedFS); Keycloak with DPoP tokens and Android key attestation; Docker Compose. Roles in `auth.py`: `field_worker`, `supervisor`, `admin`, `auditor`.

**Already built on the server** (don't rebuild): sessions with resumable chunk upload, finalize/discard/draft/result; reports with confirmations and revisions; devices with attestation, push token, trail batches; HazardFlag table, API (`/hazard-flags`, `/transitions`), status state machine (`reported → assigned → in_progress → remediated → verified`, plus `cancelled`, `duplicate`), duplicate check and nearby query (`faults.py`; its `MAY` permission table is provisional); support tickets (`support.py`); telemetry metrics; signed receipts; audit hash chain; admin CLI (`fieldvoice-admin`). STT is a **stub** (`stub.py`). Tables: `app.org, app_user, device, device_seal, device_trail, trail_batch, session, audio_chunk, session_draft, session_events_part, session_result, context_event, report, report_revision, hazard_flag, hazard_flag_revision, support_ticket, audit_event, receipt_key, upload_key, attestation_override, dpop_jti`.

**Working rules.**
- Each ticket is several small, logical commits; never squash. Don't push unless asked.
- Tests first or alongside; every item below has a "done when" test.
- Pitch claims cite only built, measured results; label synthetic data as synthetic.
- Never add a dependency that calls the internet at runtime. Add a CI check that fails on outbound hosts in config and on `com.google.firebase` / `com.google.android.gms` in the app.
- Keep the user's data private; never send it to outside services.

## 1. What is in and out of scope

### A. Fully standalone (no utility data needed)
Speech-to-text and extraction (SRV-ASR-1..4, SRV-EXT-1/2), correction learning (X1), org configuration and setup tool (SRV-CFG-1..4), core data model (StormEvent, Crew, WorkOrder, PatrolZone, CrewAlert, Guide, Template, MaterialItem, SignOff), faults (built), crew alerts for roadblock and flooding (APP-ALR-1..3), hazard fast path (X4), triage queue and dashboard (SRV-TRI-1/2, WEB-1, WEB-3..6, WEB-8), patrol zones, ETR on WorkOrders (internal only), guides, closeout sign-off and checklist, photo storage with before/after rule, reports by area and user (SRV-RPT-1..3), exports and storm summary PDF (SRV-RPT-4), evidence pack (X14), material roll-up (X7), restoration funnel and KPIs (X9, WEB-7 except "customers still out"), patrol coverage (X5), fleet health (X16), mutual-aid onboarding (X11), pre-job briefing (X12), storm drill (X10), drone photo import (X17), nearby crews (X6, needs legal review), roles × territory × work function (SRV-SEC-3), local Keycloak accounts with MFA, audit with local time-stamps and anchors, break-glass, retention (SRV-SEC-5..7), offline map tiles from OSM, and the whole appliance (packaging, backups, monitoring, support bundle, licence).

### B. Standalone with a file the utility exports (manual upload, no live link)
- **Asset register** (SRV-DM-3/5): poles, spans, transformers, circuits, substations from a GIS export. Fallback with no file: OSM seed (SRV-DM-4), which is public.
- **Customer counts per circuit or transformer**: a CSV exported from CIS. Feeds X8 and prioritization.
- **Critical loads**: public datasets as an offline pack (hospitals, water, emergency services); the utility's own critical-customer list as a CSV. Critical-care and chronic-condition residential customers are a restricted layer (D12) and need legal review.
- **Material catalogue, damage codes, circuit names**: entered in the setup tool or uploaded as a spreadsheet.
- **Directory sign-in through Active Directory/LDAP**: optional. Start with Keycloak-local accounts; AD federation is IT plumbing, not an operational system, and can come later.

### C. Out of scope (needs a live link to an operational system)
- Inbound outage events from the OMS, and MultiSpeak (INT-2, T6.33).
- ERP or work-management work-order sync (INT-4).
- ETR roll-up sent to the OMS or customer messaging (X20).
- Live "customers still out", SCADA breaker or switch states, AMI last-gasp, live CIS lookups.
- SCIM provisioning from a cloud directory (SRV-SEC-2) and cloud IdP brokering.
- Live weather (NWS) and Google's attestation revocation list: outside internet. Use an offline import or leave off.

Design rule for scope C: leave **seams**, not code. StormEvent, WorkOrder and HazardFlag carry an optional `external_ref` and `source` field, and an events outbox exists (phase 0), so a later OMS or webhook adapter plugs in without schema changes. Build the generic signed-webhook sender (INT-3) only if a customer names an internal target.

## 2. Decisions to confirm before starting

1. **Permission table (Q1/D6).** Permission role × work function × territory. Until the pilot confirms it, keep the four current roles and the provisional `MAY` table, and put new permissions in one table so they change in one place.
2. **Defaults** marked *(default)* in doc 15: alert radius 10 mi, roadblock expiry 12 h, flooding expiry 24 h, duplicate distance 150 ft, nearby radius 5 mi. All become org settings.
3. **After photo required before `remediated`** (APP-PHO-4): default yes, org can turn off.
4. **Storm summary PDF format** (FEMA PA Category F / state regulator): start with a generic layout; confirm later.
5. **Restate the conflicting spec rows** listed in the architecture report (SRV-OPS-3, SRV-ASR-1, APP-ALR-4, T5.13–T5.15, T6.46, APP-PLT-4) before building anything that depends on them.

## 3. Phases

Each item: what to build, then **Done when**. Ticket numbers refer to doc 14.

### Phase 0 — Foundations for the appliance (about 1.5 weeks)

0.1 **Replace Garage with SeaweedFS** in Compose, with versioning and an Object Lock (compliance mode) evidence bucket. Keep the S3 client code unchanged. **Done when** the existing upload tests pass against SeaweedFS and a test proves a locked object can't be deleted.

0.2 **Per-class Procrastinate queues**: `safety`, `ingest`, `stt`, `extract`, `geo`, `notify`, `export`, `import`, `maint`, each with its own worker concurrency. Steps are idempotent on `(upload_id, step)` and enqueue the next step in the same transaction. Check whether Procrastinate fires a NOTIFY per job; if so, document it and keep it off hot write paths. **Done when** a test floods `stt` and a `safety` job still runs within 1 s.

0.3 **PgBouncer (transaction mode)** with tenant context set by `SET LOCAL` and `FORCE ROW LEVEL SECURITY` on every tenant table under a non-owner role. **Done when** an RLS test through PgBouncer shows no cross-org leakage with pooled connections.

0.4 **Events outbox + SSE relay.** One `app.event` table with monotonic `seq`; endpoints `GET /events/device` (phones) and `GET /events/dashboard` (browsers), heartbeat every 30 s, `Last-Event-ID` replay, content-free payloads (`{"t":"sync","type":"crew_alert"}`). Replaces FCM (T5.15). **Done when** a test disconnects mid-stream, reconnects with `Last-Event-ID`, and gets every missed event exactly once.

0.5 **Access model** (SRV-SEC-3, T6.4): tables for permission role, work function and territory (a PostGIS polygon); RLS policies and an API dependency that checks all three. **Done when** table-driven tests cover each role × territory case on HazardFlag and Report.

0.6 **Layered org configuration** (SRV-CFG-1..3, T6.25): platform → tenant → work function → device/user; lower layers can tighten but never loosen; config files signed with the org key; schema forbids any setting that starts capture. **Done when** merge tests and signature-rejection tests pass.

### Phase 1 — Data model and asset import (about 2 weeks)

1.1 **Core entities** (SRV-DM-1/2, T6.5): `storm_event`, `asset` (with `external_id`, `source`, geometry, type, attributes), `crew`, `crew_member`, `work_order` (links HazardFlags, crew, ETR, priority), `patrol_zone`, `crew_alert`, `guide`, `template`, `material_item`, `sign_off`, `critical_load`, `customer_count`. Every table carries `org_id`, RLS, Revision history where workers edit it, and optional `external_ref`. **Done when** migrations go up and down, and Kotlin ↔ Python JSON round-trip tests pass for the phone-facing ones.

1.2 **Asset hierarchy** (SRV-DM-5): substation → circuit → span → pole/equipment. **Done when** a query returns every open fault on a circuit, including its child spans.

1.3 **File importer** (SRV-DM-3, T6.26): `birdseye import assets <file>` and an admin upload endpoint; GeoJSON, CSV with lat/lon or WKT, Shapefile, File Geodatabase through GDAL/`ogr2ogr`; a column-mapping step; upsert on `external_id`; a dry-run report of counts and rejects. Runs on the `import` queue. **Done when** each format has a test, re-import changes nothing, and 100 000 assets import in under 10 minutes on the dev box (record the measured time).

1.4 **OSM seed** (SRV-DM-4): import `power=*` features from an offline Geofabrik state extract, keeping `voltage`, `circuits`, `operator`, `ref`; mark `source=osm` and show coverage. **Done when** a state-extract test imports and the dashboard labels OSM assets.

1.5 **Customer counts and critical loads from files**: CSV upload keyed by circuit or transformer ID; public critical-load pack (hospitals, water and wastewater, police and fire, prisons) as a signed offline data pack with source and date. Restricted residential layers stored but hidden from field roles (D12). **Done when** import tests pass and a role test shows field workers get counts, not premises.

1.6 **Setup tool API** (SRV-CFG-4, T6.32): endpoints to manage circuit names, asset ID formats (regex), damage codes, hazard types, material catalogue and checklist templates; spreadsheet upload for the catalogue. **Done when** results validate against the template schema. (The UI comes in phase 4.)

### Phase 2 — Real speech and extraction on the local GPU (about 2.5 weeks, runs beside phases 1 and 3)

2.1 **STT worker** (SRV-ASR-1, T6.2): replace `stub.py` with Parakeet TDT 0.6B v2 (NeMo or ONNX) in an `ai` container. Model weights load from a local path delivered in the bundle; nothing downloads at runtime. Keep a worker interface so Whisper turbo can run in shadow. Phrase boosting from the org's street, circuit and equipment names. **Done when** a real transcript replaces the stub end to end and the container starts with networking disabled.

2.2 **Extraction** (SRV-EXT-1, T6.17): Qwen3-8B (or 4B) on vLLM with JSON-schema-constrained output into the DamageReport fields (asset condition, hazard, material and quantity, asset ID, severity). Rule: the AI may raise severity, never lower it; safety hazards are marked urgent. **Done when** fixture tests pass and urgent hazards skip review.

2.3 **Verifier** (SRV-EXT-2, T6.16, X2): every number and asset ID in the fields must appear in the transcript and, for asset IDs, exist in the register near the worker's location; anything unverified is flagged, never accepted silently. Start from the `legacy/` number checker. **Done when** verifier tests cover a misheard pole number and an asset 2 miles away.

2.4 **Accuracy loop** (SRV-ASR-3/4, T6.31, X1): store every AI-transcript / worker-corrected pair; a weekly report of word error rate and failure types per org; corrections feed the boost list; a CI gate blocks a model that loses more than 1 point on any `evals/` test set. **Done when** the report builds from fixtures and the gate fails on a planted regression.

2.5 **GPU sizing check** (measurement M3): Parakeet and the 8B model together on one 24 GB card under a simulated burst. Record the numbers in `evals/`; don't claim them before measuring.

### Phase 3 — Field operations on the server (about 2 weeks)

3.1 **Crew alerts** (APP-ALR-1..3, T6.15): `POST /crew-alerts` (roadblock, flooding); crews whose last trail point is within the alert radius get an SSE event; alerts expire (12 h / 24 h defaults); any crew can clear one and is credited. **Done when** tests cover who is notified, expiry and clearing.

3.2 **Hazard fast path** (X4): an urgent Session creates an unconfirmed HazardFlag at once on the `safety` queue and alerts nearby crews, before STT finishes. "On the map" depends only on the hazard JSON and GPS fix. **Done when** a test shows the flag and alert exist while the STT job is still queued.

3.3 **WorkOrders and ETR** (T6.19): create from one or more HazardFlags, assign to a crew, set and change ETR; SSE event on change. ETR stays internal (nothing is sent to an OMS). **Done when** API tests cover assignment, ETR change history and permissions.

3.4 **Photos** (T6.10, T6.11, APP-PHO-1/4): store encrypted photos in SeaweedFS linked to Session and HazardFlag; time and place from the signed manifest, not EXIF; drawings as a separate layer; before/after pairing; the `remediated` transition refused without an after photo when the org setting is on. **Done when** the transition test and the location-matches-trail test pass.

3.5 **Closeout** (T6.20, APP-CLS-2/3): immutable SignOff Revision with name, time and location; the org's "Safe to Re-Energize" checklist template must be complete before `verified`. **Done when** tests show both rules are enforced.

3.6 **Guides** (T6.18): versioned guide list per work function, files in object storage, a manifest the phone syncs for offline use. **Done when** a version bump test passes.

3.7 **Mutual-aid onboarding and briefing** (X11, X12, T6.35): time-limited enrolment code scoped to one StormEvent and territory; creates Keycloak-local "storm guest" accounts that expire; a briefing endpoint returns open hazards and critical loads near the day's work for spoken read-out. **Done when** an expired code is refused, a guest sees only their territory, and the briefing respects the restricted layer.

3.8 **Nearby crews** (X6, T6.36) — **build only after legal review.** Crew positions from trail batches during shifts only, coarse for phones. Ship behind an org setting that defaults off.

### Phase 4 — Web dashboard (about 3 weeks)

React + MapLibre GL JS; no external fonts, CDNs or tile services. Martin serves live asset and fault tiles; the basemap is a PMTiles file built from an offline Protomaps/Planetiler extract.

4.1 **Map and live queue** (WEB-1, WEB-5, SRV-TRI-1, T6.22): assets, faults (red/green and distinct shapes), crew alerts; a filterable queue by StormEvent, territory, status and severity, updated over SSE. **Done when** a Playwright test passes and the map renders 100 000 assets smoothly (record frame time).

4.2 **Report detail** (WEB-8): audio playback, transcript, extracted fields with verifier flags, photos, trail and Revision history.

4.3 **Patrol zones** (WEB-3, T6.24): draw polygons, assign to crews within a StormEvent.

4.4 **Triage and dispatch** (WEB-6): assign faults to crews, create WorkOrders, set ETR, see the priority score with its reasons.

4.5 **Smart prioritization** (SRV-TRI-3, T6.34, X8): score from customers affected (from the uploaded counts, if present), critical loads on the circuit, place in the hierarchy and estimated repair time; every score lists its reasons and says which inputs were missing. **Done when** scoring fixtures pass with and without customer counts.

4.6 **Layers** (WEB-2, WEB-4, T6.23): critical loads, customer counts, prisons, roadblocks, flooding; each shows source and date; restricted layers by role. Weather only from a manual import.

4.7 **KPIs and funnel** (WEB-7, X9, T6.43): per StormEvent, counts by fault status and time in each status. "Customers still out" is shown only as an estimate from uploaded counts and open faults, labelled as such. **Done when** golden-file count tests pass.

4.8 **Patrol coverage** (X5, T6.41): share of each zone's spans a crew has passed within N feet, from trail batches. **Material roll-up** (X7, T6.40): totals per StormEvent, circuit and zone. **Fleet health** (X16): last upload, queue depth, battery, app version per device.

4.9 **Setup tool UI** (SRV-CFG-4): screens over the phase 1.6 API. **Done when** a Playwright test configures a new org from scratch without a developer.

### Phase 5 — Reports, exports and evidence (about 1.5 weeks)

5.1 **Reports** (SRV-RPT-1..3, T6.27): faults by area (zone, circuit, drawn polygon), identified per user, resolved per user.

5.2 **Exports** (SRV-RPT-4): CSV, GeoJSON, KML, Shapefile, and a storm summary PDF (damage by type, location and date, photos, costs where known). Exports omit fields the caller can't see. Also expose read-only OGC API Features so GIS staff can pull layers into ArcGIS Pro or Enterprise on their own network. **Done when** golden files per format and a role-filter test pass.

5.3 **Evidence pack per WorkOrder** (X14): audio, transcript, Revisions, before/after photos, sign-off, hashes, the signed receipt, and the covering anchor and time-stamp token, plus a stand-alone verifier script.

5.4 **Audit anchoring, local** (SRV-SEC-5, T6.46 restated): checkpoint every 15 minutes with chain head and Merkle root; RFC 3161 time-stamp from a local TSA (key in TPM or file for dev); a daily signed anchor file the records officer receives by internal email or download; SIEM export as syslog/JSON lines. **Done when** a tamper test on a past audit row is detected by the verifier.

5.5 **Break-glass and retention** (SRV-SEC-6/7): second-approver access that expires and is flagged; retention rules per data type with verified deletion and legal hold (Object Lock respected).

### Phase 6 — Appliance delivery and storm drill (about 2 weeks)

6.1 **`birdseye` CLI**: `install`, `upgrade` (verify cosign signature → snapshot Postgres → migrate under an advisory lock → swap tags → health check → roll back on failure), `backup`, `restore`, `preflight`, `support-bundle`, `licence`.

6.2 **Release bundle**: OCI images, Compose files, migrations, sha256 manifest with minimum from-version, CycloneDX SBOM, cosign signature; model weights as a separate signed artefact. Expand/contract migrations so N-1 code runs on the N schema.

6.3 **Backups** (SRV-OPS-2): WAL archiving every ≤60 s plus full backups to a second disk or NAS; SeaweedFS copied hourly; a scripted restore drill. **Done when** a restore drill meets RPO 15 min / RTO 4 h on the dev box (record it).

6.4 **Monitoring**: Prometheus, Loki, Grafana with dashboards for queue depth per class, STT/LLM latency, GPU, backup age, certificate expiry; alerts to the customer's SMTP. No vendor telemetry.

6.5 **Support bundle**: logs, metrics, versions, secret-stripped config; drops fields tagged `pii`, `location`, `audio_ref`; shows the contents before writing the file.

6.6 **Offline licence**: Ed25519-signed JSON checked locally; expiry shows a banner, never locks out during a storm.

6.7 **Egress test** (M8): run the appliance in a lab with outbound traffic blocked and DNS logged; the test fails on any outside lookup. This proves the "no outside calls" claim.

6.8 **Storm drill mode** (X10, T6.38): a simulated StormEvent flagged as an exercise, with synthetic voice Reports, crews and routes played through real phones; drill data is excluded from real KPIs and exports. **Done when** two dry runs give the same result.

High availability (two nodes plus a witness, Patroni + etcd) is **deferred** until a pilot asks for it; tier 0 (one box, good backups) comes first.

## 4. Order and dependencies

| Weeks | Work | Depends on |
|---|---|---|
| 1–2 | Phase 0 | Nothing |
| 2–4 | Phase 1 | 0.5 access model, 0.6 config |
| 2–6 | Phase 2 (in parallel) | A GPU dev box; `evals/` field-noise sets |
| 4–6 | Phase 3 | Phase 1 entities, 0.4 SSE |
| 6–9 | Phase 4 | Phases 1 and 3 |
| 9–10 | Phase 5 | Phase 3 |
| 10–12 | Phase 6 | Everything; 6.5 support bundle can start early |

Start with **0.1 SeaweedFS** and **0.4 events outbox + SSE**: most later items depend on them, and they replace the two pieces (Garage, FCM) that break the on-premises rule.

## 5. Measurements this plan must produce (not claims)

- 100 000-asset import time (1.3).
- Word error rate and asset-ID exact match on labelled field-noise sets, Parakeet vs Whisper turbo (2.4).
- STT + 8B extraction on one 24 GB card under a burst; 95 % of uploads on the map within 5 minutes (2.5, SRV-TRI-2).
- Map frame time with 100 000 assets (4.1).
- Restore drill RPO/RTO (6.3).
- Egress test result (6.7).
- Battery cost of the phone holding the SSE connection through a shift (needs a real device; phone side).
