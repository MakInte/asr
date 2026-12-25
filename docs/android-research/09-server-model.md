# 09 — Server model (implementation-ready design)

Status: design, 2026-12-10, branch `android-app`. This turns the server half of [07-architecture.md](07-architecture.md) into an API contract, a database schema, a job pipeline, state machines, package interfaces, deployment files, SLOs and a test plan. No code is in the repo yet. Everything below is a specification for Phase 1–3 (07 §8).

Inputs: 07 (decisions), 05 (geo engine, extraction, RAG, FieldReport schema), 06 (STT, backend shape), 02 (what `vrec` contains and what to port), 04 §4.4 (dashboard status workflow).

Conventions: **[V]** = checked against the primary source on 2026-12-10 (URL in §12). **[measure]** = a number to confirm in Phase 0/1. **[decide]** = an open choice with a default picked here. Security design lives in a separate document being written in parallel (referred to as **SEC**, now at `10-android-security.md` (phone) and `11-server-security.md` (server)). §11 lists where it plugs in. This document doesn't duplicate it.

---

## 0. Changes from 07, and pinned versions

Two choices in 07/06 are updated by what the sources say today:

| Item | 07/06 said | This model | Why |
|---|---|---|---|
| Postgres major | 16 | **18** (18.7) | 19.0 came out on 2026-11-19, which is too new for an extension stack. 18 is a year old and supported until 2030-11 [V]. It adds built-in `uuidv7()` [V], which this schema uses for time-ordered keys |
| pgvector | unspecified | **0.8.7**, not 1.0.0 | 1.0.0 was released 2026-12-08, two days ago [V]. Move to it after it has been out for a while. 1.0 turns on HNSW iterative scans by default. On 0.8.x we set `hnsw.iterative_scan` explicitly (§3.8) so the move doesn't change behaviour |
| Upload | tus (06) | chunk PUTs (07) | Unchanged from 07. Spelled out in §2 |
| SSE | `sse-starlette` implied | **FastAPI built-in** `fastapi.sse.EventSourceResponse` (needs FastAPI ≥ 0.135.0) [V] | One dependency fewer. It sends a keep-alive `ping` comment every 15 s and sets `X-Accel-Buffering: no` [V]. `Last-Event-ID` is read by our code, not by FastAPI [V] |

Pinned versions. The rule is the newest stable release that is at least two weeks old on 2026-12-10. In the pilot, also pin images by digest.

| Component | Pin | Released / tag date | Source |
|---|---|---|---|
| Postgres + PostGIS | `postgis/postgis:18-3.7` (PostGIS 3.7.0 released 2026-10-30) | tag rebuilt 2026-12-07 | Docker Hub, postgis.net [V] |
| pgvector | `postgresql-18-pgvector` 0.8.7 (apt, PGDG) | 2026-10-01 | pgvector CHANGELOG [V] |
| Procrastinate | 3.12.0 (Python ≥ 3.11, Postgres ≥ 13) | 2026-11-19 | PyPI [V] |
| FastAPI | newest 0.1xx that is at least 2 weeks old, and ≥ 0.135.0 for SSE. The latest is 0.166.0 (2026-12-09, too new) | — | PyPI [V] |
| Keycloak | `quay.io/keycloak/keycloak:26.8.2` | 2026-11-05 | GitHub releases [V] |
| Object store | `dxflrs/garage:v2.6.0` | 2026-11-24 | Docker Hub [V]. AGPL: we run it unmodified as a separate service |
| Caddy | `caddy:2.11.9` | 2026-11-05 | GitHub releases [V] |
| vLLM | `vllm/vllm-openai:v0.34.0` (not v0.35.0, which is from 2026-12-09) | 2026-11-16 | Docker Hub [V] |
| PMTiles server | `protomaps/go-pmtiles:v1.31.2` | 2026-07-22 | Docker Hub [V] |
| Dev observability | `grafana/otel-lgtm:0.41.1` | 2026-11-20 | Docker Hub [V] |
| Python | 3.12 (vrec is on 3.12.13; 02 §1.2) | — | — |

---

## 1. Service topology and request path

```
phone / dashboard
   │ HTTPS
Caddy ──/api/*──► api (FastAPI, uvicorn, N processes)
      ──/auth/*─► keycloak
      ──/tiles/*► go-pmtiles
      ──/*──────► dashboard (static)
api ──psycopg3 pool (role fv_app)──► Postgres 18 (schemas: app, geo, procrastinate)
api ──S3 API──► Garage (buckets: fv-audio, fv-docs, fv-exports)
workers (procrastinate) ──same pool / same role──► Postgres; ──► Garage; ──► vLLM / ASR engine
api ◄── LISTEN fv_outbox ── Postgres (SSE fan-out)
notify worker ──► FCM HTTP v1, webhooks
```

**Database access.** Use psycopg 3 with an `AsyncConnectionPool` and a thin repository layer of hand-written SQL files. There is no ORM. Reason: Procrastinate's `PsycopgConnector` can defer a job **on a connection we already hold** (`task.configure(connection=conn).defer_async(...)`), so the INSERT of the job and the write of the row it refers to commit together [V]. Alembic still runs migrations, using raw SQL `op.execute`.

**Tenant context on every transaction.** Every request and every job runs inside one transaction that first does:

```sql
SELECT set_config('app.org_id',   $1, true),   -- true = local to this transaction (SET LOCAL)
       set_config('app.user_id',  $2, true),
       set_config('app.roles',    $3, true),   -- comma list from the token
       set_config('app.actor',    $4, true),   -- 'user:<uuid>' | 'device:<uuid>' | 'job:<task>:<job_id>'
       set_config('app.request_id', $5, true);
```

`set_config(..., true)` is the function form of `SET LOCAL`. Use it because `SET LOCAL` can't take bind parameters. The value disappears at COMMIT or ROLLBACK, so a pooled connection never carries one tenant's context into another request. This also works behind PgBouncer in transaction mode.

```python
# services/api/fieldvoice_api/db.py  (sketch)
@asynccontextmanager
async def tenant_tx(ctx: TenantCtx) -> AsyncIterator[AsyncConnection]:
    async with pool.connection() as conn:
        async with conn.transaction():
            await conn.execute(SET_CTX_SQL, (str(ctx.org_id), str(ctx.user_id),
                               ",".join(ctx.roles), ctx.actor, ctx.request_id))
            yield conn
```

Handlers open `tenant_tx` **inside** the endpoint function and return only after it has committed. This is what makes acks durable (the 200 means the data is committed, as `receiver.py` guarantees today; 02 §2). Handlers don't rely on when a dependency's teardown runs relative to sending the response.

---

## 2. API specification

### 2.1 Conventions

| Topic | Rule |
|---|---|
| Base | `/api/v1`. Additive changes keep v1. A breaking change means `/api/v2`, with both served for one Android release cycle |
| Auth | `Authorization: Bearer <access token>` from Keycloak (OIDC). The API validates the signature against the realm JWKS, plus `iss`, `aud`, `exp` (SEC owns the details). **Org** comes from the token's `organization` claim. Keycloak puts organisation membership in an `organization` claim when the client requests the `organization` scope. The id is included only if the *Organization Membership* mapper has **Add organization id** on [V]. The API requires exactly one organisation per token. The phone requests `organization:<alias>`, and a multi-org user picks at login [V] |
| Roles | Realm roles `field_worker`, `supervisor`, `admin`, `auditor`, plus a client-credentials `service` role for integrations. Device-bound tokens: §2.3 `devices` and SEC |
| IDs | Sessions: a **ULID** made on the phone (26 chars, Crockford base32). Everything else: server `uuidv7` |
| Errors | `application/problem+json` (RFC 9457) with `type`, `title`, `status`, `detail`, `instance`, plus `code` (stable machine string, §2.5) and `request_id` |
| Idempotency | (a) `PUT` on a client-chosen ID is idempotent by construction. (b) Every non-idempotent `POST` accepts `Idempotency-Key` (≤ 64 chars). The server stores (org, key) → (request hash, status, body) for 48 h. A replay with the same hash returns the stored response with `Idempotent-Replayed: true`. A replay with a different hash returns 422 `idempotency_key_reused` |
| Concurrency | Mutable resources (`report`, `retention`, `engines`) return `ETag: "<version>"`. Mutations require `If-Match`. A mismatch returns 412 `version_conflict` with the current representation |
| Pagination | Cursor-based: `?limit=` (≤ 500) and `?cursor=` (opaque, encodes `(sort_key, id)`). The response has `next_cursor` |
| Time | RFC 3339 UTC in responses. The phone also sends monotonic ns in events |
| Geo | GeoJSON, WGS84, `[lon, lat]`. `bbox=w,s,e,n` |
| Content digests | Chunk bodies carry `Repr-Digest: sha-256=:<base64>:` (RFC 9530, Structured Field byte sequence [V]). The hex sha256 in the manifest is the same value in another encoding |
| Rate limits | `429` with `Retry-After`. Limits per device and per org (values: SEC) |
| Tracing | `traceparent` is accepted and propagated. `X-Request-Id` is echoed |

### 2.2 Endpoint inventory

Roles: FW = field_worker, SV = supervisor, AD = admin, AU = auditor, SVC = service, DEV = a device-bound token of an enrolled device (still a user token, §2.3). "Own" means the caller authored it.

| # | Method & path | Roles | Idempotency | Purpose |
|---|---|---|---|---|
| **Devices** |||||
| D1 | `POST /devices` | FW, SV | `Idempotency-Key` + unique `install_id` | Enrol this install: public key, attestation, FCM token → `device_id` |
| D2 | `GET /devices` / `GET /devices/{id}` | FW (own), SV, AD | — | List or read devices |
| D3 | `PUT /devices/{id}/push-token` | DEV | PUT | Rotate the FCM token |
| D4 | `PUT /devices/{id}/trail/{batch_id}` | DEV | PUT; rows deduped on `(device_id, t_utc)` | Location trail batch (NDJSON). Also uploaded outside a session, for "behind me" |
| D5 | `POST /devices/{id}/heartbeat` | DEV | none needed (last write wins) | Listening state, battery, app version (crew panel, 04 §4) |
| D6 | `DELETE /devices/{id}` | FW (own), AD | idempotent | Revoke |
| **Sessions and upload** |||||
| S1 | `PUT /sessions/{sid}` | DEV | PUT; same body → 200, different immutable fields → 409 | Create or read the session from `manifest.json` |
| S2 | `PUT /sessions/{sid}/chunks/{seq}` | DEV | PUT keyed on (sid, seq) + sha256 | Upload one FLAC chunk. **The 2xx comes only after the object and the row are both durable** |
| S3 | `HEAD /sessions/{sid}/chunks/{seq}` | DEV | — | Resume check. 200 with `Repr-Digest`, or 404 |
| S4 | `PUT /sessions/{sid}/events/{part}` | DEV | PUT keyed on (sid, part) + sha256 | `events.jsonl` part (NDJSON) |
| S5 | `PUT /sessions/{sid}/draft` | DEV | PUT | Optional on-device transcript |
| S6 | `POST /sessions/{sid}/finalize` | DEV | idempotent: a second call returns the current state | Declares `chunk_count` and digests. The server checks completeness and starts the pipeline in the same transaction |
| S7 | `GET /sessions/{sid}` | FW (own), SV, AU | — | State, stage, missing chunks, links |
| S8 | `GET /sessions` | FW (own), SV, AU | — | List, filterable by user, device, state, time |
| S9 | `GET /sessions/{sid}/result` | FW (own), SV | — | **Review bundle**: transcript, draft report(s), geometry, spoken summary, Q&A answer. What the phone fetches after FCM |
| S10 | `GET /sessions/{sid}/transcripts` (`?kind=`) | FW (own), SV, AU | — | All transcript versions |
| S11 | `GET /sessions/{sid}/audio?variant=raw\|playback` | FW (own), SV, AU | — | 302 to a short-lived presigned URL (TTL: SEC) |
| S12 | `GET /sessions/{sid}/trail` | FW (own), SV | — | GeoJSON LineString with timestamps, the slice the geo engine used |
| S13 | `POST /sessions/{sid}/reprocess` | AD | `Idempotency-Key` | Re-run from `stage` with the org's current engines (priority 0) |
| **Reports** |||||
| R1 | `GET /reports` | FW (own), SV, AU | — | Dashboard list. Filters in §2.4 |
| R2 | `GET /reports.geojson` | SV, AU | — | Same filters, FeatureCollection for MapLibre |
| R3 | `GET /reports/{rid}` | FW (own), SV, AU | — | Full FieldReport (05 §7 schema) + `ETag` |
| R4 | `POST /reports/{rid}/confirmations` | FW (own) | `Idempotency-Key`; `If-Match` | confirm / cancel / auto-accept-ack from the phone, by voice or on screen |
| R5 | `POST /reports/{rid}/revisions` | FW (own, until resolved), SV | `Idempotency-Key`; `If-Match` | Edit fields, transcript words, pin, type. The server may re-run from extract (§4.6) |
| R6 | `GET /reports/{rid}/revisions` | FW (own), SV, AU | — | History with diffs |
| R7 | `POST /reports/{rid}/transitions` | SV (FW only `needs_info` replies) | `Idempotency-Key`; `If-Match` | Status workflow: ack, dispatch, resolve, reopen, needs_info (§5.2) |
| R8 | `POST /reports/{rid}/merge` | SV | `Idempotency-Key`; `If-Match` on both | Mark as duplicate of another report and move its evidence there |
| R9 | `POST /reports/{rid}/questions` | SV | `Idempotency-Key` | "Ask the worker". Pushed to the device, and the spoken reply attaches |
| R10 | `GET /reports/{rid}/duplicates` | SV | — | Suggested duplicates: H3 overlap + same type + ±30 min |
| **Dashboard queries** |||||
| Q1 | `GET /dashboard/timeline` | SV, AU | — | Counts by bucket (`5m\|1h\|1d`) × status/type/severity over `[from, to)` |
| Q2 | `GET /dashboard/kpi` | SV, AU | — | New / Ack / Dispatched / Resolved counts, median time-to-ack, SLA breaches |
| Q3 | `GET /dashboard/crews` | SV | — | Latest position, heartbeat and open reports per crew member |
| Q4 | `GET /tiles/reports/{z}/{x}/{y}.mvt` | SV, AU | — | Optional (Phase 3): reports as vector tiles via `ST_AsMVT` (§3.9) |
| **Stream** |||||
| E1 | `GET /stream` | all | resumable via `Last-Event-ID` | SSE: `session.state`, `report.created/updated/urgent`, `qa.answered`, `export.ready` |
| **Protocols and Q&A** |||||
| P1 | `POST /protocols` | AD | `Idempotency-Key` + content sha256 | Multipart upload (PDF/DOCX/MD) → new doc or new version → `ingest` job |
| P2 | `GET /protocols`, `GET /protocols/{doc}` , `GET /protocols/{doc}/versions` | FW, SV, AD, AU | — | List and read (FW sees only active versions) |
| P3 | `PATCH /protocols/{doc}` | AD | `If-Match` | Title, tags, `safety_critical`, active version |
| P4 | `DELETE /protocols/{doc}` | AD | idempotent | Archive. Chunks stop being retrieved, rows are kept for audit |
| P5 | `GET /protocols/{doc}/versions/{v}/chunks` | AD, AU | — | Check chunking and ingest result |
| A1 | `POST /qa` | FW, SV | `Idempotency-Key` | Typed question → 202 + `qa_id`. Spoken questions arrive through sessions instead |
| A2 | `GET /qa/{qa_id}` | asker, SV, AU | — | Answer with verbatim citations, or a refusal |
| **Exports** |||||
| X1 | `POST /exports` | SV, AU | `Idempotency-Key` | `{format: geojson\|kml\|gpx\|csv, filter}` → 202 |
| X2 | `GET /exports/{id}` | requester, AD | — | State + presigned download when ready |
| **Admin** |||||
| M1 | `GET/POST/PATCH /admin/users`, `POST /admin/users/{id}/disable` | AD | `Idempotency-Key` | Wrap Keycloak Admin REST (invite, roles, disable). The local `app_user` row is created on first login and updated here |
| M2 | `GET/PUT /admin/retention` | AD (AU read) | `If-Match` | Per-org retention policy |
| M3 | `POST /admin/legal-holds`, `DELETE /admin/legal-holds/{id}` | AD | `Idempotency-Key` | Hold on a session, report, user or date range |
| M4 | `GET/PUT /admin/engines` | AD | `If-Match` | ASR / LLM / enhancer / embedder per org (07 §2). Hosted engines need a consent flag (SEC) |
| M5 | `GET/PUT /admin/report-types` | AD | `If-Match` | Enable packs and report types, SLA thresholds, notify routing |
| M6 | `GET/PUT /admin/service-area` | AD | `If-Match` | Polygon for the OSM extract |
| M7 | `POST /admin/asset-layers` (GeoPackage/Shapefile zip) / `GET` | AD | `Idempotency-Key` + sha | The org's own GIS → `asset_feature` |
| M8 | `GET/POST/DELETE /admin/webhooks` | AD | `Idempotency-Key` | Exporter sinks |
| M9 | `GET /admin/jobs?state=failed` , `POST /admin/jobs/{id}/retry` | AD | — | Pipeline failures |
| M10 | `GET /audit/events`, `GET /audit/verify?from_seq=` | AU, AD | — | Read the audit log and check the hash chain |
| **Ops** |||||
| O1 | `GET /healthz` (liveness), `GET /readyz` (DB + S3 + JWKS) | none (internal) | — | Probes. `/metrics` is on a separate internal port |

### 2.3 Key semantics

**Device enrolment (D1).** The user signs in on the phone (OIDC + PKCE, handled by SEC). The app sends `{install_id, platform, model, os_version, app_version, public_key_spki, attestation_chain?, fcm_token}`. The server stores the device and returns `device_id`. Later uploads must come from a token whose user owns the device. Whether each request is also signed with the device key (proof of possession), and how Play Integrity or key attestation is checked, are **SEC hooks** (§11 H3).

**Session create (S1).** The body is the manifest (07 §5.3): `schema_version, tool_id, pipeline_id, device_id, trigger, start_reason, mic_route, codec, sample_rate, tz, t0_utc, urgent_hint, engines{wake, draft_asr}`. The server checks that `device_id` belongs to the caller and `pipeline_id` is enabled for the org. Immutable fields: device, user, tool, t0. A repeat PUT that changes them returns 409 `session_conflict`. `urgent_hint=true` (hazard button or hazard phrase on the phone) puts the session on the fast path (§4.7).

**Chunk upload (S2).** This is the core of "the phone is the source of truth until the server acknowledges".

```
PUT /api/v1/sessions/01JEXAMPLE.../chunks/3
Content-Type: audio/flac
Content-Length: 812345            (max 8 MiB; 30 s FLAC 16 kHz mono ≈ 0.5–1 MB [measure])
Repr-Digest: sha-256=:q1w2...=:
X-Chunk-Offset-Ms: 60000          (session clock, from the phone's AudioTimestamp anchors)
X-Chunk-Duration-Ms: 30000
```

Server algorithm:

1. Authenticate. Check the session exists, belongs to the caller's device, and is in `receiving` or `queued`. A chunk may arrive after finalize when finalize was retried first.
2. If a row `(sid, seq)` already exists: the same sha256 returns **200** with `{"status":"duplicate"}`. A different sha256 returns **409** `chunk_digest_mismatch` (the phone must not reuse a seq for other content).
3. Stream the body to the object store at `org/{org}/s/{sid}/audio/{seq:05}.flac`, hashing as it goes (spool to memory ≤ 8 MiB, then one `PutObject`). Cap at `Content-Length` and 8 MiB, or return 413.
4. Compare the computed hash with `Repr-Digest`. On a mismatch, delete the object and return **422** `digest_mismatch`.
5. In one transaction, INSERT the `audio_chunk` row `ON CONFLICT DO NOTHING`. If the conflict path ran, re-read and apply rule 2. If the session is `queued` and this chunk completes the set, defer `assemble` here.
6. COMMIT, then return **201** `{"status":"stored","sha256":"…","received_at":…}`.

The phone deletes a local chunk only after it has seen 200 or 201 **and** the session result has arrived (07 §5.2).

**Finalize (S6).** Body: `{chunk_count, chunks:[{seq, sha256, offset_ms, dur_ms}], end_reason, t_end_mono_ns, events_parts}`. In one transaction: store the expected set. Compute the clock fit from `clock_anchor` events (least-squares mono → UTC, keeping the residual). If all chunks and event parts are present, set `state=queued` and **defer `assemble`**. Otherwise set `state=receiving` and return `202` with `missing:[seqs]`. With `urgent_hint`, also create the placeholder urgent report (§4.7). Calling it again returns the same answer.

**Result (S9).** The phone uses one GET after the FCM ping:

```json
{ "session": {"id":"01J…","state":"processed","stage":null,"outcome":"report"},
  "transcript": {"id":"…","kind":"final","engine":"faster-whisper/large-v3@1.2.1","segments":[…]},
  "reports": [{"id":"…","version":3,"etag":"\"3\"","type":"utility.hazard@1.0.0","severity":"high",
               "review_state":"pending_review","auto_accept_eligible":false,
               "spoken_summary":"Transformer down, about 8 km back on NH-48, high. Confirm?",
               "location":{"status":"cloud","point":{…},"radius95_m":640,"hpd95":{…}}, "fields":{…}}],
  "answer": null }
```

**Confirmation (R4).** `{action: confirm|cancel|location_ok|location_wrong, channel: voice|screen|auto, utterance_session_id?, note?}` with `If-Match: "<version>"`. `confirm` sets `review_state=confirmed`, and the report shows on the dashboard as **new** (or stops being *unconfirmed* if it was urgent). `cancel` sets `withdrawn`. An urgent report that the worker cancels stays visible to supervisors with a "worker withdrew" marker. The AI never lowers safety, so only a supervisor can close it. `location_wrong` sets `review_state=pending_review` with reason `location_disputed`. The phone then offers the pin editor (R5).

**Revision (R5).** `If-Match` is required. Body:

```json
{ "reason": "worker_edit",
  "ops": [
    {"op":"fix_words","transcript_id":"…","segment":3,"from_word":4,"to_word":6,"text":"5 miles"},
    {"op":"set_field","path":"/details/asset_id","value":"P-4471"},
    {"op":"move_pin","point":{"type":"Point","coordinates":[77.59,12.97]}},
    {"op":"change_type","report_type":"utility.vegetation_contact"},
    {"op":"set_severity","severity":"medium","justification":"…"} ] }
```

The response is `202` with the new `version` and a `rerun: "extract"|"validate"|null` field (§4.6). `set_severity` downwards needs SV. Raising is allowed for anyone.

**SSE (E1).** `GET /stream?topics=reports,sessions` returns `text/event-stream`. Each event is `{id: <outbox seq>, event: <topic>, data: {…ids and small fields only}}`. On reconnect the browser sends `Last-Event-ID`. The server replays from `outbox_event` rows with `seq > id` (visible through RLS, so only the caller's org), then follows live events via `LISTEN fv_outbox`. Field workers get only their own session and report events. If the gap is older than outbox retention (24 h), the server sends `event: reset` and the client refetches.

### 2.4 Dashboard filters (R1, R2, Q1)

`bbox=w,s,e,n` · `status=new,acknowledged,…` · `type=utility.hazard,…` · `severity_min=high` · `urgent=true` · `unconfirmed=true` · `crew=<id>` · `author=<id>` · `confidence_min=0.5` · `location_status=pin,cloud,multi,unresolved` · `from`/`to` (by `occurred_at`) · `q=` (full-text on summary and transcript) · `near=lon,lat,radius_m` · `sort=-occurred_at|-severity|sla_due_at`. Map queries use the 95 % region (or the point) **and** the MAP point: a report shows in the bbox if either intersects it.

### 2.5 Error codes

| HTTP | `code` | When |
|---|---|---|
| 400 | `invalid_request` | Schema validation (details list JSON pointers) |
| 401 | `unauthenticated` | Missing or invalid token |
| 403 | `forbidden` / `org_missing` / `device_not_owned` / `device_revoked` | Role, org claim, or device binding |
| 404 | `not_found` | Also returned for **another org's IDs**: never 403, so existence doesn't leak |
| 409 | `session_conflict`, `chunk_digest_mismatch`, `invalid_transition`, `already_merged` | State or immutability conflicts |
| 410 | `purged` | Audio removed by retention (metadata remains) |
| 412 | `version_conflict` | `If-Match` stale |
| 413 | `payload_too_large` | Chunk > 8 MiB, document > 50 MiB |
| 415 | `unsupported_media_type` | Codec or document type not allowed |
| 422 | `digest_mismatch`, `idempotency_key_reused`, `incomplete_session`, `schema_invalid_fields` | Semantics |
| 423 | `legal_hold` | Delete or retention change blocked |
| 428 | `precondition_required` | `If-Match` missing on a versioned resource |
| 429 | `rate_limited` | With `Retry-After` |
| 503 | `dependency_unavailable` | DB, S3 or JWKS down. The phone retries with backoff |

### 2.6 OpenAPI 3.1 sketch

The source file will be `schemas/openapi.yaml`. Shared models (`Manifest`, `FieldReport`, `Event`) are `$ref`s to the JSON Schema 2020-12 files in `/schemas`. OpenAPI 3.1 uses JSON Schema 2020-12 directly, so the same files serve pydantic, Kotlin and OpenAPI. Key paths are written out in full. The rest follow the same patterns and are summarised in §2.2.

```yaml
openapi: 3.1.0
info: { title: FieldVoice API, version: 1.0.0 }
servers: [ { url: https://{host}/api/v1, variables: { host: { default: pilot.example.invalid } } } ]
security: [ { oidc: [] } ]
components:
  securitySchemes:
    oidc:
      type: openIdConnect
      openIdConnectUrl: https://{host}/auth/realms/fieldvoice/.well-known/openid-configuration
  parameters:
    Sid:   { name: sid, in: path, required: true, schema: { type: string, pattern: '^[0-9A-HJKMNP-TV-Z]{26}$' } }
    Seq:   { name: seq, in: path, required: true, schema: { type: integer, minimum: 1, maximum: 9999 } }
    Rid:   { name: rid, in: path, required: true, schema: { type: string, format: uuid } }
    IfMatch: { name: If-Match, in: header, required: true, schema: { type: string } }
    IdemKey: { name: Idempotency-Key, in: header, required: false, schema: { type: string, maxLength: 64 } }
    Cursor: { name: cursor, in: query, schema: { type: string } }
    Limit:  { name: limit, in: query, schema: { type: integer, minimum: 1, maximum: 500, default: 100 } }
  headers:
    ETag: { schema: { type: string } }
    ReprDigest: { schema: { type: string, description: 'RFC 9530, e.g. sha-256=:base64:' } }
  responses:
    Problem:
      description: RFC 9457 problem
      content: { application/problem+json: { schema: { $ref: '#/components/schemas/Problem' } } }
  schemas:
    Problem:
      type: object
      required: [type, title, status, code]
      properties:
        type: { type: string, format: uri }
        title: { type: string }
        status: { type: integer }
        detail: { type: string }
        instance: { type: string }
        code: { type: string }
        request_id: { type: string }
        errors: { type: array, items: { type: object, properties: { pointer: { type: string }, message: { type: string } } } }
    Manifest:      { $ref: 'https://schemas.fieldvoice.invalid/session/manifest/1.0.0.json' }
    FieldReport:   { $ref: 'https://schemas.fieldvoice.invalid/field-report/1.0.0.json' }
    SessionState:
      type: string
      enum: [receiving, queued, processing, processed, failed, abandoned, purged]
    Stage:
      type: [string, 'null']
      enum: [assemble, asr, align, triage, extract, validate, geo, report, answer, notify, null]
    Session:
      type: object
      required: [id, state, device_id, user_id, t0_utc]
      properties:
        id: { type: string }
        state: { $ref: '#/components/schemas/SessionState' }
        stage: { $ref: '#/components/schemas/Stage' }
        failed_stage: { $ref: '#/components/schemas/Stage' }
        outcome: { type: [string, 'null'], enum: [report, question, command, empty, null] }
        urgent: { type: boolean }
        device_id: { type: string, format: uuid }
        user_id: { type: string, format: uuid }
        t0_utc: { type: string, format: date-time }
        t_end_utc: { type: [string, 'null'], format: date-time }
        chunks_received: { type: integer }
        chunks_expected: { type: [integer, 'null'] }
        missing: { type: array, items: { type: integer } }
        links: { type: object, additionalProperties: { type: string } }
    ChunkReceipt:
      type: object
      required: [status, sha256, seq]
      properties:
        status: { enum: [stored, duplicate] }
        seq: { type: integer }
        sha256: { type: string, pattern: '^[0-9a-f]{64}$' }
        received_at: { type: string, format: date-time }
    FinalizeRequest:
      type: object
      required: [chunk_count, chunks, end_reason, t_end_mono_ns]
      properties:
        chunk_count: { type: integer, minimum: 1 }
        chunks:
          type: array
          items:
            type: object
            required: [seq, sha256, offset_ms, dur_ms]
            properties:
              seq: { type: integer }
              sha256: { type: string, pattern: '^[0-9a-f]{64}$' }
              offset_ms: { type: integer, minimum: 0 }
              dur_ms: { type: integer, minimum: 1 }
        events_parts: { type: integer, minimum: 0 }
        end_reason: { enum: [end_phrase, silence_timeout, max_length, button, cancelled] }
        t_end_mono_ns: { type: integer }
    ReviewBundle:
      type: object
      required: [session]
      properties:
        session: { $ref: '#/components/schemas/Session' }
        transcript: { $ref: '#/components/schemas/Transcript' }
        reports: { type: array, items: { $ref: '#/components/schemas/ReportView' } }
        answer: { oneOf: [ { $ref: '#/components/schemas/Answer' }, { type: 'null' } ] }
    Transcript:
      type: object
      required: [id, kind, engine, segments]
      properties:
        id: { type: string, format: uuid }
        kind: { enum: [draft, final, human] }
        engine: { type: string }
        parent_id: { type: [string, 'null'], format: uuid }
        segments:
          type: array
          items:
            type: object
            required: [idx, start_ms, end_ms, text]
            properties:
              idx: { type: integer }
              start_ms: { type: integer }
              end_ms: { type: integer }
              lang: { type: string }
              text: { type: string }
              text_en: { type: string }
              words:
                type: array
                items: { type: object, required: [w, t_ms], properties: { w: { type: string }, t_ms: { type: integer }, end_ms: { type: integer }, conf: { type: number } } }
    ReportView:
      allOf:
        - { $ref: '#/components/schemas/FieldReport' }
        - type: object
          properties:
            version: { type: integer }
            review_state: { enum: [machine_draft, pending_review, confirmed, auto_accepted, withdrawn] }
            auto_accept_eligible: { type: boolean }
            spoken_summary: { type: string }
            urgent: { type: boolean }
    ConfirmationRequest:
      type: object
      required: [action, channel]
      properties:
        action: { enum: [confirm, cancel, location_ok, location_wrong] }
        channel: { enum: [voice, screen, auto] }
        utterance_session_id: { type: string, description: 'ULID of the voice reply session, if any' }
        note: { type: string, maxLength: 2000 }
    RevisionOp:
      oneOf:
        - { type: object, required: [op, transcript_id, segment, from_word, to_word, text], properties: { op: { const: fix_words }, transcript_id: { type: string }, segment: { type: integer }, from_word: { type: integer }, to_word: { type: integer }, text: { type: string } } }
        - { type: object, required: [op, path, value], properties: { op: { const: set_field }, path: { type: string, description: 'JSON pointer under /details or /title' }, value: {} } }
        - { type: object, required: [op, point], properties: { op: { const: move_pin }, point: { $ref: 'https://schemas.fieldvoice.invalid/geojson/point.json' } } }
        - { type: object, required: [op, report_type], properties: { op: { const: change_type }, report_type: { type: string } } }
        - { type: object, required: [op, severity], properties: { op: { const: set_severity }, severity: { enum: [info, low, medium, high, critical] }, justification: { type: string } } }
      discriminator: { propertyName: op }
    RevisionRequest:
      type: object
      required: [ops]
      properties:
        reason: { type: string }
        ops: { type: array, minItems: 1, maxItems: 50, items: { $ref: '#/components/schemas/RevisionOp' } }
    RevisionAccepted:
      type: object
      required: [revision_id, version, rerun]
      properties:
        revision_id: { type: string, format: uuid }
        version: { type: integer }
        rerun: { enum: [extract, validate, null] }
    TransitionRequest:
      type: object
      required: [to]
      properties:
        to: { enum: [acknowledged, dispatched, resolved, needs_info, reopened] }
        assignee_id: { type: string, format: uuid }
        note: { type: string }
    ReportPage:
      type: object
      required: [items]
      properties:
        items: { type: array, items: { $ref: '#/components/schemas/ReportView' } }
        next_cursor: { type: [string, 'null'] }
    Answer:
      type: object
      required: [id, covered, refused]
      properties:
        id: { type: string, format: uuid }
        question: { type: string }
        answer: { type: [string, 'null'] }
        covered: { type: boolean }
        refused: { type: boolean }
        citations:
          type: array
          items: { type: object, required: [doc_id, version, section_path, quote], properties: { doc_id: { type: string }, version: { type: string }, section_path: { type: string }, quote: { type: string } } }

paths:
  /sessions/{sid}:
    parameters: [ { $ref: '#/components/parameters/Sid' } ]
    put:
      operationId: putSession
      summary: Create the session from its manifest (idempotent)
      requestBody: { required: true, content: { application/json: { schema: { $ref: '#/components/schemas/Manifest' } } } }
      responses:
        '201': { description: created, content: { application/json: { schema: { $ref: '#/components/schemas/Session' } } } }
        '200': { description: already exists, same immutable fields, content: { application/json: { schema: { $ref: '#/components/schemas/Session' } } } }
        '403': { $ref: '#/components/responses/Problem' }
        '409': { $ref: '#/components/responses/Problem' }
    get:
      operationId: getSession
      responses:
        '200': { description: ok, content: { application/json: { schema: { $ref: '#/components/schemas/Session' } } } }
        '404': { $ref: '#/components/responses/Problem' }

  /sessions/{sid}/chunks/{seq}:
    parameters: [ { $ref: '#/components/parameters/Sid' }, { $ref: '#/components/parameters/Seq' } ]
    put:
      operationId: putChunk
      summary: Upload one audio chunk. 2xx only after the object and the DB row are durable.
      parameters:
        - { name: Repr-Digest, in: header, required: true, schema: { type: string } }
        - { name: X-Chunk-Offset-Ms, in: header, required: true, schema: { type: integer, minimum: 0 } }
        - { name: X-Chunk-Duration-Ms, in: header, required: true, schema: { type: integer, minimum: 1 } }
      requestBody:
        required: true
        content:
          audio/flac: { schema: { type: string, contentMediaType: audio/flac } }
          audio/ogg:  { schema: { type: string, contentMediaType: audio/ogg } }
      responses:
        '201': { description: stored, content: { application/json: { schema: { $ref: '#/components/schemas/ChunkReceipt' } } } }
        '200': { description: duplicate (same sha256), content: { application/json: { schema: { $ref: '#/components/schemas/ChunkReceipt' } } } }
        '404': { $ref: '#/components/responses/Problem' }
        '409': { $ref: '#/components/responses/Problem' }   # chunk_digest_mismatch / session_conflict
        '413': { $ref: '#/components/responses/Problem' }
        '415': { $ref: '#/components/responses/Problem' }
        '422': { $ref: '#/components/responses/Problem' }   # digest_mismatch
        '503': { $ref: '#/components/responses/Problem' }
    head:
      operationId: headChunk
      responses:
        '200': { description: present, headers: { Repr-Digest: { $ref: '#/components/headers/ReprDigest' } } }
        '404': { description: absent }

  /sessions/{sid}/events/{part}:
    parameters: [ { $ref: '#/components/parameters/Sid' }, { name: part, in: path, required: true, schema: { type: integer, minimum: 1 } } ]
    put:
      operationId: putEvents
      parameters: [ { name: Repr-Digest, in: header, required: true, schema: { type: string } } ]
      requestBody: { required: true, content: { application/x-ndjson: { schema: { type: string } } } }
      responses:
        '201': { description: stored }
        '200': { description: duplicate }
        '409': { $ref: '#/components/responses/Problem' }
        '422': { $ref: '#/components/responses/Problem' }

  /sessions/{sid}/finalize:
    parameters: [ { $ref: '#/components/parameters/Sid' } ]
    post:
      operationId: finalizeSession
      requestBody: { required: true, content: { application/json: { schema: { $ref: '#/components/schemas/FinalizeRequest' } } } }
      responses:
        '200': { description: complete; pipeline queued, content: { application/json: { schema: { $ref: '#/components/schemas/Session' } } } }
        '202': { description: accepted but chunks missing (see missing[]), content: { application/json: { schema: { $ref: '#/components/schemas/Session' } } } }
        '409': { $ref: '#/components/responses/Problem' }
        '422': { $ref: '#/components/responses/Problem' }   # manifest digests disagree with stored chunks

  /sessions/{sid}/result:
    parameters: [ { $ref: '#/components/parameters/Sid' } ]
    get:
      operationId: getSessionResult
      responses:
        '200': { description: review bundle, content: { application/json: { schema: { $ref: '#/components/schemas/ReviewBundle' } } } }
        '404': { $ref: '#/components/responses/Problem' }

  /reports:
    get:
      operationId: listReports
      parameters:
        - { name: bbox, in: query, schema: { type: string, pattern: '^-?\d+(\.\d+)?(,-?\d+(\.\d+)?){3}$' } }
        - { name: near, in: query, schema: { type: string, description: 'lon,lat,radius_m' } }
        - { name: status, in: query, style: form, explode: false, schema: { type: array, items: { type: string } } }
        - { name: type, in: query, style: form, explode: false, schema: { type: array, items: { type: string } } }
        - { name: severity_min, in: query, schema: { enum: [info, low, medium, high, critical] } }
        - { name: urgent, in: query, schema: { type: boolean } }
        - { name: unconfirmed, in: query, schema: { type: boolean } }
        - { name: crew, in: query, schema: { type: string, format: uuid } }
        - { name: author, in: query, schema: { type: string, format: uuid } }
        - { name: confidence_min, in: query, schema: { type: number, minimum: 0, maximum: 1 } }
        - { name: location_status, in: query, style: form, explode: false, schema: { type: array, items: { enum: [pin, cloud, multi, unresolved] } } }
        - { name: from, in: query, schema: { type: string, format: date-time } }
        - { name: to, in: query, schema: { type: string, format: date-time } }
        - { name: q, in: query, schema: { type: string, maxLength: 200 } }
        - { name: sort, in: query, schema: { enum: [-occurred_at, -severity, sla_due_at], default: -occurred_at } }
        - { $ref: '#/components/parameters/Limit' }
        - { $ref: '#/components/parameters/Cursor' }
      responses:
        '200': { description: ok, content: { application/json: { schema: { $ref: '#/components/schemas/ReportPage' } } } }

  /reports/{rid}:
    parameters: [ { $ref: '#/components/parameters/Rid' } ]
    get:
      operationId: getReport
      responses:
        '200': { description: ok, headers: { ETag: { $ref: '#/components/headers/ETag' } }, content: { application/json: { schema: { $ref: '#/components/schemas/ReportView' } } } }
        '404': { $ref: '#/components/responses/Problem' }

  /reports/{rid}/confirmations:
    parameters: [ { $ref: '#/components/parameters/Rid' } ]
    post:
      operationId: confirmReport
      parameters: [ { $ref: '#/components/parameters/IfMatch' }, { $ref: '#/components/parameters/IdemKey' } ]
      requestBody: { required: true, content: { application/json: { schema: { $ref: '#/components/schemas/ConfirmationRequest' } } } }
      responses:
        '200': { description: applied, headers: { ETag: { $ref: '#/components/headers/ETag' } }, content: { application/json: { schema: { $ref: '#/components/schemas/ReportView' } } } }
        '409': { $ref: '#/components/responses/Problem' }   # invalid_transition
        '412': { $ref: '#/components/responses/Problem' }
        '428': { $ref: '#/components/responses/Problem' }

  /reports/{rid}/revisions:
    parameters: [ { $ref: '#/components/parameters/Rid' } ]
    post:
      operationId: reviseReport
      parameters: [ { $ref: '#/components/parameters/IfMatch' }, { $ref: '#/components/parameters/IdemKey' } ]
      requestBody: { required: true, content: { application/json: { schema: { $ref: '#/components/schemas/RevisionRequest' } } } }
      responses:
        '202': { description: revision stored; rerun scheduled if any, headers: { ETag: { $ref: '#/components/headers/ETag' } }, content: { application/json: { schema: { $ref: '#/components/schemas/RevisionAccepted' } } } }
        '403': { $ref: '#/components/responses/Problem' }   # e.g. FW lowering severity
        '412': { $ref: '#/components/responses/Problem' }
        '422': { $ref: '#/components/responses/Problem' }   # schema_invalid_fields
    get:
      operationId: listRevisions
      responses: { '200': { description: ok } }

  /reports/{rid}/transitions:
    parameters: [ { $ref: '#/components/parameters/Rid' } ]
    post:
      operationId: transitionReport
      parameters: [ { $ref: '#/components/parameters/IfMatch' }, { $ref: '#/components/parameters/IdemKey' } ]
      requestBody: { required: true, content: { application/json: { schema: { $ref: '#/components/schemas/TransitionRequest' } } } }
      responses:
        '200': { description: ok, headers: { ETag: { $ref: '#/components/headers/ETag' } } }
        '409': { $ref: '#/components/responses/Problem' }
        '412': { $ref: '#/components/responses/Problem' }

  /stream:
    get:
      operationId: stream
      parameters:
        - { name: topics, in: query, style: form, explode: false, schema: { type: array, items: { enum: [sessions, reports, qa, exports] } } }
        - { name: Last-Event-ID, in: header, schema: { type: string } }
      responses:
        '200': { description: SSE stream, content: { text/event-stream: { schema: { type: string } } } }

  # ---- Summarised (same patterns; schemas live in /schemas) ----
  /devices:                         { post: { operationId: enrolDevice },  get: { operationId: listDevices } }
  /devices/{id}:                    { get: { operationId: getDevice }, delete: { operationId: revokeDevice } }
  /devices/{id}/push-token:         { put: { operationId: putPushToken } }
  /devices/{id}/trail/{batch_id}:   { put: { operationId: putTrailBatch } }       # application/x-ndjson, Repr-Digest
  /devices/{id}/heartbeat:          { post: { operationId: heartbeat } }
  /sessions:                        { get: { operationId: listSessions } }
  /sessions/{sid}/draft:            { put: { operationId: putDraft } }
  /sessions/{sid}/transcripts:      { get: { operationId: listTranscripts } }
  /sessions/{sid}/audio:            { get: { operationId: getAudio } }             # 302 presigned
  /sessions/{sid}/trail:            { get: { operationId: getSessionTrail } }
  /sessions/{sid}/reprocess:        { post: { operationId: reprocessSession } }
  /reports.geojson:                 { get: { operationId: listReportsGeojson } }
  /reports/{rid}/merge:             { post: { operationId: mergeReport } }
  /reports/{rid}/questions:         { post: { operationId: askWorker } }
  /reports/{rid}/duplicates:        { get: { operationId: suggestDuplicates } }
  /dashboard/timeline:              { get: { operationId: timeline } }
  /dashboard/kpi:                   { get: { operationId: kpi } }
  /dashboard/crews:                 { get: { operationId: crews } }
  /tiles/reports/{z}/{x}/{y}.mvt:   { get: { operationId: reportTiles } }
  /protocols:                       { post: { operationId: uploadProtocol }, get: { operationId: listProtocols } }
  /protocols/{doc}:                 { get: { operationId: getProtocol }, patch: { operationId: patchProtocol }, delete: { operationId: archiveProtocol } }
  /protocols/{doc}/versions:        { get: { operationId: listProtocolVersions } }
  /protocols/{doc}/versions/{v}/chunks: { get: { operationId: listProtocolChunks } }
  /qa:                              { post: { operationId: askQuestion } }
  /qa/{qa_id}:                      { get: { operationId: getAnswer } }
  /exports:                         { post: { operationId: createExport } }
  /exports/{id}:                    { get: { operationId: getExport } }
  /admin/users:                     { get: {}, post: {} }
  /admin/users/{id}:                { patch: {} }
  /admin/users/{id}/disable:        { post: {} }
  /admin/retention:                 { get: {}, put: {} }
  /admin/legal-holds:               { post: {} }
  /admin/legal-holds/{id}:          { delete: {} }
  /admin/engines:                   { get: {}, put: {} }
  /admin/report-types:              { get: {}, put: {} }
  /admin/service-area:              { get: {}, put: {} }
  /admin/asset-layers:              { get: {}, post: {} }
  /admin/webhooks:                  { get: {}, post: {} }
  /admin/webhooks/{id}:             { delete: {} }
  /admin/jobs:                      { get: {} }
  /admin/jobs/{id}/retry:           { post: {} }
  /audit/events:                    { get: {} }
  /audit/verify:                    { get: {} }
  /healthz:                         { get: { security: [] } }
  /readyz:                          { get: { security: [] } }
```

---

## 3. Postgres schema

### 3.1 Roles and schemas

```sql
-- run once by the platform superuser (bootstrap script, not Alembic)
CREATE ROLE fv_owner   NOLOGIN;                                    -- owns schemas, tables, functions
CREATE ROLE fv_migrate LOGIN IN ROLE fv_owner PASSWORD :'pw_mig';   -- Alembic + procrastinate schema
CREATE ROLE fv_app     LOGIN NOSUPERUSER NOBYPASSRLS NOCREATEDB NOCREATEROLE NOINHERIT
                       PASSWORD :'pw_app';                         -- api + workers
CREATE ROLE fv_backup  LOGIN BYPASSRLS PASSWORD :'pw_backup';      -- pg_dump only; SEC owns its creds
CREATE DATABASE fieldvoice OWNER fv_owner;
CREATE DATABASE keycloak;                                          -- Keycloak's own DB and role, no app RLS
\c fieldvoice
CREATE EXTENSION IF NOT EXISTS postgis;        -- 3.7
CREATE EXTENSION IF NOT EXISTS vector;         -- pgvector 0.8.7
CREATE EXTENSION IF NOT EXISTS pg_trgm;
CREATE EXTENSION IF NOT EXISTS pg_stat_statements;
CREATE SCHEMA app        AUTHORIZATION fv_owner;
CREATE SCHEMA geo        AUTHORIZATION fv_owner;   -- shared public map data (OSM), no tenant data
CREATE SCHEMA procrastinate AUTHORIZATION fv_owner;
GRANT USAGE ON SCHEMA app, geo, procrastinate TO fv_app;
ALTER ROLE fv_app SET search_path = app, public;
ALTER ROLE fv_app SET statement_timeout = '30s';                 -- workers override per task
ALTER ROLE fv_app SET idle_in_transaction_session_timeout = '60s';
```

Why it is built this way. Superusers and `BYPASSRLS` roles always bypass RLS. Table owners bypass it too, unless the table has `FORCE ROW LEVEL SECURITY` [V]. So the runtime role `fv_app` is **not** the owner and has `NOBYPASSRLS`. We also `FORCE` RLS so that migrations or maintenance run as the owner can't read across tenants by accident. With RLS on and no matching policy, the default is to deny everything [V]. An unset `app.org_id` therefore returns zero rows.

### 3.2 Tenant helpers

```sql
CREATE FUNCTION app.current_org() RETURNS uuid
  LANGUAGE sql STABLE PARALLEL SAFE AS
$$ SELECT nullif(current_setting('app.org_id', true), '')::uuid $$;

CREATE FUNCTION app.current_user_id() RETURNS uuid
  LANGUAGE sql STABLE PARALLEL SAFE AS
$$ SELECT nullif(current_setting('app.user_id', true), '')::uuid $$;

CREATE FUNCTION app.has_role(r text) RETURNS boolean
  LANGUAGE sql STABLE PARALLEL SAFE AS
$$ SELECT r = ANY (string_to_array(coalesce(current_setting('app.roles', true), ''), ',')) $$;

-- Only security-definer escape hatch: lets the scheduler enumerate orgs to fan out per-org jobs.
CREATE FUNCTION app.list_org_ids() RETURNS SETOF uuid
  LANGUAGE sql STABLE SECURITY DEFINER SET search_path = app, pg_temp AS
$$ SELECT id FROM app.org WHERE disabled_at IS NULL $$;
REVOKE ALL ON FUNCTION app.list_org_ids() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION app.list_org_ids() TO fv_app;
```

`current_setting(name, true)` returns NULL instead of raising when the setting is absent. `nullif(..., '')` covers the case where it was set to an empty string earlier in the session. Write policies as `org_id = (SELECT app.current_org())`. The sub-select lets the planner evaluate it once per statement as an InitPlan instead of once per row.

### 3.3 Tables

```sql
-- ---------- tenancy & identity ----------
CREATE TABLE app.org (
  id            uuid PRIMARY KEY DEFAULT uuidv7(),
  slug          text NOT NULL UNIQUE CHECK (slug ~ '^[a-z0-9-]{2,40}$'),
  name          text NOT NULL,
  kc_org_id     text NOT NULL UNIQUE,          -- Keycloak organization id (token claim)
  locale        text NOT NULL DEFAULT 'en-IN',
  units         text NOT NULL DEFAULT 'metric' CHECK (units IN ('metric','imperial')),
  settings      jsonb NOT NULL DEFAULT '{}',
  created_at    timestamptz NOT NULL DEFAULT now(),
  disabled_at   timestamptz
);
-- org has no org_id column; its policy is id = current_org()

CREATE TABLE app.crew (
  org_id uuid NOT NULL REFERENCES app.org, id uuid NOT NULL DEFAULT uuidv7(),
  name text NOT NULL, PRIMARY KEY (org_id, id)
);

CREATE TABLE app.app_user (
  org_id       uuid NOT NULL REFERENCES app.org,
  id           uuid NOT NULL DEFAULT uuidv7(),
  kc_sub       text NOT NULL,                  -- OIDC subject
  display_name text NOT NULL,
  roles        text[] NOT NULL DEFAULT '{field_worker}',
  crew_id      uuid,
  locale       text, units text,
  status       text NOT NULL DEFAULT 'active' CHECK (status IN ('active','disabled')),
  created_at   timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, id),
  UNIQUE (org_id, kc_sub),
  FOREIGN KEY (org_id, crew_id) REFERENCES app.crew (org_id, id)
);

CREATE TABLE app.device (
  org_id        uuid NOT NULL REFERENCES app.org,
  id            uuid NOT NULL DEFAULT uuidv7(),
  user_id       uuid NOT NULL,
  install_id    text NOT NULL,
  platform      text NOT NULL DEFAULT 'android',
  model         text, os_version text, app_version text,
  public_key    bytea,                         -- SPKI; SEC decides use (PoP / signing)
  attestation   jsonb,                         -- SEC
  push_token    text,
  enrolled_at   timestamptz NOT NULL DEFAULT now(),
  last_seen_at  timestamptz,
  last_state    jsonb,                         -- heartbeat: listening, battery, route
  revoked_at    timestamptz,
  PRIMARY KEY (org_id, id),
  UNIQUE (org_id, install_id),
  FOREIGN KEY (org_id, user_id) REFERENCES app.app_user (org_id, id)
);

CREATE TABLE app.consent_record (
  org_id uuid NOT NULL, id uuid NOT NULL DEFAULT uuidv7(), user_id uuid NOT NULL,
  kind text NOT NULL,                 -- recording_notice | wearer_voiceprint | eval_use | hosted_processing
  version text NOT NULL, granted_at timestamptz NOT NULL, revoked_at timestamptz,
  PRIMARY KEY (org_id, id), FOREIGN KEY (org_id, user_id) REFERENCES app.app_user (org_id, id)
);

-- ---------- sessions & raw inputs ----------
CREATE TYPE app.session_state AS ENUM
  ('receiving','queued','processing','processed','failed','abandoned','purged');
CREATE TYPE app.stage AS ENUM
  ('assemble','asr','align','triage','extract','validate','geo','report','answer','notify');

CREATE TABLE app.session (
  org_id          uuid NOT NULL REFERENCES app.org,
  id              text NOT NULL CHECK (id ~ '^[0-9A-HJKMNP-TV-Z]{26}$'),   -- phone ULID
  user_id         uuid NOT NULL,
  device_id       uuid NOT NULL,
  tool_id         text NOT NULL,
  pipeline_id     text NOT NULL,
  schema_version  text NOT NULL,
  trigger         text NOT NULL CHECK (trigger IN ('wake_word','button','notification','tile','media_button','widget')),
  start_reason    text, end_reason text,
  tz              text NOT NULL,                                -- IANA
  t0_utc          timestamptz NOT NULL,
  clock_fit       jsonb,                                        -- {slope, offset_ns, resid_ms, n_anchors}
  during          tstzrange,
  mic_route       text, codec text NOT NULL, sample_rate int NOT NULL,
  manifest        jsonb NOT NULL,
  expected_chunks int,
  expected_digests jsonb,                                       -- [{seq, sha256, offset_ms, dur_ms}]
  events_parts    int,
  state           app.session_state NOT NULL DEFAULT 'receiving',
  stage           app.stage,
  failed_stage    app.stage,
  outcome         text CHECK (outcome IN ('report','question','command','empty')),
  urgent_hint     boolean NOT NULL DEFAULT false,
  urgent          boolean NOT NULL DEFAULT false,
  legal_hold      boolean NOT NULL DEFAULT false,
  version         int NOT NULL DEFAULT 1,
  created_at      timestamptz NOT NULL DEFAULT now(),
  finalized_at    timestamptz, processed_at timestamptz, purged_at timestamptz,
  PRIMARY KEY (org_id, id),
  FOREIGN KEY (org_id, user_id)   REFERENCES app.app_user (org_id, id),
  FOREIGN KEY (org_id, device_id) REFERENCES app.device (org_id, id)
);
CREATE INDEX session_user_time ON app.session (org_id, user_id, t0_utc DESC);
CREATE INDEX session_state     ON app.session (org_id, state) WHERE state NOT IN ('processed','purged');
CREATE INDEX session_during    ON app.session USING gist (during);

CREATE TABLE app.audio_chunk (
  org_id      uuid NOT NULL, session_id text NOT NULL, seq int NOT NULL CHECK (seq BETWEEN 1 AND 9999),
  object_key  text NOT NULL,
  sha256      bytea NOT NULL CHECK (length(sha256) = 32),
  bytes       int NOT NULL,
  codec       text NOT NULL, sample_rate int NOT NULL, route text,
  offset_ms   int NOT NULL, dur_ms int NOT NULL,
  received_at timestamptz NOT NULL DEFAULT now(),
  purged_at   timestamptz,
  PRIMARY KEY (org_id, session_id, seq),
  FOREIGN KEY (org_id, session_id) REFERENCES app.session (org_id, id) ON DELETE CASCADE
);

CREATE TABLE app.session_events_part (       -- idempotency ledger for S4
  org_id uuid NOT NULL, session_id text NOT NULL, part int NOT NULL,
  sha256 bytea NOT NULL, n_events int NOT NULL, received_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, session_id, part),
  FOREIGN KEY (org_id, session_id) REFERENCES app.session (org_id, id) ON DELETE CASCADE
);

CREATE TABLE app.context_event (
  org_id     uuid NOT NULL, session_id text NOT NULL,
  t_mono_ns  bigint NOT NULL,
  t_ms       int NOT NULL,                  -- on the session clock (0 = first audio sample)
  utc        timestamptz NOT NULL,          -- via session.clock_fit
  kind       text NOT NULL,                 -- clock_anchor|audio_anchor|wake|end|location|heading|activity|route_change|vad|button|command|...
  payload    jsonb NOT NULL,
  accuracy_m real,
  geom       geography(Point, 4326),        -- filled for kind='location'
  PRIMARY KEY (org_id, session_id, kind, t_mono_ns),     -- re-upload is a no-op (ON CONFLICT DO NOTHING)
  FOREIGN KEY (org_id, session_id) REFERENCES app.session (org_id, id) ON DELETE CASCADE
);
CREATE INDEX context_event_time ON app.context_event (org_id, session_id, t_ms);

-- Rolling trail per device, independent of sessions; partitioned for cheap retention.
CREATE TABLE app.device_trail (
  org_id     uuid NOT NULL, device_id uuid NOT NULL,
  t_utc      timestamptz NOT NULL,
  geom       geography(Point, 4326) NOT NULL,
  accuracy_m real, speed_mps real, bearing_deg real, alt_m real,
  provider   text, activity text, on_shift boolean NOT NULL DEFAULT true,
  PRIMARY KEY (org_id, device_id, t_utc)
) PARTITION BY RANGE (t_utc);
-- monthly partitions created by the `maint.partitions` periodic task, 3 months ahead:
-- CREATE TABLE app.device_trail_2026_12 PARTITION OF app.device_trail
--   FOR VALUES FROM ('2026-12-01') TO ('2027-01-01');
CREATE INDEX device_trail_geom ON app.device_trail USING gist (geom);   -- propagates to partitions

CREATE TABLE app.trail_batch (               -- idempotency ledger for D4
  org_id uuid NOT NULL, device_id uuid NOT NULL, batch_id text NOT NULL,
  sha256 bytea NOT NULL, n_points int NOT NULL, received_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, device_id, batch_id)
);

-- ---------- pipeline outputs ----------
CREATE TABLE app.transcript (
  org_id       uuid NOT NULL, id uuid NOT NULL DEFAULT uuidv7(), session_id text NOT NULL,
  kind         text NOT NULL CHECK (kind IN ('draft','final','human')),
  engine       text NOT NULL, engine_version text NOT NULL,
  params       jsonb NOT NULL DEFAULT '{}', params_hash bytea NOT NULL,
  input_hash   bytea NOT NULL,                       -- sha256 over chunk digests + params
  parent_id    uuid,                                 -- human edit of which transcript
  revision_id  uuid,
  languages    text[] NOT NULL DEFAULT '{}',
  segments     jsonb NOT NULL,                       -- [{idx,start_ms,end_ms,lang,text,text_en,words:[{w,t_ms,end_ms,conf}]}]
  alignment    jsonb,                                -- per segment: utc, fix (lat,lon,acc), speed, course
  full_text    text NOT NULL,
  tsv          tsvector GENERATED ALWAYS AS (to_tsvector('simple', full_text)) STORED,
  metrics      jsonb,                                -- rtf, loops_retried, empty_segments
  created_at   timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, id),
  FOREIGN KEY (org_id, session_id) REFERENCES app.session (org_id, id) ON DELETE CASCADE,
  FOREIGN KEY (org_id, parent_id)  REFERENCES app.transcript (org_id, id)
);
CREATE UNIQUE INDEX transcript_machine_once ON app.transcript (org_id, session_id, kind, input_hash)
  WHERE kind <> 'human';
CREATE INDEX transcript_tsv ON app.transcript USING gin (tsv);

CREATE TABLE app.triage_result (
  org_id uuid NOT NULL, id uuid NOT NULL DEFAULT uuidv7(), session_id text NOT NULL,
  transcript_id uuid NOT NULL, input_hash bytea NOT NULL,
  intent text NOT NULL CHECK (intent IN ('report','question','both','command','none')),
  report_types text[] NOT NULL DEFAULT '{}', candidate_kinds text[] NOT NULL DEFAULT '{}',
  urgent boolean NOT NULL, severity_hint text,
  model text NOT NULL, prompt_hash bytea NOT NULL, raw jsonb NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, id), UNIQUE (org_id, input_hash)
);

CREATE TABLE app.extraction (
  org_id uuid NOT NULL, id uuid NOT NULL DEFAULT uuidv7(), session_id text NOT NULL,
  transcript_id uuid NOT NULL, revision_id uuid, input_hash bytea NOT NULL,
  report_type text NOT NULL, type_version text NOT NULL,
  fields jsonb NOT NULL, constraints jsonb NOT NULL,     -- each with evidence {segment,text}
  validation jsonb,                                     -- {ok, dropped:[{path,reason}], checks:[…], reask: bool}
  extraction_conf real,
  model text NOT NULL, prompt_hash bytea NOT NULL, samples int NOT NULL DEFAULT 2,
  created_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, id), UNIQUE (org_id, input_hash, report_type)
);

-- ---------- reports ----------
CREATE TYPE app.severity      AS ENUM ('info','low','medium','high','critical');
CREATE TYPE app.review_state  AS ENUM ('machine_draft','pending_review','confirmed','auto_accepted','withdrawn');
CREATE TYPE app.report_status AS ENUM ('new','acknowledged','dispatched','resolved','needs_info','duplicate');
CREATE TYPE app.loc_status    AS ENUM ('pin','cloud','multi','unresolved','pending');

CREATE TABLE app.report (
  org_id         uuid NOT NULL, id uuid NOT NULL DEFAULT uuidv7(),
  session_id     text NOT NULL,
  report_type    text NOT NULL, type_version text NOT NULL,
  version        int NOT NULL DEFAULT 1,
  review_state   app.review_state NOT NULL DEFAULT 'machine_draft',
  status         app.report_status NOT NULL DEFAULT 'new',
  urgent         boolean NOT NULL DEFAULT false,
  severity       app.severity NOT NULL DEFAULT 'info',
  severity_ai_floor app.severity NOT NULL DEFAULT 'info',    -- AI can only raise this
  title          text, summary text, spoken_summary text,
  fields         jsonb NOT NULL DEFAULT '{}',
  location_status app.loc_status NOT NULL DEFAULT 'pending',
  confidence     real,
  point          geography(Point, 4326),                     -- current MAP or user override
  region95       geography(MultiPolygon, 4326),
  h3_cells       text[] NOT NULL DEFAULT '{}',               -- res 9 cells over region95 (duplicate search)
  current_extraction_id uuid, current_transcript_id uuid,
  author_id      uuid NOT NULL, crew_id uuid, assignee_id uuid,
  confirmed_by   uuid, confirmed_at timestamptz,
  duplicate_of   uuid,
  occurred_at    timestamptz NOT NULL,                       -- utterance time
  sla_due_at     timestamptz,
  legal_hold     boolean NOT NULL DEFAULT false,
  search_tsv     tsvector GENERATED ALWAYS AS
                   (to_tsvector('simple', coalesce(title,'') || ' ' || coalesce(summary,''))) STORED,
  created_at     timestamptz NOT NULL DEFAULT now(),
  updated_at     timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, id),
  FOREIGN KEY (org_id, session_id) REFERENCES app.session (org_id, id),
  FOREIGN KEY (org_id, duplicate_of) REFERENCES app.report (org_id, id),
  CHECK (duplicate_of IS NULL OR status = 'duplicate')
);
-- one machine report per (session, type); revisions bump version on the same row
CREATE UNIQUE INDEX report_session_type ON app.report (org_id, session_id, report_type);
CREATE INDEX report_point    ON app.report USING gist (point);
CREATE INDEX report_region95 ON app.report USING gist (region95);
CREATE INDEX report_feed     ON app.report (org_id, status, occurred_at DESC)
  WHERE review_state IN ('confirmed','auto_accepted') OR urgent;
CREATE INDEX report_sla      ON app.report (org_id, sla_due_at) WHERE status IN ('new','needs_info');
CREATE INDEX report_h3       ON app.report USING gin (h3_cells);
CREATE INDEX report_tsv      ON app.report USING gin (search_tsv);
CREATE INDEX report_fields   ON app.report USING gin (fields jsonb_path_ops);
CREATE INDEX report_author   ON app.report (org_id, author_id, occurred_at DESC);

CREATE TABLE app.report_geometry (                 -- full geometry set per report version (evidence)
  org_id uuid NOT NULL, id uuid NOT NULL DEFAULT uuidv7(),
  report_id uuid NOT NULL, report_version int NOT NULL,
  kind   text NOT NULL CHECK (kind IN ('map','hpd68','hpd95','corridor','mode','user_override','snapped_asset','anchor_fix')),
  geom   geography(Geometry, 4326) NOT NULL,
  verdict app.loc_status, method text, radius95_m real, mass real, conflict boolean,
  evidence jsonb,                                  -- constraints[], data_sources[], notes[], audio_offset_s
  engine_version text NOT NULL, osm_snapshot date,
  created_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, id),
  FOREIGN KEY (org_id, report_id) REFERENCES app.report (org_id, id) ON DELETE CASCADE
);
CREATE INDEX report_geometry_geom ON app.report_geometry USING gist (geom);
CREATE INDEX report_geometry_by_report ON app.report_geometry (org_id, report_id, report_version);

CREATE TABLE app.report_revision (
  org_id uuid NOT NULL, id uuid NOT NULL DEFAULT uuidv7(), report_id uuid NOT NULL,
  base_version int NOT NULL, new_version int NOT NULL,
  actor_id uuid, actor_kind text NOT NULL CHECK (actor_kind IN ('user','system','ai')),
  channel text, reason text, ops jsonb NOT NULL, diff jsonb NOT NULL,
  rerun text CHECK (rerun IN ('extract','validate')),
  eval_consent boolean NOT NULL DEFAULT false,      -- copied from consent_record at write time
  created_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, id), UNIQUE (org_id, report_id, new_version),
  FOREIGN KEY (org_id, report_id) REFERENCES app.report (org_id, id)
);

CREATE TABLE app.report_event (                    -- confirmations + workflow transitions
  org_id uuid NOT NULL, id uuid NOT NULL DEFAULT uuidv7(), report_id uuid NOT NULL,
  kind text NOT NULL,         -- confirm|cancel|location_ok|location_wrong|transition|merge|question|answer
  from_state text, to_state text, channel text, actor_id uuid, note text, ref jsonb,
  at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, id), FOREIGN KEY (org_id, report_id) REFERENCES app.report (org_id, id)
);
CREATE INDEX report_event_by_report ON app.report_event (org_id, report_id, at);

-- ---------- protocols & Q&A ----------
CREATE TABLE app.protocol_doc (
  org_id uuid NOT NULL, id uuid NOT NULL DEFAULT uuidv7(),
  title text NOT NULL, tags text[] NOT NULL DEFAULT '{}', safety_critical boolean NOT NULL DEFAULT false,
  active_version_id uuid, archived_at timestamptz, version int NOT NULL DEFAULT 1,
  PRIMARY KEY (org_id, id)
);
CREATE TABLE app.protocol_version (
  org_id uuid NOT NULL, id uuid NOT NULL DEFAULT uuidv7(), doc_id uuid NOT NULL,
  label text NOT NULL, object_key text NOT NULL, sha256 bytea NOT NULL, mime text NOT NULL,
  effective_date date, ingest_state text NOT NULL DEFAULT 'pending'
     CHECK (ingest_state IN ('pending','parsing','embedding','ready','failed')),
  ingest_error jsonb, uploaded_by uuid NOT NULL, created_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, id), UNIQUE (org_id, doc_id, sha256),
  FOREIGN KEY (org_id, doc_id) REFERENCES app.protocol_doc (org_id, id)
);
CREATE TABLE app.protocol_chunk (
  org_id uuid NOT NULL, id uuid NOT NULL DEFAULT uuidv7(), version_id uuid NOT NULL,
  ord int NOT NULL, section_path text[] NOT NULL, anchor text NOT NULL, page int,
  text text NOT NULL, token_count int NOT NULL, safety_critical boolean NOT NULL DEFAULT false,
  is_active boolean NOT NULL DEFAULT false,         -- true only for the doc's active version (maintained by ingest/patch)
  tsv tsvector GENERATED ALWAYS AS (to_tsvector('simple', text)) STORED,
  embedding vector(1024),                            -- bge-m3 dense (1024-d)
  embed_model text,
  PRIMARY KEY (org_id, id),
  FOREIGN KEY (org_id, version_id) REFERENCES app.protocol_version (org_id, id) ON DELETE CASCADE
);
CREATE INDEX protocol_chunk_tsv ON app.protocol_chunk USING gin (tsv);
CREATE INDEX protocol_chunk_emb ON app.protocol_chunk
  USING hnsw (embedding vector_cosine_ops) WITH (m = 16, ef_construction = 64);   -- pgvector defaults [V]
CREATE INDEX protocol_chunk_org_active ON app.protocol_chunk (org_id) WHERE is_active;

CREATE TABLE app.qa_answer (
  org_id uuid NOT NULL, id uuid NOT NULL DEFAULT uuidv7(),
  session_id text, asked_by uuid NOT NULL, question text NOT NULL, lang text,
  answer text, citations jsonb NOT NULL DEFAULT '[]', covered boolean, refused boolean,
  top_rerank real, retrieved jsonb, model text, prompt_hash bytea,
  state text NOT NULL DEFAULT 'pending' CHECK (state IN ('pending','answered','refused','failed')),
  created_at timestamptz NOT NULL DEFAULT now(), answered_at timestamptz,
  PRIMARY KEY (org_id, id)
);

-- ---------- geo data ----------
CREATE TABLE app.service_area (
  org_id uuid PRIMARY KEY, geom geography(MultiPolygon, 4326) NOT NULL,
  osm_region text NOT NULL,                 -- e.g. geofabrik 'asia/india/southern-zone'
  last_extract_at timestamptz, version int NOT NULL DEFAULT 1
);
CREATE TABLE geo.osm_extract (              -- shared, public data: no org_id, no RLS
  id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  region text NOT NULL, snapshot date NOT NULL, source_sha256 bytea NOT NULL,
  loaded_at timestamptz NOT NULL DEFAULT now(), UNIQUE (region, snapshot)
);
CREATE TABLE geo.osm_feature (
  extract_id bigint NOT NULL REFERENCES geo.osm_extract ON DELETE CASCADE,
  osm_type char(1) NOT NULL, osm_id bigint NOT NULL,
  class text NOT NULL,                      -- normalised: power.line|power.minor_line|power.pole|power.transformer|power.substation|water.standing|water.river|road.*|amenity.*
  name text, ref text, tags jsonb NOT NULL,
  geom geography(Geometry, 4326) NOT NULL,
  PRIMARY KEY (extract_id, osm_type, osm_id, class)
);
CREATE INDEX osm_feature_geom  ON geo.osm_feature USING gist (geom);
CREATE INDEX osm_feature_class ON geo.osm_feature (class, extract_id);
CREATE INDEX osm_feature_name  ON geo.osm_feature USING gin (name gin_trgm_ops);
GRANT SELECT ON ALL TABLES IN SCHEMA geo TO fv_app;      -- write only via the maint job's owner connection [decide]

CREATE TABLE app.asset_layer (
  org_id uuid NOT NULL, id uuid NOT NULL DEFAULT uuidv7(), name text NOT NULL,
  source_object_key text NOT NULL, sha256 bytea NOT NULL, completeness jsonb NOT NULL DEFAULT '{}',
  loaded_at timestamptz, state text NOT NULL DEFAULT 'pending', PRIMARY KEY (org_id, id)
);
CREATE TABLE app.asset_feature (
  org_id uuid NOT NULL, layer_id uuid NOT NULL, asset_id text NOT NULL,
  class text NOT NULL, name text, attrs jsonb NOT NULL DEFAULT '{}',
  geom geography(Geometry, 4326) NOT NULL,
  PRIMARY KEY (org_id, layer_id, asset_id),
  FOREIGN KEY (org_id, layer_id) REFERENCES app.asset_layer (org_id, id) ON DELETE CASCADE
);
CREATE INDEX asset_feature_geom ON app.asset_feature USING gist (geom);
CREATE INDEX asset_feature_cls  ON app.asset_feature (org_id, class);
CREATE INDEX asset_feature_id   ON app.asset_feature USING gin (asset_id gin_trgm_ops);  -- "pole 4471"

-- ---------- config, retention, ops ----------
CREATE TABLE app.engine_config (
  org_id uuid NOT NULL, stage text NOT NULL CHECK (stage IN ('asr','llm','enhancer','embedder','reranker')),
  engine text NOT NULL, params jsonb NOT NULL DEFAULT '{}', hosted boolean NOT NULL DEFAULT false,
  secret_ref text,                         -- name of a secret, never the value (SEC)
  version int NOT NULL DEFAULT 1, updated_by uuid, updated_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, stage)
);
CREATE TABLE app.report_type_config (
  org_id uuid NOT NULL, report_type text NOT NULL, enabled boolean NOT NULL DEFAULT true,
  sla_minutes jsonb NOT NULL DEFAULT '{"critical":15,"high":60,"medium":480}',
  routing jsonb NOT NULL DEFAULT '{}', auto_accept_min_conf real NOT NULL DEFAULT 0.85,
  version int NOT NULL DEFAULT 1, PRIMARY KEY (org_id, report_type)
);
CREATE TABLE app.retention_policy (
  org_id uuid PRIMARY KEY,
  raw_audio_days int NOT NULL DEFAULT 90, playback_days int NOT NULL DEFAULT 365,
  trail_days int NOT NULL DEFAULT 30, transcript_days int, report_days int,
  audit_years int NOT NULL DEFAULT 7, off_shift_trail boolean NOT NULL DEFAULT false,
  version int NOT NULL DEFAULT 1
);
CREATE TABLE app.legal_hold (
  org_id uuid NOT NULL, id uuid NOT NULL DEFAULT uuidv7(),
  scope text NOT NULL CHECK (scope IN ('session','report','user','range')),
  scope_ref text, during tstzrange, reason text NOT NULL,
  created_by uuid NOT NULL, created_at timestamptz NOT NULL DEFAULT now(), released_at timestamptz,
  PRIMARY KEY (org_id, id)
);
CREATE TABLE app.webhook (
  org_id uuid NOT NULL, id uuid NOT NULL DEFAULT uuidv7(), url text NOT NULL,
  events text[] NOT NULL, secret_ref text NOT NULL, active boolean NOT NULL DEFAULT true,
  PRIMARY KEY (org_id, id)
);
CREATE TABLE app.export_job (
  org_id uuid NOT NULL, id uuid NOT NULL DEFAULT uuidv7(), requested_by uuid NOT NULL,
  format text NOT NULL CHECK (format IN ('geojson','kml','gpx','csv')), filter jsonb NOT NULL,
  state text NOT NULL DEFAULT 'queued', object_key text, expires_at timestamptz, error jsonb,
  created_at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY (org_id, id)
);
CREATE TABLE app.idempotency_key (
  org_id uuid NOT NULL, key text NOT NULL, method text NOT NULL, path text NOT NULL,
  request_hash bytea NOT NULL, status int, response jsonb,
  created_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, key)
);
CREATE TABLE app.pipeline_step (               -- one row per stage attempt-set; the job ledger
  org_id uuid NOT NULL, id uuid NOT NULL DEFAULT uuidv7(),
  session_id text NOT NULL, run_id uuid NOT NULL, stage app.stage NOT NULL,
  input_hash bytea NOT NULL,
  status text NOT NULL CHECK (status IN ('queued','running','succeeded','failed','skipped','superseded')),
  job_id bigint, attempts int NOT NULL DEFAULT 0, priority int NOT NULL DEFAULT 50,
  started_at timestamptz, finished_at timestamptz, error jsonb, output_ref jsonb,
  PRIMARY KEY (org_id, id),
  UNIQUE (org_id, session_id, stage, input_hash)
);
CREATE INDEX pipeline_step_open ON app.pipeline_step (org_id, status) WHERE status IN ('queued','running','failed');

CREATE TABLE app.outbox_event (                -- SSE + FCM + webhook source
  seq bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  org_id uuid NOT NULL, topic text NOT NULL, audience_user uuid,  -- null = org-wide (supervisors)
  entity text NOT NULL, entity_id text NOT NULL, payload jsonb NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX outbox_org_seq ON app.outbox_event (org_id, seq);
CREATE FUNCTION app.outbox_notify() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN PERFORM pg_notify('fv_outbox', NEW.org_id::text || ':' || NEW.seq); RETURN NULL; END $$;
CREATE TRIGGER outbox_notify AFTER INSERT ON app.outbox_event
  FOR EACH ROW EXECUTE FUNCTION app.outbox_notify();     -- NOTIFY is delivered at COMMIT

CREATE TABLE app.wearer_voiceprint (            -- opt-in wearer verification only (07 §2); never bystanders
  org_id uuid NOT NULL, user_id uuid NOT NULL, embedding vector(256) NOT NULL,
  consent_id uuid NOT NULL, model text NOT NULL, updated_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, user_id)
);
```

Why `(org_id, id)` composite keys. The session PK is chosen by the phone. If it were a global PK, a phone in org B could probe for org A's session IDs through unique-violation errors. The RLS docs warn that unique, PK and FK checks bypass row security and can form covert channels [V]. With `org_id` leading every key and every FK, a collision can only happen inside the caller's own org.

### 3.4 RLS policies (all tenant tables)

Order inside the initial migration: create every table in §3.3 and §3.5 first, then run this block, then the REVOKEs. Later migrations that add a tenant table re-run the same loop body for that table. The §9.1 tests fail if they forget.

```sql
DO $$
DECLARE t regclass;
BEGIN
  FOR t IN
    SELECT c.oid::regclass FROM pg_class c
    JOIN pg_namespace n ON n.oid = c.relnamespace
    JOIN pg_attribute a ON a.attrelid = c.oid AND a.attname = 'org_id' AND NOT a.attisdropped
    WHERE n.nspname = 'app' AND c.relkind IN ('r','p')        -- includes partitioned parents
  LOOP
    EXECUTE format('ALTER TABLE %s ENABLE ROW LEVEL SECURITY', t);
    EXECUTE format('ALTER TABLE %s FORCE ROW LEVEL SECURITY', t);
    EXECUTE format($p$CREATE POLICY tenant_isolation ON %s AS PERMISSIVE FOR ALL TO fv_app
                      USING (org_id = (SELECT app.current_org()))
                      WITH CHECK (org_id = (SELECT app.current_org()))$p$, t);
    EXECUTE format('GRANT SELECT, INSERT, UPDATE, DELETE ON %s TO fv_app', t);
  END LOOP;
END $$;

-- org table (no org_id column)
ALTER TABLE app.org ENABLE ROW LEVEL SECURITY; ALTER TABLE app.org FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON app.org FOR SELECT TO fv_app USING (id = (SELECT app.current_org()));
GRANT SELECT ON app.org TO fv_app;

-- Field workers: own rows only (restrictive = AND-ed with tenant_isolation) [V: restrictive semantics]
CREATE POLICY fw_own_sessions ON app.session AS RESTRICTIVE FOR SELECT TO fv_app
  USING (NOT app.has_role('field_worker') OR app.has_role('supervisor') OR app.has_role('auditor')
         OR user_id = (SELECT app.current_user_id()));
CREATE POLICY fw_own_reports ON app.report AS RESTRICTIVE FOR SELECT TO fv_app
  USING (NOT app.has_role('field_worker') OR app.has_role('supervisor') OR app.has_role('auditor')
         OR author_id = (SELECT app.current_user_id()));
CREATE POLICY fw_own_outbox ON app.outbox_event AS RESTRICTIVE FOR SELECT TO fv_app
  USING (NOT app.has_role('field_worker') OR app.has_role('supervisor')
         OR audience_user = (SELECT app.current_user_id()));

-- Append-only tables: no UPDATE/DELETE for the app role at all
REVOKE UPDATE, DELETE ON app.report_revision, app.report_event, app.audit_event FROM fv_app;
```

The phone and workers never get any other route to the data. Workers use the same `fv_app` role and set `app.org_id` from the job's `org_id` argument (§4.2). The restrictive field-worker policies are defence in depth. The API also filters by author. If they hurt performance, they can be dropped without weakening tenant isolation.

**Procrastinate tables** (`procrastinate` schema) have no RLS. Job arguments carry only IDs and `org_id`, never transcript text or locations. `fv_app` gets the grants Procrastinate needs on that schema. The schema is created with `procrastinate schema --apply` in the `migrate` container, and upgraded with Procrastinate's migration SQL files run through Alembic.

### 3.5 Audit log with hash chain

```sql
CREATE TABLE app.audit_event (
  org_id      uuid NOT NULL,
  seq         bigint NOT NULL,                  -- per-org, gapless
  at          timestamptz NOT NULL,
  actor       text NOT NULL,                    -- from app.actor
  action      text NOT NULL,                    -- e.g. report.transition, session.finalize, admin.retention.update
  object_kind text NOT NULL, object_id text NOT NULL,
  request_id  text, ip inet, user_agent text,   -- ip/ua set by API via set_config (SEC decides retention)
  before_hash bytea, after_hash bytea,          -- sha256 of canonical JSON of the row before/after
  details     jsonb NOT NULL DEFAULT '{}',      -- no transcript text or coordinates (PII minimisation; SEC)
  prev_hash   bytea NOT NULL,
  row_hash    bytea NOT NULL,
  PRIMARY KEY (org_id, seq)
);   -- RLS via the loop in §3.4; fv_app has INSERT, SELECT only

CREATE FUNCTION app.audit_chain() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE last_seq bigint; last_hash bytea;
BEGIN
  -- serialise appends per org; xact lock is released at COMMIT/ROLLBACK
  PERFORM pg_advisory_xact_lock(hashtextextended('fv.audit.' || NEW.org_id::text, 0));
  SELECT seq, row_hash INTO last_seq, last_hash
    FROM app.audit_event WHERE org_id = NEW.org_id ORDER BY seq DESC LIMIT 1;
  NEW.seq       := coalesce(last_seq, 0) + 1;
  NEW.at        := clock_timestamp();
  NEW.actor     := coalesce(NEW.actor, current_setting('app.actor', true), 'unknown');
  NEW.request_id:= coalesce(NEW.request_id, current_setting('app.request_id', true));
  NEW.prev_hash := coalesce(last_hash, sha256(convert_to('fv-genesis:' || NEW.org_id::text, 'UTF8')));
  NEW.row_hash  := sha256(NEW.prev_hash || convert_to(jsonb_build_object(
                     'org', NEW.org_id, 'seq', NEW.seq, 'at', NEW.at, 'actor', NEW.actor,
                     'action', NEW.action, 'kind', NEW.object_kind, 'id', NEW.object_id,
                     'before', encode(NEW.before_hash,'hex'), 'after', encode(NEW.after_hash,'hex'),
                     'details', NEW.details)::text, 'UTF8'));
  RETURN NEW;
END $$;
CREATE TRIGGER audit_chain BEFORE INSERT ON app.audit_event
  FOR EACH ROW EXECUTE FUNCTION app.audit_chain();

CREATE FUNCTION app.audit_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN RAISE EXCEPTION 'audit_event is append-only'; END $$;
CREATE TRIGGER audit_no_update BEFORE UPDATE OR DELETE ON app.audit_event
  FOR EACH ROW EXECUTE FUNCTION app.audit_immutable();
CREATE TRIGGER audit_no_truncate BEFORE TRUNCATE ON app.audit_event
  FOR EACH STATEMENT EXECUTE FUNCTION app.audit_immutable();

-- generic row auditor on business tables
CREATE FUNCTION app.audit_row() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE o jsonb; n jsonb; r jsonb;
BEGIN
  -- branch on TG_OP instead of touching NEW/OLD fields directly: works for DELETE and for
  -- tables without an `id` column (retention_policy, engine_config use org_id/stage keys)
  IF TG_OP <> 'INSERT' THEN o := to_jsonb(OLD); END IF;
  IF TG_OP <> 'DELETE' THEN n := to_jsonb(NEW); END IF;
  r := coalesce(n, o);
  INSERT INTO app.audit_event (org_id, action, object_kind, object_id, before_hash, after_hash, details, prev_hash, row_hash)
  VALUES ((r->>'org_id')::uuid, TG_TABLE_NAME || '.' || lower(TG_OP), TG_TABLE_NAME,
          coalesce(r->>'id', r->>'stage', r->>'report_type', r->>'org_id'),
          CASE WHEN o IS NOT NULL THEN sha256(convert_to(o::text,'UTF8')) END,
          CASE WHEN n IS NOT NULL THEN sha256(convert_to(n::text,'UTF8')) END,
          '{}', '\x', '\x');                    -- prev/row hash filled by audit_chain
  RETURN NULL;
END $$;
-- attach AFTER INSERT/UPDATE/DELETE to: report, report_revision, report_event, device, app_user,
-- engine_config, retention_policy, legal_hold, protocol_doc, protocol_version, webhook, export_job.
-- session: AFTER UPDATE OF state only (avoid audit noise from chunk progress).
```

Notes:
- `sha256(bytea)` is built into Postgres, so no pgcrypto is needed. `jsonb::text` output is deterministic for a given value, and the verifier (`GET /audit/verify`, plus a nightly job) recomputes with the same expression.
- The advisory lock serialises audit appends **per org**. Expected rate is ≤ tens per second per org, so contention is negligible [measure].
- The audit trigger runs as the invoking role (`fv_app`) under FORCE RLS. That works because `app.org_id` is always set in our transactions. A transaction without the setting fails, because the INSERT's WITH CHECK rejects it. That failure is intended.
- Tamper evidence outside the database (nightly anchor of the last `row_hash` per org to WORM storage with S3 Object Lock, and signing) is **SEC H9**.
- 7-year retention: a yearly maintenance job run as `fv_owner` drops whole years *after* writing a signed checkpoint `(org, last_seq, row_hash)`, which becomes the new genesis. That job briefly disables the immutable trigger in its own transaction. This is documented as a privileged runbook step (SEC).

### 3.6 Partitioning decisions

| Table | Volume estimate (pilot: 100 workers, 9 h shifts) | Decision |
|---|---|---|
| `device_trail` | idle 1 fix / 30–60 s, plus 1 Hz while recording (≈ 20 min/day) → ≈ 1.5–2.5k rows/worker/day → ≈ 6–9 M rows/month | **RANGE partition by month on `t_utc`.** Retention is `DROP`/`DETACH` of a partition (or a per-org DELETE when orgs have different `trail_days`, see §4.9). A periodic task creates partitions 3 months ahead |
| `context_event` | 90-min trail slices are **not** copied here (they live in `device_trail`). Session-local events only: ≈ 50–300 rows/session | Not partitioned. Revisit above ~200 M rows |
| `audit_event` | ≈ 10–50 per report | Not partitioned. Per-year partitions if retention-by-drop is wanted [decide] |
| `outbox_event` | ≈ 10 per session | Not partitioned. Rows older than 24 h deleted hourly |
| Procrastinate jobs | ≈ 10 per session | `delete_jobs="successful"` on workers [V: `delete_jobs` worker option]. `pipeline_step` is the durable ledger |

"Behind me" uses `device_trail` rows for `[t_utt − 90 min, t_utt]` for the session's device. 07 §5.3 has the phone send a trail slice with the session. The server writes it into `device_trail` (deduplicated by PK), so overlapping slices cost nothing.

### 3.7 Spatial query patterns

```sql
-- R1/R2 bbox (geography && geography uses the GIST index)
WITH env AS (SELECT ST_MakeEnvelope($w,$s,$e,$n,4326)::geography AS g)
SELECT r.* FROM app.report r, env
WHERE (r.review_state IN ('confirmed','auto_accepted') OR r.urgent)
  AND (r.point && env.g OR r.region95 && env.g)
  AND r.status = ANY($statuses) AND r.occurred_at >= $from AND r.occurred_at < $to
ORDER BY r.occurred_at DESC, r.id DESC LIMIT $limit;

-- near=lon,lat,radius: ST_DWithin on geography is in metres and uses the index [V]
SELECT ... WHERE ST_DWithin(r.point, ST_MakePoint($lon,$lat)::geography, $radius_m);

-- trail slice for the geo engine
SELECT t_utc, ST_Y(geom::geometry) lat, ST_X(geom::geometry) lon, accuracy_m, speed_mps, bearing_deg
FROM app.device_trail
WHERE org_id = app.current_org() AND device_id = $dev
  AND t_utc BETWEEN $t_utt - interval '90 minutes' AND $t_end   -- partition pruning
ORDER BY t_utc;

-- features for a conditional, inside the grid bounds
SELECT class, name, ref, ST_AsBinary(geom) FROM geo.osm_feature
WHERE extract_id = $current_extract AND class = ANY($classes)
  AND geom && ST_MakeEnvelope($w,$s,$e,$n,4326)::geography;
```

### 3.8 Hybrid retrieval (pgvector + full-text, reciprocal-rank fusion)

```sql
SET LOCAL hnsw.ef_search = 100;                 -- default 40 [V]
SET LOCAL hnsw.iterative_scan = relaxed_order;  -- needed on 0.8.x so RLS/WHERE filtering after the
                                                -- index scan still returns k rows; default-on in 1.0 [V]
WITH dense AS (
  SELECT id, row_number() OVER () AS r FROM (
    SELECT id FROM app.protocol_chunk
    WHERE is_active
    ORDER BY embedding <=> $1::vector LIMIT 50) d
), sparse AS (
  SELECT id, row_number() OVER (ORDER BY rank DESC) AS r FROM (
    SELECT id, ts_rank_cd(tsv, q) AS rank
    FROM app.protocol_chunk, websearch_to_tsquery('simple', $2) q
    WHERE is_active AND tsv @@ q ORDER BY rank DESC LIMIT 50) s
)
SELECT id, coalesce(1.0/(60 + d.r), 0) + coalesce(1.0/(60 + s.r), 0) AS rrf
FROM dense d FULL OUTER JOIN sparse s USING (id)
ORDER BY rrf DESC LIMIT 20;          -- then bge-reranker-v2-m3 in the worker; answer from top 5–8
```

RLS adds `org_id = current_org()` after the HNSW scan, because the index is shared across orgs. With many tenants of very different sizes, filtered HNSW loses recall. The pgvector README suggests partial indexes for a few filter values and partitioning for many [V]. Pilot (1–3 orgs): one index plus iterative scan. Product: per-org partial HNSW indexes for large orgs (`WHERE org_id = '<uuid>'`), created by the org-onboarding job [decide]. The `'simple'` text-search config is used because Postgres ships no Kannada stemmer. It tokenises Kannada script on whitespace, which is adequate for exact-term BM25-style matching [measure].

### 3.9 Report vector tiles (optional, Phase 3)

`ST_AsMVT` / `ST_AsMVTGeom` / `ST_TileEnvelope` work in Web Mercator geometry [V]. Our columns are geography. Q4 therefore does `ST_Transform(point::geometry, 3857)` in the query, backed by an expression GIST index `((ST_Transform(point::geometry, 3857)))`. Until reports number in the tens of thousands per view, GeoJSON (R2) plus client-side Supercluster (04) is enough.

---

## 4. Job pipeline (Procrastinate)

### 4.1 App, queues, priorities

```python
# services/api/fieldvoice_api/jobs/app.py
import procrastinate
app = procrastinate.App(connector=procrastinate.PsycopgConnector(conninfo=settings.db_dsn_app))
```

| Queue | Workers | Concurrency | Tasks |
|---|---|---|---|
| `ingest` | worker-cpu | 4 | `assemble`, `ingest_protocol`, `ingest_asset_layer` |
| `asr` | worker-gpu (or worker-asr-hosted) | 1 per GPU | `asr` |
| `llm` | worker-gpu (calls vLLM; HTTP-bound) | 8 (vLLM batches) | `triage`, `extract`, `answer` |
| `embed` | worker-gpu | 2 | `embed` |
| `pipeline` | worker-cpu | 4 | `align`, `validate`, `geo`, `report` |
| `notify` | worker-cpu | 8 (I/O) | `notify`, `webhook_deliver`, `export` |
| `media` | worker-cpu | 1 (low) | `playback_enhance` |
| `maint` | worker-cpu | 1 | `osm_extract`, `retention`, `partitions`, `audit_anchor`, `sla_check`, `retry_stalled`, `outbox_prune`, `idempotency_prune` |

Priorities (Procrastinate `priority`; higher runs first): **urgent = 100**, worker-facing revision = 70, normal session = 50, protocol ingest = 20, reprocess/backfill = 0. A GPU worker with one slot takes the highest-priority `todo` job first. Urgent sessions therefore jump the ASR queue without a separate queue.

### 4.2 Common task wrapper

Every task has the signature `(org_id: str, session_id: str, run_id: str, input_ref: dict)` (or the equivalent for non-session tasks) and is wrapped by one decorator:

```python
def stage_task(stage: Stage, *, queue: str, retry: RetryStrategy, timeout_s: int):
    def deco(fn):
        @app.task(name=f"fv.{stage}", queue=queue, retry=retry, pass_context=True)
        async def task(context, *, org_id, session_id, run_id, input_ref, priority=50):
            async with tenant_tx(job_ctx(org_id, context)) as conn:
                step = await steps.claim(conn, session_id, stage, input_ref)   # upsert pipeline_step
                if step.status == "succeeded":            # idempotent replay
                    return await steps.defer_next(conn, step)
            try:
                async with asyncio.timeout(timeout_s):    # Procrastinate has no per-job timeout of its own
                    out = await fn(org_id=org_id, session_id=session_id, input_ref=input_ref, step=step)
            except Exception as e:
                await steps.record_attempt_failure(org_id, step, e, last=is_last_attempt(context, e))
                raise                                     # Procrastinate applies the retry strategy
            async with tenant_tx(job_ctx(org_id, context)) as conn:
                await steps.complete(conn, step, out)     # write outputs + session.stage
                await steps.defer_next(conn, step, out)   # next job deferred on THIS connection
        return task
    return deco
```

- **Atomic hand-off.** The output rows, the `pipeline_step` success row and the next job's INSERT commit together (`task.configure(connection=conn, priority=…, queueing_lock=…)`) [V]. If the worker crashes after the commit, the next job already exists. If it crashes before, the retry recomputes.
- **Idempotency.** Each stage computes `input_hash` (sha256 of the input row IDs and digests, engine name and version, and params). `pipeline_step` is UNIQUE on `(session, stage, input_hash)`, and output tables are UNIQUE on `input_hash`. A replayed job finds the existing output and only re-defers the next stage. `queueing_lock = f"{stage}:{session_id}"` stops duplicate `todo` jobs. `AlreadyEnqueued` is caught and ignored [V].
- **Serialisation.** `lock = f"session:{session_id}"` on extract/validate/geo/report. Two revisions can't race on one report: Procrastinate runs jobs that share a lock one at a time.
- **Last attempt.** `context.task.retry_strategy.get_retry_decision(exception=e, job=context.job)` returning `None` means this is the final attempt [V]. Then `pipeline_step.status = failed`, `session.state = failed` with `failed_stage`, an outbox event goes out, and the **failure path** runs (§4.8).
- **Stalled jobs.** Workers heartbeat (default every 10 s). A periodic `retry_stalled` task calls `job_manager.get_stalled_jobs()` and `retry_job()` [V]. It runs every 2 minutes, because a stuck urgent job must not wait 10.
- **Cancellation.** A reprocess or a newer revision supersedes in-flight work: `cancel_job_by_id(..., abort=True)` [V]. Async tasks get `CancelledError` at the next `await` [V]. Superseded steps are marked `superseded`.

### 4.3 Stage contracts

| Task | Queue | Input | Output (tables) | Next | Retry | Timeout |
|---|---|---|---|---|---|---|
| `assemble` | ingest | session id; all `audio_chunk` + `expected_digests` | Verifies each object's sha256 against the manifest. Decodes the FLAC chunks into one 16 kHz mono stream (ffmpeg via `fieldvoice_audio.io.load`). Checks offset continuity, writing gaps into `session.manifest.gaps`. Writes `org/{org}/s/{sid}/assembled.flac` + `session.during` | `asr`; `playback_enhance` (priority 0) | `RetryStrategy(max_attempts=5, exponential_wait=2)` [V param names] | 120 s |
| `asr` | asr | assembled object, `engine_config[asr]` | `transcript(kind=final)` with word timestamps. Engine heuristics (§6.4): VAD segment, `louder`, loop/prompt-copy/stock checks, temperature ladder | `align` | `max_attempts=3, exponential_wait=5`; `retry_exceptions=(EngineUnavailable, TimeoutError)` | 10 × audio duration, min 120 s |
| `align` | pipeline | transcript, `session.clock_fit`, `device_trail` slice, context events | `transcript.alignment`: per segment/word UTC, interpolated fix, speed, course over ground, heading. Pure (`fieldvoice_core.timeline`) | `triage` | `max_attempts=3, wait=2` | 30 s |
| `triage` | llm | transcript (+ English translation if the org's language ≠ en) | `triage_result`: intent, report_types, candidate conditional kinds, urgent, severity_hint | `extract` (report/both), `answer` (question/both), `notify` (none/command) | `max_attempts=4, exponential_wait=3`; `retry_exceptions=(LlmUnavailable, LlmBadJson)` | 45 s |
| `extract` | llm | transcript, triage, report types, optional `revision_id` | `extraction` per report type: fields + constraints with evidence spans. Two samples (T=0.1/0.7) for self-consistency (05 §4.1) | `validate` | as triage | 90 s |
| `validate` | pipeline | extraction | `extraction.validation`: spans are fuzzy substrings (rapidfuzz partial ≥ 90), numbers re-parsed by `quantities`, units from the enum, no coordinates, schema-valid. Failing slots are dropped. If ≥ 1 required slot is dropped and `reask=false`, re-defer `extract` once with the failures as feedback | `geo` (or `extract` re-ask) | `max_attempts=2` (deterministic) | 15 s |
| `geo` | pipeline | validated constraints, aligned context, data sources | `report_geometry` rows (map, hpd68, hpd95, modes, corridor, anchor_fix, snapped_asset) + verdict | `report` | `max_attempts=3, wait=5`; OSM/DB errors only | 60 s (grid ≤ 4 M cells) |
| `report` | pipeline | extraction, geometry, type plugin | Upserts `report` (version+1). Severity = max(AI, type rule, existing floor). Summary, spoken summary, `auto_accept_eligible`, `sla_due_at`, h3 cells. `session.state = processed`. Outbox `report.created/updated` | `notify` | `max_attempts=3, wait=2` | 15 s |
| `answer` | llm | question text, org protocols | `qa_answer`: hybrid retrieval → rerank → LLM JSON `{answer, citations, covered}` → verbatim-quote validator → answer or refusal | `notify` | `max_attempts=3, exponential_wait=3` | 60 s |
| `notify` | notify | outbox seq / entity | FCM data message `{type, session_id}` with no content (SEC H7). `ReportType.notify()` routing keys → webhooks (`webhook_deliver`) | — | `max_attempts=8, exponential_wait=2` (FCM 5xx/429) | 20 s |
| `playback_enhance` | media | assembled audio | DeepFilterNet3 → 48 kHz → Opus `playback.opus` (06 §1.3). Never fed back to ASR | — | `max_attempts=3, wait=60` | 5 × duration |
| `ingest_protocol` | ingest | `protocol_version` | Parse with docling. Chunk by heading (200–600 tokens, procedures kept whole). Insert `protocol_chunk` rows (`is_active=false`) | `embed` | `max_attempts=3, wait=30` | 15 min |
| `embed` | embed | chunk ids (batch ≤ 64) | bge-m3 dense vectors. When the version is complete, flip `is_active` for the version and `ingest_state=ready` in one txn | — | `max_attempts=5, exponential_wait=5` | 10 min |
| `osm_extract` | maint | org service area (periodic, nightly 02:30 UTC) | Download the Geofabrik region PBF (cached by ETag/sha). `osmium extract` by service-area polygon. `osmium tags-filter` for the classes in `fieldvoice_geo.classes`. COPY into `geo.osm_feature` under a new `osm_extract` row. Swap `current_extract` atomically. Keep the previous 2 snapshots (golden tests pin a snapshot) | — | `max_attempts=3, wait=600` | 2 h |
| `retention` | maint | per org (periodic, nightly 03:00 UTC). The fan-out uses `app.list_org_ids()` | §4.9 | — | `max_attempts=3, wait=300` | 1 h |
| `partitions` | maint | weekly | Create `device_trail` partitions 3 months ahead | — | 3 | 5 min |
| `audit_anchor` | maint | nightly | Last `(seq, row_hash)` per org → WORM bucket (SEC H9). Verifies the chain since the last anchor | — | 5 | 30 min |
| `sla_check` | maint | every minute | Reports past `sla_due_at` in `new` → outbox `report.sla_breached` → notify | — | 1 | 30 s |
| `retry_stalled` | maint | every 2 min (`queueing_lock="retry_stalled"`) | `get_stalled_jobs()` → `retry_job()` [V] | — | 0 | 60 s |
| `export` | notify | export_job | Build GeoJSON/KML/GPX/CSV with `fieldvoice_geo.export` → object store → `export.ready` | — | 3 | 10 min |

Periodic tasks use `@app.periodic(cron="30 2 * * *", periodic_id="osm_nightly")` stacked on `@app.task`. They receive `timestamp` and run in UTC unless `tzinfo` is given [V].

### 4.4 Flow per session

```
finalize (API txn) ──defer──► assemble ─► asr ─► align ─► triage ─┬─► extract ─► validate ─► geo ─► report ─► notify
                    └─ urgent_hint: placeholder report + outbox     ├─► answer ─────────────────────────────► notify
                                                                     └─► (none/command) session.processed ─► notify
assemble ─(priority 0)─► playback_enhance
```

`both` (a question inside a report) runs `extract` and `answer` in parallel. `report` and `answer` each emit their own outbox event. The phone's result bundle shows whatever is ready.

### 4.5 Report decision inside `report`

```
severity        = max(type.severity(fields, text), triage.severity_hint, report.severity_ai_floor)
auto_accept_ok  = not urgent and severity < high
                  and extraction_conf ≥ cfg.auto_accept_min_conf
                  and location_status == 'pin' and not conflict and validation.dropped == []
review_state    = 'pending_review'  (the phone auto-accepts after its spoken summary unless vetoed,
                                     then POSTs confirmation channel=auto → 'auto_accepted')
```

Auto-accept is decided by the server but carried out by the phone. 07 §4 step 6 requires the spoken summary and a veto window, and the server can't know whether the user heard it.

### 4.6 Revision re-run

`POST /reports/{rid}/revisions` runs in one transaction. It classifies the ops:

| Ops present | What happens | Re-run |
|---|---|---|
| `fix_words` | New `transcript(kind=human, parent_id=<current>, revision_id)` with the edited words. Word timestamps of untouched words are kept. Edited spans get the span's start and end | **from `extract`** with `input_ref={transcript_id: new, revision_id}`, priority 70. Then validate → geo → report. Report version + 1 when done |
| `change_type` | Report type changes and `extraction` must be redone for the new type | **from `extract`** (same transcript) |
| `set_field` only | Patch `fields`, validate against the type's schema synchronously (422 if invalid), recompute severity (a downward change needs SV) | `validate` is skipped: human-entered values are evidence of their own. Severity rules run inline |
| `move_pin` only | Insert a `report_geometry(kind=user_override)`. `report.point` takes the override and `location_status=pin`. **Computed geometries are kept** (05 §7) | none |
| `set_severity` | Inline. Raising is anyone, lowering is SV with justification | none |

Concurrency: `If-Match` must equal `report.version` (412 otherwise). The re-run tasks carry `lock=f"session:{sid}"`. An older in-flight re-run for the same report is aborted and marked `superseded`. The `report` stage of a re-run writes only if `report.version` still equals the version the revision produced. A newer edit wins. If a user override exists, the `report` stage keeps it unless the revision's `fix_words` touched a spatial evidence span. In that case it clears the override and asks for review again (reason `location_recomputed`).

Every revision row with `eval_consent` becomes a candidate eval case (07 §7, quality loop): the original transcript and extraction, the human fix, and the final pin.

### 4.7 Urgent-hazard fast path

Goal: a hazard is on the dashboard as *UNCONFIRMED* within seconds of upload, before ASR has finished (07 principle 6).

1. **Phone hint (before ASR).** `urgent_hint=true` in the manifest, from the hazard button or a hazard keyword spotted on the phone. The phone uploads that session **first**, chunk 1 first. On `PUT /sessions` (not waiting for finalize), the API creates a placeholder `report(report_type='generic.hazard', urgent=true, review_state='machine_draft', severity='high', location_status='pin'|'cloud')` from the latest trail fix and its accuracy. Outbox `report.urgent`. `notify` runs at priority 100: SSE to supervisors plus any `routing` webhooks. It shows on the dashboard with a hatched "unconfirmed, audio only" marker and a link to the playable chunk 1.
2. **Pipeline at priority 100.** Every stage job for that session is deferred with `priority=100`. On a busy GPU the urgent ASR goes next.
3. **Triage hint (no phone hint).** If `triage.urgent=true`, the `triage` task itself upserts the report as urgent (raise only) with the "here" location and emits `report.urgent` in the same transaction that defers `extract`. Extraction and geo then refine it in place: same report row, version + 1.
4. **Never lower.** Later stages can refine type and location but can't clear `urgent` or lower severity. Only a supervisor transition can, and it is audit-logged.
5. **Failure.** If ASR or LLM fails on an urgent session, the placeholder stays up with `failed_stage` shown. Supervisors are paged (`report.pipeline_failed`), with the raw audio playable.

### 4.8 Failure states

| Failure | Session | Report | User-visible |
|---|---|---|---|
| Chunks missing > 24 h after finalize | `receiving`. After 7 d → `abandoned` (audio kept per retention) | none | Phone keeps retrying. Admin list of incomplete sessions |
| `assemble` digest mismatch | `failed/assemble` | none | Phone asked (FCM `reupload`) to re-PUT the listed chunks. This is the only case where the server asks for a resend |
| `asr` exhausted | `failed/asr` | urgent placeholder stays | Phone shows its on-device draft as "server couldn't transcribe". Supervisor sees audio only |
| `extract`/`validate` gave nothing usable | `processed`, `outcome=report` | `pending_review`, `location_status=unresolved`, `review_reasons=['extraction_failed']` | Phone falls back to on-screen review |
| `geo` exception | report built with `location_status=unresolved` plus the anchor fix | `pending_review` | "Couldn't place it. Is it where you are now?" |
| `answer` exhausted | `qa_answer.state=failed` | — | Refusal text ("Can't answer right now…"). Never model-only knowledge |
| `notify` exhausted | — | — | Phone falls back to polling `GET /sessions/{id}` on its next WorkManager run |

Admins re-run from the failed stage with `POST /admin/jobs/{id}/retry` or `/sessions/{sid}/reprocess`.

### 4.9 Retention job

Per org (`SET LOCAL app.org_id`):

1. Load the `retention_policy` and the active `legal_hold`s.
2. Raw audio older than `raw_audio_days`, with no hold on the session, report, user or range: delete the objects, set `audio_chunk.purged_at`, and set session `state=purged` only if all derived data allows it.
3. Playback copies older than `playback_days`.
4. `device_trail` older than `trail_days`: per-org DELETE, batched 10k rows by partition, or DROP a whole partition when all orgs' windows have passed it. With `off_shift_trail=false`, points with `on_shift=false` are dropped at ingest.
5. `transcript_days` / `report_days` if set (null means keep per contract).
6. Every deletion writes one summarising audit event `retention.purge {counts, cutoff}`.

Object-store lifecycle rules are a second safety net. They are not the primary mechanism, because S3 lifecycle rules can't see legal holds. Crypto-shredding per tenant is SEC H10.

---

## 5. Server-side state machines

### 5.1 Session

```
           PUT /sessions/{sid}
 (none) ──────────────────────► receiving ──finalize & complete──► queued ──assemble starts──► processing(stage=…)
                                   │  ▲                                                          │
                     chunk arrives │  └── finalize, incomplete (202 missing[])                    ├─ report/answer/notify done ─► processed
                                   │                                                              └─ stage exhausted ─► failed(failed_stage)
                       7 d idle ──►abandoned                                                                  │
 processed/failed/abandoned ──retention──► purged                         admin retry / reprocess ◄──────────┘ (→ processing)
 processed ──revision with re-run──► processing(stage=extract…) ──► processed      (session.version+1)
```

| From | Event | To | Guard | Side effects |
|---|---|---|---|---|
| — | `PUT /sessions` | receiving | device owned; pipeline enabled | audit; urgent placeholder if `urgent_hint` |
| receiving | finalize | queued | all chunks + event parts present, digests match | defer `assemble`; clock fit |
| receiving | finalize | receiving | something missing | `expected_*` stored; 202 |
| receiving | last missing chunk arrives after finalize | queued | complete | defer `assemble` |
| queued | `assemble` starts | processing | — | `stage=assemble` |
| processing | stage success | processing | — | `stage=<next>` (one UPDATE per stage, same txn as outputs) |
| processing | last stage success | processed | — | `processed_at`; outbox |
| processing | retries exhausted | failed | — | `failed_stage`; outbox; urgent paging |
| failed | admin retry | processing | AD | — |
| processed | revision with re-run | processing | — | — |
| receiving | 7 days with no finalize | abandoned | — | audit |
| any terminal | retention | purged | no legal hold | objects deleted; metadata kept |

### 5.2 Report

Two orthogonal dimensions. The UX (04 §4.4) treats *unconfirmed* as a flag, not a status.

**Review dimension** (worker ↔ AI):

```
machine_draft ──report stage──► pending_review ──confirm──────► confirmed
                                     │        ──auto (no veto)─► auto_accepted
                                     │        ──cancel─────────► withdrawn
                                     └─ location_wrong ─► pending_review (reason)   ◄── revision re-run lands here
confirmed/auto_accepted ──worker revision with fix_words/change_type──► pending_review
confirmed/auto_accepted ──supervisor revision──► (unchanged)
```

**Workflow dimension** (dashboard). Applies once the report is visible: `review_state ∈ {confirmed, auto_accepted}` or `urgent`.

```
new ──ack──► acknowledged ──assign──► dispatched ──► resolved ──reopen──► acknowledged
 │               │                       │
 └───────── needs_info (ask worker) ─────┘ ──worker answers──► previous state
 any open ──merge──► duplicate (terminal; duplicate_of set)
```

| Transition | Who | Guard |
|---|---|---|
| new → acknowledged | SV | — |
| acknowledged → dispatched | SV | `assignee_id` required |
| acknowledged/dispatched → resolved | SV | note required for `urgent` |
| resolved → acknowledged (reopen) | SV | — |
| new/acknowledged/dispatched → needs_info | SV | creates an R9 question |
| needs_info → previous | system on worker reply, or SV | — |
| any non-terminal → duplicate | SV | target in the same org, not itself a duplicate, type compatible |
| urgent → not urgent, severity down | SV | justification; audit |

`sla_due_at = occurred_at + report_type_config.sla_minutes[severity]`. It is set when the report enters `new`, and cleared on `acknowledged`.

### 5.3 Protocol version and Q&A

`protocol_version`: `pending → parsing → embedding → ready | failed`. Activation (`PATCH /protocols/{doc}` with `active_version_id`, or automatically when the first version becomes ready) flips `is_active` on chunks in one transaction.

`qa_answer`: `pending → answered | refused | failed`.

---

## 6. Packages, plugin registry, `vrec` port

### 6.1 Package boundaries and dependencies

```
fieldvoice-core   (pydantic, numpy-free)      ◄── everyone
fieldvoice-audio  (numpy, soundfile, ffmpeg, sherpa-onnx, deepfilternet[extra])   ─► core
fieldvoice-asr    (extras: [faster-whisper], [mlx], [saaras])                       ─► core, audio
fieldvoice-llm    (httpx; OpenAI-compatible)                                         ─► core
fieldvoice-geo    (numpy, scipy, shapely 2, pyproj, rasterio, h3, psycopg)           ─► core
fieldvoice-rag    (docling[extra], httpx)                                            ─► core, llm
packs/utilities   (report types, conditionals, asset classes, data sources)          ─► core, geo
services/api      (fastapi, procrastinate, psycopg, boto3/aioboto3, firebase HTTP)   ─► all of the above
```

Rules: `core` imports none of the others. Engines are optional extras, so the API image doesn't carry CUDA. `services/api` is the only package that knows about Postgres tables and Procrastinate. Library packages receive plain data (pydantic models, numpy arrays, `Protocol`-typed collaborators), which keeps them testable without a database. `fieldvoice-geo`'s PostGIS `DataSource` is the one exception, and it takes a connection as an argument.

### 6.2 Registry

Entry-point groups (renamed from 05's `fieldai.*` to `fieldvoice.*`, per 07): `fieldvoice.conditionals`, `fieldvoice.report_types`, `fieldvoice.sources`, `fieldvoice.asr_engines`, `fieldvoice.enhancers`, `fieldvoice.answerers`, `fieldvoice.exporters`, `fieldvoice.embedders`.

```python
# fieldvoice_core/registry.py
from importlib.metadata import entry_points
from typing import TypeVar, Generic
T = TypeVar("T")

class Registry(Generic[T]):
    def __init__(self, group: str, key: str): self.group, self.key, self._items = group, key, {}
    def register(self, obj: T) -> T:
        k = getattr(obj, self.key)
        if k in self._items: raise ValueError(f"duplicate {self.group}:{k}")
        self._items[k] = obj; return obj
    def get(self, k: str) -> T: return self._items[k]
    def all(self) -> dict[str, T]: return dict(self._items)
    def load(self) -> None:
        for ep in entry_points(group=self.group):
            obj = ep.load()
            self.register(obj() if isinstance(obj, type) else obj)

CONDITIONALS = Registry["Conditional"]("fieldvoice.conditionals", "kind")
REPORT_TYPES = Registry["ReportType"]("fieldvoice.report_types", "name")
SOURCES      = Registry["DataSource"]("fieldvoice.sources", "name")
ASR_ENGINES  = Registry["AsrEngine"]("fieldvoice.asr_engines", "name")
# … enhancers, answerers, exporters, embedders
```

A pack's `pyproject.toml`:

```toml
[project.entry-points."fieldvoice.report_types"]
"utility.hazard" = "fieldvoice_pack_utilities.reports.hazard:Hazard"
[project.entry-points."fieldvoice.conditionals"]
near_asset_class = "fieldvoice_pack_utilities.conditionals.near_asset_class:NearAssetClass"
```

The API loads all registries at startup and exposes `/admin/report-types`, so the enabled types can be seen. Each plugin's `version` goes into every output row (`type_version`, `conditional_version` in geometry evidence), which keeps results reproducible.

### 6.3 Protocol signatures

```python
# fieldvoice_core/types.py (abridged; full models generated from /schemas)
from typing import Protocol, ClassVar, Literal, Any, AsyncIterator, runtime_checkable
from pydantic import BaseModel
import numpy as np

Severity = Literal["info", "low", "medium", "high", "critical"]

class Word(BaseModel): w: str; t_ms: int; end_ms: int | None = None; conf: float | None = None
class Segment(BaseModel):
    idx: int; start_ms: int; end_ms: int; lang: str | None; text: str
    text_en: str | None = None; words: list[Word] = []
class Transcript(BaseModel):
    engine: str; engine_version: str; params: dict[str, Any]; languages: list[str]
    segments: list[Segment]; metrics: dict[str, float] = {}

class Evidence(BaseModel): segment: int; text: str
class Distance(BaseModel):
    value: float; unit: Literal["m","km","ft","yd","mi","steps","poles","blocks","minutes_drive","minutes_walk"]
    hedge: Literal["none","about","vague"] = "none"
class ConstraintBase(BaseModel):
    kind: str; applies_to: Literal["subject","scene"] = "subject"; evidence: Evidence

# ---- audio / asr ----
@runtime_checkable
class AsrEngine(Protocol):
    name: ClassVar[str]                       # "faster-whisper", "mlx-whisper", "saaras"
    version: str                              # model + runtime version, stored in transcript
    hosted: ClassVar[bool]                    # True → requires org consent (SEC H11)
    async def transcribe(self, audio: np.ndarray, sr: int, *, langs: list[str],
                         hints: "AsrHints") -> Transcript: ...

class AsrHints(BaseModel):
    initial_prompt: str | None = None         # per-org; default = vrec PROMPT
    keyterms: list[str] = []                  # asset names (Saaras keyterm biasing)
    word_timestamps: bool = True

class Enhancer(Protocol):
    name: ClassVar[str]
    def process(self, audio: np.ndarray, sr: int) -> tuple[np.ndarray, int]: ...

class Embedder(Protocol):
    name: ClassVar[str]; dim: ClassVar[int]
    async def embed(self, texts: list[str]) -> np.ndarray: ...

# ---- llm ----
class LlmClient(Protocol):
    async def json(self, *, system: str, user: str, schema: dict, temperature: float = 0.1,
                   max_tokens: int = 2048, seed: int | None = None) -> dict: ...

# ---- geo (05 §4.2, renamed) ----
class GeoContext(BaseModel, arbitrary_types_allowed=True): ...   # t_utt, fix, track, heading, speed, mode, grid, data, notes
class LikelihoodField: logp: np.ndarray

class Conditional(Protocol):
    kind: ClassVar[str]; version: ClassVar[str]
    Schema: ClassVar[type[ConstraintBase]]
    prompt_fragment: ClassVar[str]
    examples: ClassVar[list[tuple[str, dict]]]
    required_context: ClassVar[set[str]]      # {"track"}, {"heading"}, {"fix"}
    def extent_m(self, c: ConstraintBase, ctx: GeoContext) -> float: ...
    def resolve(self, c: ConstraintBase, ctx: GeoContext) -> LikelihoodField: ...

class ReportType(Protocol):
    name: ClassVar[str]; version: ClassVar[str]
    Fields: ClassVar[type[BaseModel]]
    prompt_fragment: ClassVar[str]
    examples: ClassVar[list[tuple[str, dict]]]
    default_subject_asset_class: ClassVar[str | None]
    pin_radius_target_m: ClassVar[float]
    def severity(self, fields: BaseModel, text: str) -> Severity: ...     # combined by max(); can only raise
    def summary(self, fields: BaseModel, loc: "LocationSummary", lang: str) -> tuple[str, str]: ...  # (title, spoken)
    def notify(self, report: "FieldReport") -> list[str]: ...              # routing keys

class DataSource(Protocol):
    name: ClassVar[str]; provides: ClassVar[set[str]]
    async def query(self, cls: str, bounds_wgs84: tuple[float, float, float, float], *,
                    name: str | None = None) -> "FeatureSet": ...
    def completeness(self, cls: str, region: "Region") -> float: ...

# ---- rag / export / storage ----
class Answerer(Protocol):
    name: ClassVar[str]
    async def answer(self, question: str, lang: str, retriever: "Retriever") -> "Answer": ...

class Exporter(Protocol):
    name: ClassVar[str]; media_type: ClassVar[str]; extension: ClassVar[str]
    def export(self, tracks: list["Track"], reports: list["FieldReport"], out: "BinaryIO") -> None: ...

class ObjectStore(Protocol):            # services/api only
    async def put(self, key: str, data: bytes, *, sha256: bytes, content_type: str) -> None: ...
    async def get(self, key: str) -> bytes: ...
    async def presign_get(self, key: str, ttl_s: int) -> str: ...
    async def delete(self, key: str) -> None: ...
```

### 6.4 Porting `vrec` (from 02 §2 and §4.1)

| `vrec` source | New home | Change |
|---|---|---|
| `numbers.py` `numbers()`, `same()`, Kannada tables | `fieldvoice_core/quantities.py` (`parse_numbers`, `same`) | Copy verbatim and freeze its behaviour with characterisation tests (docstring examples, `ಹನ್ನೆರಡು ನೂರ ಐವತ್ತು`→1250, `ಎರಡೂವರೆ ಲಕ್ಷ`→250000). **Fix** the "two and a half lakh" → `[2, 50000]` bug: treat `and a half` / `and half` after a unit or tens as +0.5 on `current` before the scale, so the result is 250000. Add `parse_quantities(text) -> list[Quantity(value, unit, hedge, span)]` with distance units (m, km, ft, feet, yd, mi, miles, "a block", poles, Kannada ಮೀಟರ್/ಕಿಲೋಮೀಟರ್/ಮೈಲಿ) and hedges (about, roughly, ಸುಮಾರು) |
| `understand.check_amount()` | `fieldvoice_core/grounding.py` | Generalise to `ground_number(value: float \| tuple, evidence: Evidence, segments, window=1) -> Check` (same ±1 neighbouring-turn search, same "a range needs both ends" rule) and `ground_span(text, segment, min_ratio=90) -> SpanCheck` (rapidfuzz partial ratio). Return a typed result `{ok, where, heard}` instead of a string. `validate` calls one per slot |
| `understand.LLM.chat` (retry on broken JSON, `response_format=json_schema`) | `fieldvoice_llm/client.py` | Plain OpenAI-compatible httpx client. **Remove** the `lms` subprocess control and `reasoning_effort` (02 §3.2). Keep the "halve the batch on bad JSON" idea for translation. Prompts become files in `fieldvoice_llm/prompts/*.md` with their sha256 stored as `prompt_hash` |
| `asr.py` `louder`, `looping`, `copies_prompt`, `stock_phrase`, `PROMPT`, `STOCK`, `MIN_SECONDS` | `fieldvoice_asr/postprocess.py` | Pure functions copied verbatim. `PROMPT` becomes the per-org `AsrHints.initial_prompt` default |
| `asr.transcribe()` control flow (English first pass → `kn` forced with a temperature ladder × prompt/no-prompt; drop loops and prompt copies) | `fieldvoice_asr/strategy.py` `class RetryLadder` used by all Whisper-family engines | Engine-agnostic. It calls `engine.decode(audio, language, temperature, prompt)`. Adds `word_timestamps=True` (faster-whisper `transcribe(..., word_timestamps=True, vad_filter=True)`; 06 §2.1). Runs **per VAD segment** so a loop in one segment doesn't discard the whole session. Model name comes from config, not a constant. No `HF_HUB_OFFLINE` set at import |
| `audio.load` / `save_wav` | `fieldvoice_audio/io.py` | Keep. Add a FLAC chunk concatenator that uses manifest offsets (gaps filled with silence and recorded) |
| `pipeline._speech_regions`, `_cut` | `fieldvoice_audio/segment.py` | Extract as pure functions over arrays. Diarization becomes optional, because one wearer is the common case |
| `speakers.SpeakerRegistry` | `fieldvoice_audio/wearer.py` | Wearer verification only (07 §2): `verify(embedding, user_id) -> score`, stored in `app.wearer_voiceprint` with consent. **Named voiceprints of others are dropped** (BIPA/CUBI) |
| `gpsmap.write_kml/gpx/geojson/html` | `fieldvoice_geo/export.py` (`KmlExporter`, `GpxExporter`, `GeoJsonExporter`, `HtmlMapExporter`) | Inputs change from `points: list[dict]` and `marks: list[dict]` to typed `Track(points: list[Fix])` and `FieldReport`. Pins become report MAP points, plus hpd95 polygons as KML `Polygon` / GeoJSON features. Keep `html.escape` everywhere. The HTML map switches to MapLibre and our PMTiles (no unpkg or OSM tile server; 02 §3.2). Golden-file tests from the current output first, then the refactor |
| `gpsmap.read_points`, `wav_info`, `localtime.py`, `drive.py`, `transcribe.py`, `receiver.py` | `legacy/vrec` (frozen) + `legacy/importer` | The receiver's guarantees (durable ack, idempotent name, constant-time token compare, resume after crash) are re-implemented in S2 and the `pipeline_step` ledger |

---

## 7. Deployment

### 7.1 Repository bits

```
deploy/
  compose.yaml            # dev + pilot (profiles: gpu, obs)
  compose.pilot.yaml      # overrides: no start-dev, digests, backups, restart policies
  db.Dockerfile           # postgis + pgvector
  server.Dockerfile       # api + cpu worker image (uv, python 3.12)
  server-gpu.Dockerfile   # + CUDA runtime, faster-whisper, bge-m3, deepfilternet
  Caddyfile
  garage.toml
  keycloak/realm-fieldvoice.json   # realm, clients (android: public+PKCE; dashboard: public+PKCE; api: bearer-only), roles, organization scope mapper with "Add organization id" on
  secrets/                # gitignored; files mounted as Docker secrets
```

`db.Dockerfile`:

```dockerfile
FROM postgis/postgis:18-3.7
# the official postgres image already has the PGDG apt repo configured
RUN apt-get update \
 && apt-get install -y --no-install-recommends postgresql-18-pgvector=0.8.7-\* \
 && rm -rf /var/lib/apt/lists/*
```

(Check the exact Debian package version string when building. The pgvector README documents `apt install postgresql-<major>-pgvector` [V].)

### 7.2 `deploy/compose.yaml`

```yaml
name: fieldvoice

x-server: &server
  image: fieldvoice/server:${FV_VERSION:-dev}
  build: { context: .., dockerfile: deploy/server.Dockerfile }
  env_file: [ .env ]                       # non-secret settings only
  secrets: [ db_app_password, s3_secret_key, oidc_audience, fcm_service_account ]
  restart: unless-stopped
  depends_on:
    db:      { condition: service_healthy }
    migrate: { condition: service_completed_successfully }
    s3:      { condition: service_started }

services:
  db:
    build: { context: ., dockerfile: db.Dockerfile }
    image: fieldvoice/db:18-3.7-pgv0.8.7
    environment:
      POSTGRES_PASSWORD_FILE: /run/secrets/db_superuser_password
    secrets: [ db_superuser_password ]
    command: [ "postgres",
               "-c", "shared_preload_libraries=pg_stat_statements",
               "-c", "max_connections=200",
               "-c", "shared_buffers=2GB",
               "-c", "maintenance_work_mem=1GB",       # HNSW builds; keep shm >= this [V]
               "-c", "wal_level=replica", "-c", "archive_mode=off" ]
    shm_size: 1g
    volumes: [ "pg:/var/lib/postgresql/data", "./initdb:/docker-entrypoint-initdb.d:ro" ]  # roles + DBs (§3.1)
    healthcheck: { test: ["CMD-SHELL", "pg_isready -U postgres"], interval: 5s, retries: 20 }

  migrate:
    <<: *server
    restart: "no"
    depends_on: { db: { condition: service_healthy } }
    secrets: [ db_migrate_password ]
    command: [ "sh", "-c", "alembic upgrade head && fieldvoice-admin seed-dev-if-empty" ]

  s3:
    image: dxflrs/garage:v2.6.0
    volumes: [ "./garage.toml:/etc/garage.toml:ro", "garage-meta:/var/lib/garage/meta", "garage-data:/var/lib/garage/data" ]
    # buckets fv-audio, fv-docs, fv-exports + an api key are created by `fieldvoice-admin s3-init` (garage CLI)

  idp:
    image: quay.io/keycloak/keycloak:26.8.2
    command: [ "start-dev", "--import-realm", "--http-relative-path=/auth" ]   # pilot: `start --optimized` + TLS via Caddy, hostname set
    environment:
      KC_DB: postgres
      KC_DB_URL: jdbc:postgresql://db:5432/keycloak
      KC_DB_USERNAME: keycloak
      KC_DB_PASSWORD_FILE: /run/secrets/kc_db_password    # [decide] if unsupported, use an entrypoint shim
      KC_BOOTSTRAP_ADMIN_USERNAME: admin
      KC_BOOTSTRAP_ADMIN_PASSWORD_FILE: /run/secrets/kc_admin_password
      KC_PROXY_HEADERS: xforwarded
    secrets: [ kc_db_password, kc_admin_password ]
    volumes: [ "./keycloak:/opt/keycloak/data/import:ro" ]
    depends_on: { db: { condition: service_healthy } }

  api:
    <<: *server
    command: [ "uvicorn", "fieldvoice_api.main:app", "--host", "0.0.0.0", "--port", "8000",
               "--workers", "2", "--proxy-headers", "--forwarded-allow-ips", "*" ]
    expose: [ "8000", "9464" ]               # 9464 = Prometheus metrics, internal only

  worker-cpu:
    <<: *server
    command: [ "procrastinate", "--app=fieldvoice_api.jobs.app.app", "worker",
               "--concurrency=4", "--delete-jobs=successful",
               "ingest", "pipeline", "notify", "media", "maint" ]   # CLI flag names: check `procrastinate worker --help` for 3.12

  worker-gpu:
    profiles: [ gpu ]
    <<: *server
    image: fieldvoice/server-gpu:${FV_VERSION:-dev}
    build: { context: .., dockerfile: deploy/server-gpu.Dockerfile }
    command: [ "procrastinate", "--app=fieldvoice_api.jobs.app.app", "worker",
               "--concurrency=1", "asr", "embed" ]
    deploy: { resources: { reservations: { devices: [ { driver: nvidia, count: 1, capabilities: [gpu] } ] } } }
    volumes: [ "models:/models" ]

  worker-llm:
    <<: *server
    command: [ "procrastinate", "--app=fieldvoice_api.jobs.app.app", "worker", "--concurrency=8", "llm" ]

  llm:
    profiles: [ gpu ]
    image: vllm/vllm-openai:v0.34.0
    command: [ "--model", "${FV_LLM_MODEL}", "--max-model-len", "16384",
               "--gpu-memory-utilization", "0.55", "--served-model-name", "extractor" ]   # shares the GPU with ASR [measure]
    deploy: { resources: { reservations: { devices: [ { driver: nvidia, count: 1, capabilities: [gpu] } ] } } }
    volumes: [ "models:/root/.cache/huggingface" ]

  dashboard:
    build: { context: ../services/dashboard }
    image: fieldvoice/dashboard:${FV_VERSION:-dev}

  tiles:
    image: protomaps/go-pmtiles:v1.31.2
    command: [ "serve", "/data", "--port", "8080", "--public-url", "https://${FV_HOST}/tiles" ]
    volumes: [ "./tiles:/data:ro" ]

  caddy:
    image: caddy:2.11.9
    ports: [ "80:80", "443:443" ]
    volumes: [ "./Caddyfile:/etc/caddy/Caddyfile:ro", "caddy-data:/data" ]
    depends_on: [ api, idp, dashboard, tiles ]

  otel:
    profiles: [ obs ]
    image: grafana/otel-lgtm:0.41.1          # dev only: collector + Prometheus + Loki + Tempo + Grafana
    ports: [ "3000:3000" ]

secrets:
  db_superuser_password: { file: ./secrets/db_superuser_password }
  db_migrate_password:   { file: ./secrets/db_migrate_password }
  db_app_password:       { file: ./secrets/db_app_password }
  s3_secret_key:         { file: ./secrets/s3_secret_key }
  oidc_audience:         { file: ./secrets/oidc_audience }
  fcm_service_account:   { file: ./secrets/fcm_service_account.json }
  kc_db_password:        { file: ./secrets/kc_db_password }
  kc_admin_password:     { file: ./secrets/kc_admin_password }

volumes: { pg: {}, garage-meta: {}, garage-data: {}, caddy-data: {}, models: {} }
```

`Caddyfile` (sketch):

```
{$FV_HOST} {
  encode zstd gzip
  handle_path /tiles/* { reverse_proxy tiles:8080 }
  handle /auth/*       { reverse_proxy idp:8080 }
  handle /api/v1/stream {
    reverse_proxy api:8000 { flush_interval -1 }    # SSE: no buffering
  }
  handle /api/*        { reverse_proxy api:8000 }
  handle               { reverse_proxy dashboard:80 }
  request_body /api/v1/sessions/* { max_size 9MB }
}
```

**Mac development.** Docker on macOS has no GPU. Run `worker-gpu` natively (`uv run procrastinate … worker asr embed`) with the `mlx-whisper` engine extra. Point `engine_config[llm]` at LM Studio (`http://host.docker.internal:1234/v1`). Start compose without the `gpu` profile.

### 7.3 Pilot single box

Two variants, one compose file plus `compose.pilot.yaml`:

| | GPU VM (e.g. 1× L4 24 GB, 16 vCPU, 64 GB RAM, 1 TB SSD) | Mac Studio on site (existing Kannada users) |
|---|---|---|
| ASR | faster-whisper large-v3 int8_float16 in `worker-gpu` | `mlx-whisper` native, launchd-managed (`fieldvoice-worker-gpu.plist`) |
| LLM | vLLM v0.34.0, 8–14B instruct, quantised to fit beside ASR [measure] | LM Studio or a native `vllm-metal`/llama.cpp server [decide] |
| Everything else | compose | compose (Docker Desktop or OrbStack) |

Pilot overrides:
- Images pinned by digest.
- `idp` runs `start --optimized` behind Caddy, with `KC_HOSTNAME` set.
- `restart: always`.
- Log rotation via the `local` driver.
- A `backup` service (the server image with `pg_dump`) runs nightly. It does `pg_dump -Fc` as `fv_backup`, encrypts (SEC H12), uploads to an off-box bucket, and keeps 14 dailies and 8 weeklies.
- Garage bucket replication or `rclone sync` to an off-site bucket nightly.
- **Monthly restore drill** into a scratch compose project. Its success is an SLO (§8).
- Point-in-time recovery (pgBackRest + WAL archive) is Phase 3.

### 7.4 Configuration and secrets

- **Process settings.** `pydantic-settings` `Settings` with the `FV_` env prefix and `secrets_dir="/run/secrets"`, so each Docker secret file maps to a field (`db_app_password`, …). `.env` holds only non-secret values (host, bucket names, feature flags). Secrets never go in env vars, image layers or git. Production secret storage (Vault/KMS, rotation) is **SEC H12**.
- **Per-org settings** live in the DB (`engine_config`, `report_type_config`, `retention_policy`, `org.settings`). Changes are audited and versioned (`If-Match`). Vendor API keys are referenced by `secret_ref` (a name), never stored in a row.
- **Startup checks.** The API refuses to start if it connects as a role with `rolsuper`, `rolbypassrls`, or ownership of any `app.*` table. A query on `pg_roles`/`pg_class` makes this a hard boot-time assert.
- **Feature flags**: `FV_ENABLE_QA`, `FV_ENABLE_HOSTED_ENGINES`, `FV_ENABLE_MVT`.

---

## 8. Observability and SLOs

**Instrumentation.**
- OpenTelemetry SDK in api and workers, with OTLP to the collector.
- Traces: FastAPI auto-instrumentation plus psycopg instrumentation. A Procrastinate `task_middleware` opens a span per job [V: `task_middleware` exists on `App.task` and the worker], linked to the request that deferred it through a `traceparent` stored in the job args.
- `session_id` and `org_id` are span attributes, never metric labels (cardinality).
- Structured JSON logs with `request_id`, `trace_id`, `org_id`, `session_id`. No transcript text or coordinates at INFO (SEC H13).

**Metrics** (Prometheus names):

| Metric | Type | Labels |
|---|---|---|
| `fv_http_request_duration_seconds` | histogram | route, method, status |
| `fv_chunk_upload_total` | counter | result (`stored`, `duplicate`, `digest_mismatch`, `too_large`) |
| `fv_session_e2e_seconds` (finalize → report committed) | histogram | outcome, urgent |
| `fv_speech_end_to_report_seconds` (phone end-of-speech UTC → report; uses `clock_fit`) | histogram | urgent |
| `fv_urgent_visible_seconds` (session PUT → `report.urgent` outbox) | histogram | — |
| `fv_job_duration_seconds` | histogram | task, status |
| `fv_job_queue_lag_seconds` (now − oldest `todo` scheduled_at) | gauge, polled every 15 s | queue, priority_band |
| `fv_job_failures_total` | counter | task, final (bool) |
| `fv_asr_rtf` | histogram | engine |
| `fv_asr_loop_retries_total` | counter | engine |
| `fv_extraction_validation_dropped_total` | counter | report_type, reason |
| `fv_extraction_reask_total` | counter | report_type |
| `fv_geo_verdict_total` | counter | verdict, report_type |
| `fv_geo_r95_metres` | histogram | report_type |
| `fv_review_outcome_total` | counter | action (confirm, cancel, location_wrong, auto) |
| `fv_correction_pin_distance_metres` (user override vs MAP) | histogram | report_type |
| `fv_qa_outcome_total` | counter | answered, refused |
| `fv_sse_clients` | gauge | — |
| `fv_outbox_lag_seconds` | histogram | — |
| `fv_audit_chain_ok` | gauge (0/1) | — |
| `fv_backup_age_seconds` | gauge | — |

**SLOs (pilot targets; tune after 4 weeks of data).**

| SLO | Target | Window | Notes |
|---|---|---|---|
| Urgent visible on dashboard (session PUT → SSE delivered) | p95 ≤ **10 s** | 7 d | 07 principle 6 |
| Draft report ready (end of speech → result available), audio ≤ 60 s, phone online | p50 ≤ 30 s, p95 ≤ **60 s** | 7 d | 07 §7 says "under 60 s" |
| Chunk PUT server success (excluding 4xx caused by the client) | ≥ 99.9 % | 30 d | — |
| No lost sessions: every finalized session reaches `processed` or `failed` within 15 min | 100 % (any miss is an incident) | 30 d | Checked by a reconciler query |
| API availability (`/readyz` + synthetic upload) | ≥ 99.5 % | 30 d | Single box |
| SSE delivery (outbox commit → client) | p95 ≤ 2 s | 7 d | — |
| Q&A answer or refusal | p95 ≤ 15 s | 7 d | — |
| Audit chain verifies | 100 % nightly | — | `fv_audit_chain_ok` |
| Backup age | < 26 h; restore drill monthly | — | — |

**Alerts.**
- *Page:* urgent SLO burn, `asr` queue lag > 120 s with an urgent job waiting, any final failure of an urgent session, audit chain broken, DB down, backup age > 26 h.
- *Ticket:* p95 draft > 60 s for 1 h, validation drop rate > 20 % for a report type, verdict `unresolved` > 30 %, refusal rate shift > 2×.

Quality dashboards (07 §7): ASR numeric accuracy from `fix_words` revisions on number spans, extraction precision from `set_field` revisions, median and p90 pin error from `user_override` distances, all per engine version.

---

## 9. Testing

| Layer | What | Tooling | Gate |
|---|---|---|---|
| **Unit (pure)** | `quantities` (vrec characterisation cases + new units + the lakh fix), `grounding`, `postprocess` (`louder` RMS, `looping` on gzip-ratio fixtures, `copies_prompt`, `stock_phrase`), `timeline` (clock fit, interpolation, gaps), `segment._cut`, geo fields (`annulus`, `sector`, `along_track`, `fuse`, HPD polygonisation), state-machine transition tables, exporters (golden files from current `gpsmap` output) | pytest, `hypothesis` for `parse_numbers` round-trips (int → English words → int) and timeline monotonicity | every PR |
| **Task tests** | Each stage with fakes for `AsrEngine`, `LlmClient` (recorded responses keyed by prompt hash; 05 §4.4) and `ObjectStore`. Idempotency: run each task twice and assert outputs once and the next job deferred once. Retry: inject an exception and check `pipeline_step.attempts`. Last-attempt path sets `failed_stage` | Procrastinate `testing.InMemoryConnector` + `app.replace_connector()` + `app.run_worker(wait=False)` [V] for flow tests. A real Postgres (testcontainers or the compose `db`) for SQL-heavy tasks | every PR |
| **Golden evals** | `evals/asr` (testset WER, CER, numeric-entity accuracy), `evals/extract` (slot F1), `evals/geo` (MAP error m, HPD95 coverage, verdict accuracy; 05 §4.4 YAML format), `evals/rag` (citation precision, refusal recall) | `eval-geo-resolver` skill harness. Frozen OSM fixtures, no network | geo + extract on PRs touching `fieldvoice-geo/llm/packs` (fail if the baseline gets worse beyond tolerance). ASR and RAG nightly |
| **API contract** | (1) Generated `openapi.json` from FastAPI must match the committed `schemas/openapi.yaml` semantically. (2) `oasdiff breaking` against `main` fails on breaking changes without a version bump. (3) **Schemathesis** property-based run against the compose stack with seeded tokens: status codes, response schema conformance, no 5xx. (4) Hand-written scenario tests for the upload protocol: duplicate PUT → 200, same seq with different bytes → 409, bad digest → 422, finalize incomplete → 202 + missing, out-of-order chunks, resume after a "crash" (kill the API between object write and commit → retry → 201 and exactly one row), urgent fast path visible before ASR | pytest + httpx, schemathesis, oasdiff | every PR (Schemathesis nightly at full depth) |
| **RLS isolation** | §9.1 | pytest against real Postgres 18 | every PR, **blocking** |
| **Kotlin client** | The Android client is generated from the same `openapi.yaml` and runs the upload scenarios against a mock server | (Android side) | — |
| **Load** | 100 simulated phones uploading 1-min sessions every 10 min plus 5 urgent per hour: checks the SLOs on pilot hardware | k6 or locust | before the pilot |
| **Chaos/ops** | Kill a worker mid-job (stalled-job retry), restart Postgres (reconnect), fill the disk to 95 % (alerts), restore drill | scripted | monthly |

### 9.1 RLS tests that prove cross-tenant isolation

They are driven by the system catalog, so a new table is covered automatically:

```python
TENANT_TABLES_SQL = """
SELECT c.oid::regclass::text, c.relrowsecurity, c.relforcerowsecurity
FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
JOIN pg_attribute a ON a.attrelid = c.oid AND a.attname = 'org_id' AND NOT a.attisdropped
WHERE n.nspname = 'app' AND c.relkind IN ('r','p')"""

def test_every_tenant_table_has_forced_rls(owner_conn):
    for name, rls, force in owner_conn.execute(TENANT_TABLES_SQL):
        assert rls and force, name
        pol = owner_conn.execute("SELECT count(*) FROM pg_policies WHERE schemaname='app' "
                                 "AND tablename=%s AND policyname='tenant_isolation'", (name.split('.')[1],)).scalar()
        assert pol == 1, name

def test_app_role_cannot_bypass(owner_conn):
    r = owner_conn.execute("SELECT rolsuper, rolbypassrls FROM pg_roles WHERE rolname='fv_app'").one()
    assert r == (False, False)
    owned = owner_conn.execute("SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace "
                               "WHERE n.nspname='app' AND pg_get_userbyid(c.relowner)='fv_app'").scalar()
    assert owned == 0

@pytest.mark.parametrize("table", tenant_tables())          # fixture seeds ≥1 row per table for orgs A and B
def test_cross_tenant_read_is_empty(app_conn, seeded, table):
    with tx(app_conn, org=seeded.A):
        rows = app_conn.execute(f"SELECT org_id FROM {table}").all()
        assert rows and all(r.org_id == seeded.A for r in rows)

@pytest.mark.parametrize("table", tenant_tables())
def test_no_context_sees_nothing(app_conn, table):
    with app_conn.transaction():                              # no set_config at all
        assert app_conn.execute(f"SELECT count(*) FROM {table}").scalar() == 0

@pytest.mark.parametrize("table", tenant_tables(insertable=True))
def test_cannot_write_into_other_org(app_conn, seeded, table):
    with pytest.raises(psycopg.errors.InsufficientPrivilege):   # "new row violates row-level security policy"
        with tx(app_conn, org=seeded.A):
            insert_minimal_row(app_conn, table, org_id=seeded.B)

@pytest.mark.parametrize("table", tenant_tables())
def test_cannot_update_or_delete_other_org(app_conn, seeded, table):
    with tx(app_conn, org=seeded.A):
        assert app_conn.execute(f"UPDATE {table} SET org_id=org_id WHERE org_id=%s", (seeded.B,)).rowcount == 0
        if deletable(table):
            assert app_conn.execute(f"DELETE FROM {table} WHERE org_id=%s", (seeded.B,)).rowcount == 0

def test_cannot_move_row_to_other_org(app_conn, seeded):
    with pytest.raises(psycopg.errors.InsufficientPrivilege):   # WITH CHECK on UPDATE
        with tx(app_conn, org=seeded.A):
            app_conn.execute("UPDATE app.report SET org_id=%s WHERE org_id=%s", (seeded.B, seeded.A))

def test_context_does_not_leak_across_pooled_transactions(pool, seeded):
    with pool.connection() as c:
        with tx(c, org=seeded.A): pass
        with c.transaction():
            assert c.execute("SELECT app.current_org()").scalar() is None

def test_session_id_collision_does_not_reveal_other_org(api, seeded):
    # org B device PUTs a session with org A's ULID → 201 (separate key space), never 409
    ...

def test_api_returns_404_for_foreign_ids(api, seeded):          # every GET/POST path with an id param
    for path in id_paths_from_openapi():
        r = api.as_user(seeded.A_supervisor).request(path.method, path.fill(seeded.B_ids))
        assert r.status_code == 404

def test_audit_chain_detects_tamper(owner_conn, seeded): ...    # owner disables trigger in tx, edits details → verify() fails at that seq
def test_field_worker_restrictive_policy(app_conn, seeded): ... # FW A1 cannot see FW A2's sessions/reports/outbox
def test_sse_replay_is_tenant_scoped(api, seeded): ...           # Last-Event-ID from org B's seq range yields only org A events
```

`tenant_tables()` comes from the same catalog query. The seed fixture fails if a tenant table has no seeding recipe, so a forgotten new table breaks the build instead of going untested.

---

## 10. Implementation order (server, maps to 07 §8)

1. **Phase 1, week 2:** §3.1–3.5 migrations, the RLS tests (§9.1), `tenant_tx`, the startup role assert.
2. **Week 2–3:** S1–S7 + D1/D4, the chunk protocol scenario tests, `assemble` + `align` with a stub ASR, `device_trail` partitions.
3. **Week 3–4:** `fieldvoice-core` (`quantities`, `grounding`, `timeline`), the `vrec` characterisation tests, `fieldvoice-asr` with mlx + faster-whisper and word timestamps.
4. **Phase 2:** triage/extract/validate/geo/report/notify, R1–R7, SSE, urgent fast path, outbox, FCM.
5. **Phase 3:** protocols + Q&A, OSM extract, exports, admin, retention, audit anchor, MVT, load test, restore drill.

---

## 11. Security hooks (owned by SEC; referenced, not designed here)

| # | Hook | Where it plugs in | This model provides |
|---|---|---|---|
| H1 | Token validation: JWKS caching and rotation, `aud`/`iss`, clock skew, revocation and session length | FastAPI auth dependency (§2.1) | `TenantCtx` built from claims. `organization` claim → `org.kc_org_id` lookup |
| H2 | Keycloak realm hardening: PKCE, refresh token rotation, MFA for supervisor/admin, brute force | `deploy/keycloak/realm-*.json` | Client and role list (§7.1) |
| H3 | Device binding: key attestation / Play Integrity, proof-of-possession or request signing, revocation | D1, S1–S6 | `device.public_key`, `attestation`, `revoked_at`. `device_not_owned` / `device_revoked` errors |
| H4 | Upload hardening: size/rate limits, codec allow-list, decompression bombs, ffmpeg sandboxing | S2/S4, `assemble` | 8 MiB cap, digest checks, 415 for unknown codecs. Decode runs only in workers |
| H5 | Object storage: bucket policies, per-tenant SSE-KMS keys, presigned URL TTL and scope | S11, X2, `ObjectStore` | Key layout `org/{org}/…`. All reads through `presign_get(ttl)` |
| H6 | Tenant isolation beyond RLS: PgBouncer config, the backup role, admin and maintenance access | §3.1, §3.4 | Roles, FORCE RLS, catalog-driven tests |
| H7 | Push privacy: FCM payload minimisation | `notify` | Payload is `{type, session_id}` only |
| H8 | LLM safety: transcript as untrusted data (prompt injection), output schema enforcement, hosted-model data flow | `fieldvoice-llm`, `validate` | JSON-schema decoding, grounding, no coordinates in schema |
| H9 | Audit tamper evidence: WORM anchor, signing keys, the privileged retention runbook | §3.5, `audit_anchor` | Hash chain + verify endpoint |
| H10 | Retention, legal hold, crypto-shredding, DSAR/erasure | §4.9, M2/M3 | Policy tables + job |
| H11 | Hosted processors (Saaras, hosted LLM): consent, DPA, region | `engine_config.hosted`, `consent_record` | Flag + consent kinds |
| H12 | Secrets management, rotation, backup encryption | §7.4, backup service | `secret_ref` indirection, Docker secrets files |
| H13 | PII in logs, traces and the dashboard; PII redaction (Presidio / local LLM) | logging config, `report` stage, R1/R3 | No-PII-at-INFO rule; redaction runs as a `report` step [decide with SEC] |
| H14 | Webhook and export egress: SSRF guard, HMAC signing | M8, `webhook_deliver`, `export` | `secret_ref` per webhook |
| H15 | Protocol document parsing sandbox (docling on untrusted PDF/DOCX) | `ingest_protocol` | Runs only in a worker, with a timeout |
| H16 | Biometric data (wearer voiceprint) | `wearer_voiceprint`, `consent_record` | Opt-in only. No bystander prints |
| H17 | TLS, HSTS, CORS for the dashboard, security headers | Caddyfile | Routes |

---

## 12. Sources (checked 2026-12-10)

- Procrastinate — retries (`retry`, `RetryStrategy(max_attempts, wait, linear_wait, exponential_wait, retry_exceptions)`, `get_retry_decision`): https://procrastinate.readthedocs.io/en/stable/howto/advanced/retry.html
- Procrastinate — queueing locks, `AlreadyEnqueued`: https://procrastinate.readthedocs.io/en/stable/howto/advanced/queueing_locks.html
- Procrastinate — periodic tasks (`@app.periodic(cron=…, periodic_id=…)`, `timestamp`, UTC default): https://procrastinate.readthedocs.io/en/stable/howto/advanced/cron.html
- Procrastinate — cancellation/abort (`cancel_job_by_id`, `abort=True`, `should_abort`, async `CancelledError`): https://procrastinate.readthedocs.io/en/stable/howto/advanced/cancellation.html
- Procrastinate — stalled jobs (heartbeat 10 s, `get_stalled_jobs`, `retry_job`): https://procrastinate.readthedocs.io/en/stable/howto/production/retry_stalled_jobs.html
- Procrastinate — API reference (task params incl. `lock`, `queueing_lock`, `priority`, `task_middleware`; job statuses; worker params incl. `delete_jobs`, `concurrency`; `configure(connection=…)` for transactional defer): https://procrastinate.readthedocs.io/en/stable/reference.html
- Procrastinate — testing (`testing.InMemoryConnector`, `replace_connector`, `run_worker(wait=False)`): https://procrastinate.readthedocs.io/en/stable/howto/production/testing.html
- Procrastinate 3.12.0 on PyPI: https://pypi.org/project/procrastinate/
- FastAPI SSE (`fastapi.sse.EventSourceResponse`, ≥ 0.135.0, 15 s ping, `Last-Event-ID` handled by the app): https://fastapi.tiangolo.com/tutorial/server-sent-events/
- FastAPI on PyPI (0.166.0, 2026-12-09): https://pypi.org/project/fastapi/
- PostgreSQL row security (bypass rules, FORCE, default deny, USING/WITH CHECK, restrictive policies, covert channels via unique/FK checks): https://www.postgresql.org/docs/current/ddl-rowsecurity.html
- PostgreSQL versioning (19.0 on 2026-11-19; 18.7 current): https://www.postgresql.org/support/versioning/
- PostgreSQL 18 `uuidv7()`: https://www.postgresql.org/docs/18/functions-uuid.html
- pgvector README (HNSW syntax, `m`=16 / `ef_construction`=64, `ef_search`=40, iterative scans, filtering advice, apt package, `maintenance_work_mem` and `shm-size`): https://github.com/pgvector/pgvector
- pgvector CHANGELOG (1.0.0 on 2026-12-08; 0.8.7 on 2026-10-01): https://github.com/pgvector/pgvector/blob/master/CHANGELOG.md
- PostGIS `ST_DWithin` (geography in metres, index use): https://postgis.net/docs/ST_DWithin.html
- PostGIS `ST_AsMVT` / `ST_AsMVTGeom` / `ST_TileEnvelope`: https://postgis.net/docs/ST_AsMVT.html
- PostGIS news (3.7.0 on 2026-10-30): https://postgis.net/news/
- postgis/postgis image tags: https://hub.docker.com/r/postgis/postgis/tags
- Keycloak organisation claims (`organization` scope, *Organization Membership* mapper, *Add organization id*, `organization:<alias>` / `organization:*`): https://www.keycloak.org/docs/latest/server_admin/index.html#_mapping_organization_claims_
- Keycloak 26.8.2 release: https://github.com/keycloak/keycloak/releases ; image https://quay.io/repository/keycloak/keycloak
- RFC 9530 Digest Fields (`Repr-Digest`, `Content-Digest`): https://www.rfc-editor.org/rfc/rfc9530.html
- RFC 9457 Problem Details: https://www.rfc-editor.org/rfc/rfc9457.html
- Image tags: https://hub.docker.com/r/dxflrs/garage/tags , https://github.com/caddyserver/caddy/releases , https://hub.docker.com/r/vllm/vllm-openai/tags , https://hub.docker.com/r/protomaps/go-pmtiles/tags , https://hub.docker.com/r/grafana/otel-lgtm/tags

### Not verified here (check during implementation)

- Procrastinate CLI flag spellings for `--concurrency` / `--delete-jobs` in 3.12 (the Python `run_worker` parameters are verified).
- Garage v2.6.0 support for S3 conditional writes and `x-amz-checksum-sha256`. The design doesn't depend on either: we hash ourselves and dedupe in Postgres.
- Keycloak `*_FILE` env support for `KC_DB_PASSWORD`. Otherwise use an entrypoint shim that reads the secret file.
- Exact Debian package version string for `postgresql-18-pgvector` 0.8.7.
- GPU memory split between faster-whisper large-v3 and an 8–14B vLLM model on one 24 GB card [measure].
- Kannada full-text behaviour of the `'simple'` text-search config [measure on real protocol docs].
