# Birdseye core backend stack: application shape, database, queue, storage, real-time and sync

Research date: 2026-12-17. Scope: server core only (app structure, Postgres, jobs/workflows, object storage, real-time, offline sync, bursts, tenancy, language). About 18 searches and fetches. Most sources found are vendor docs or vendor blogs; independent benchmarks were scarce, and this is flagged throughout. **[UNVERIFIED]** marks claims taken only from search snippets or secondary sources.

## 1. Modular monolith vs microservices for a 2-person team

### Takeaway
The evidence favours a **modular monolith**: one deployable FastAPI codebase with enforced internal module boundaries (ingest, transcription pipeline, faults/work orders, assets/geo, notifications, exports/webhooks). Run it as two or three process roles from the same image (API, workers, perhaps a real-time fan-out process), not as separate services. The best-known reversals and successes point the same way, and a 2-person team cannot pay the operational cost of microservices.

### Cited Findings
- Segment moved from a monolith to 140+ microservices and back to a monolith. Their stated reason: "We lacked the proper tooling for testing and deploying the microservices when bulk updates were needed… our developer productivity quickly declined." Microservices also brought more operational overhead and problems with code reuse. — [Segment/Twilio "Goodbye Microservices"](https://segment.com/blog/goodbye-microservices); [InfoQ summary](https://www.infoq.com/news/2018/07/segment-microservices); [InfoQ QCon 2020 talk "To microservices and back again"](https://www.infoq.com/news/2020/04/microservices-back-again)
- Segment first adopted microservices to fix the monolith's poor fault isolation. Their conclusion was that effectiveness "is entirely dependent on the use case." — [InfoQ 2020](https://www.infoq.com/news/2020/04/microservices-back-again)
- Shopify, one of the largest Rails codebases (more than 1,000 developers over 10+ years), chose to "evolve Shopify into a modular monolith, meaning that we would keep all of the code in one codebase, but ensure that boundaries were defined and respected between different components." They later built Packwerk to enforce those boundaries. — [Shopify Engineering, "Deconstructing the Monolith" (2019)](https://shopify.engineering/deconstructing-monolith-designing-software-maximizes-developer-productivity); [InfoQ](https://www.infoq.com/news/2019/07/shopify-modular-monolith)
- Basecamp/37signals ("Majestic Monolith"): not fetched in this session, so no citation. See Gaps.

### Inferences
- Segment's original problem, fault isolation, also applies to Birdseye: a runaway STT/extraction job must not take down the API. The cheaper fix is **process-level isolation inside one codebase**: separate worker pools and queues per job class, run from the same image. Splitting into services is not needed for this.
- Customer-hosted deployment strengthens the case for a monolith. Every extra service is another thing a co-op's IT staff must run, upgrade and back up. One image with N roles plus Postgres plus S3 plus Keycloak is roughly the minimum.
- Python enforcement options for module boundaries (analogous to Packwerk): import-linter, or tach. These are known tools but were not researched here **[UNVERIFIED]**.
- Candidate split later: STT/LLM inference workers, which need GPUs, scale differently and may run on different hardware. Keep them behind a job interface (they pull work and write results) so they can move out of the process without an API redesign.

### Gaps
- No 2023–2026 measured case study of a 2–5 person team using microservices vs a monolith was found. Basecamp's "Majestic Monolith" and the Amazon Prime Video 2023 monitoring reversal were not fetched and are not cited.

## 2. Postgres as "the one database" (queue, pub/sub, search, geo, audit): limits; queue/workflow options

### Takeaway
Postgres can safely carry the jobs queue, geospatial data, audit trail and basic search at Birdseye's scale (thousands of devices, likely well under 1,000 jobs/s). There are two documented failure modes to design around:
1. **LISTEN/NOTIFY takes a global commit lock** that serialised all commits at Recall.ai under heavy concurrent writes.
2. **Queue-table churn**: dead tuples, index bloat, WAL volume and MultiXact contention, which bite at thousands of jobs/s or thousands of concurrent workers.

Keep Procrastinate or move to a durable-workflow library on Postgres (DBOS) for the multi-step pipeline. Temporal is overkill for two developers who also ship customer-hosted.

### Cited Findings — LISTEN/NOTIFY
- Recall.ai had three outages on March 19–22, 2025. Tens of thousands of concurrent writers plus one code path issuing `NOTIFY` inside transactions caused waits on `AccessExclusiveLock on object 0 of class 1262 of database 0` (one acquisition took 1,015.921 ms). CPU and I/O *dropped* during the incident, the sign of a global mutex. Root cause: a transaction that issued NOTIFY takes an instance-wide lock at COMMIT to keep notifications in commit order. They moved notification to the application layer in under a day. Published July 1, 2025. — [Recall.ai](https://recall.ai/blog/postgres-listen-notify-does-not-scale)
- The global lock is not described in the NOTIFY docs, and a doc fix was proposed on pgsql-docs. — [PostgreSQL mailing list](https://www.postgresql.org/message-id/175222328116.3157497.2260121997954044239@wrigleys.postgresql.org)
- **Conflict:** Recall.ai's post (updated) says "a commit in Postgres core eliminated this bottleneck." DBOS says the Postgres 19 patch "does not remove the global lock," and its mitigation is to buffer and batch NOTIFYs so the lock is taken only on flush. A DEV post says the PG19 patch removes the per-listener cost, but the commit lock behaved the same in the 19 RC as in 18.6. — [Recall.ai](https://recall.ai/blog/postgres-listen-notify-does-not-scale); [DBOS](https://dbos.dev/blog/postgres-listen-notify-scalability); [DEV](https://dev.to/desty2k/listennotify-performance-in-postgresql-3a82) **[the DEV and DBOS claims come from snippets; conflict unresolved]**
- PgDog wrote about scaling LISTEN/NOTIFY through a proxy. — [PgDog blog](https://pgdog.dev/blog/scaling-postgres-listen-notify) (not fetched)

### Cited Findings — Postgres as a job queue
- Microsoft (Azure Postgres team, April 2026) lists these consequences:
  - Dead tuples outpace autovacuum ("tens of thousands" in one pass). Tables grow to tens of GB while live data is a few MB.
  - The partial index on `status='pending'` bloats.
  - WAL volume "at thousands of jobs per second" can saturate the WAL writer and checkpoints.
  - FK checks create MultiXact SLRU contention (`LWLock:MultiXactMemberSLRU`) at high concurrency.
  - ProcArrayLock contention appears, and SKIP LOCKED still scans locked rows.
  - Plain SKIP LOCKED is "fine under about 100 concurrent workers"; problems typically appear with "thousands of concurrent workers."
  - Mitigations: aggressive autovacuum settings on queue tables, partition-and-drop, advisory locks, pgq-style batching. Redis can be used for dispatch only, or Kafka for massive scale.
  — [Microsoft Tech Community](https://techcommunity.microsoft.com/blog/adforpostgresql/potential-consequences-of-using-postgres-as-a-job-queue/4514332)
- DBOS (vendor) benchmarked Postgres-backed queues and found the bottleneck moves to WAL at scale. Its conclusion: "Postgres scales impressively well." — [DBOS "Postgres Queues Actually Scale"](https://dbos.dev/blog/making-postgres-queues-scale) **[vendor; snippet only]**
- Informal SKIP LOCKED figures range from about 12k to 35k jobs/s on one instance, with no methodology published. — search snippets only **[UNVERIFIED]**. No independent apples-to-apples benchmark of pgmq / PgQueuer / Procrastinate was found. A planned postgres.ai benchmark (PgQue vs PgQ vs PGMQ vs River vs Que vs pg-boss) has published issue descriptions but no results. — [GitLab postgres-ai #77](https://gitlab.com/postgres-ai/postgresql-consulting/tests-and-benchmarks/-/issues/77)
- Procrastinate supports retry strategies, task locks (run jobs sequentially and in order; queueing locks to stop jobs piling up), periodic tasks, priority, concurrency, sync and async code, and Django. The docs index does not mention built-in workflows or chaining. — [Procrastinate docs](https://procrastinate.readthedocs.io/en/stable/)
- pgmq: retry works by visibility-timeout redelivery, with no configurable backoff or max attempts. This comes from a competitor's (PgQue's) wiki. — [PgQue wiki](https://github.com/NikolayS/pgque/wiki) **[competitor claim]**

### Cited Findings — durable workflows
- DBOS Transact (Python) is a library inside the app. It checkpoints workflow state in Postgres, so "if your program ever fails, when it restarts all your workflows will automatically resume from the last completed step." It runs without its Conductor service, but Conductor is needed for coordinated recovery across multiple processes. — [DBOS docs, comparing Temporal](https://docs.dbos.dev/explanations/comparing-temporal); [DBOS vs Temporal](https://dbos.dev/compare/dbos-vs-temporal) **[vendor framing]**
- Self-hosted Temporal needs its own server cluster (Cassandra/MySQL/Postgres backing) or Temporal Cloud, and code must be restructured into workflows and activities. — [DBOS comparison](https://docs.dbos.dev/explanations/comparing-temporal) **[vendor framing; Temporal's own docs not consulted]**

### Inferences
- **Keep Postgres as the single source of truth and keep Procrastinate**, with these rules:
  1. Separate queues per class: `safety` (crew alerts, roadblock/flooding), `ingest` (assemble/verify chunks), `stt`, `extract`, `geo`, `notify`, `export`/`webhook`. Give each its own worker pool so a backlog in STT cannot starve alerts.
  2. Model the pipeline as idempotent steps keyed by `(upload_id, step)`, each enqueuing the next in the same transaction as its result write (transactional outbox). This gives durable, exactly-once-effect chaining without Temporal.
  3. Tune autovacuum per queue table and archive or delete finished jobs on a schedule.
- Re-evaluate DBOS only if the pipeline grows long-running branching logic (human-in-the-loop waits, timers such as ETR expiry). Timers can also be done with Procrastinate periodic tasks plus a `due_at` column.
- Expected Birdseye load: 5,000 devices reconnecting, each uploading for example 20 chunks of 30 s audio, gives 100k chunk jobs. Spread over 15 minutes that is about 110 jobs/s per pipeline step. This is well inside the "fine" range above. The real bottleneck will be STT compute, not the queue.
- **Avoid NOTIFY on hot write paths.** Procrastinate's worker uses LISTEN/NOTIFY to wake workers (known from its source; not confirmed on the docs page fetched here) **[UNVERIFIED]**. Check whether its notify trigger fires per job insert, and whether it can be turned off in favour of polling, before a storm-scale load test. For dashboard fan-out, do not use NOTIFY per row change. Publish batched events from the app (see §4).
- Search: Postgres full-text plus pg_trgm is likely enough for fault/asset search at 100k poles. PostGIS GiST indexes handle "crews within X km" queries. Neither was researched here.

### Gaps
- No public throughput numbers for Procrastinate or PgQueuer.
- Whether the PG19 change actually fixes the NOTIFY commit lock is unresolved (sources conflict).
- River is Go-only, so it was not considered for a Python stack. A Celery/Redis measured comparison was not found.

## 3. Offline-first sync for a native Android (Room/SQLCipher) field app

### Takeaway
Of the products, **PowerSync** is the only one with a maintained native Kotlin SDK, Room integration and a self-hostable server. However:
- its Room integration is beta and needs Room 3.0;
- its encryption uses SQLite3MultipleCiphers, not SQLCipher;
- its self-hosted Open Edition is FSL-licensed, not OSI open source.

ElectricSQL syncs reads only. Realm/Atlas Device Sync reached end of life in September 2025.

Given that Birdseye already has its own chunk/receipt protocol, the lower-risk choice is a **custom sync protocol**:
- client outbox of operations, each with a client-generated UUID (idempotency key);
- server inbox that deduplicates on that key;
- per-record `version` with If-Match for overwrites;
- delta pull by a per-org monotonic change cursor.

Use domain-specific merge (not general CRDTs) for HazardFlag conflicts: status changes become an append-only event log, and the server computes the current status.

### Cited Findings
- PowerSync Kotlin SDK supports SQLDelight and Room officially from v1.6.0. The Room integration is still "beta," and `integration-room` ≥1.14.1 requires Room 3.0. — [PowerSync Room docs](https://docs.powersync.com/client-sdks/orms/kotlin/room) **[snippet]**
- PowerSync Kotlin encryption comes from a November 2025 PR that adds `com.powersync:sqlite3multipleciphers`. Per the PR, SQLCipher "has a limited API that can't be used to implement our driver API." — [powersync-kotlin PR #288](https://github.com/powersync-ja/powersync-kotlin/pull/288); [PowerSync data encryption docs](https://docs.powersync.com/client-sdks/advanced/data-encryption)
- PowerSync Open Edition (self-hosted) is under the Functional Source License, converting to Apache 2.0 two years after each release. Its non-compete clause bars using it to offer a competing product. Client SDKs are Apache-2.0. The server reads Postgres via logical replication (`wal_level = logical`). Custom write checkpoints are listed only for Cloud Team/Enterprise and Enterprise Self-Hosted. — [PowerSync licensing](https://www.powersync.com/legal/overview); [Fair source post](https://www.powersync.com/blog/powersync-supports-fair-source); [Custom write checkpoints](https://docs.powersync.com/handling-writes/custom-write-checkpoints)
- PowerSync's write path: the client queues writes locally and the app's own backend API applies them to Postgres. PowerSync then syncs the result back. — [PowerSync docs](https://docs.powersync.com/intro/setup-guide) **[general architecture; snippet]**
- ElectricSQL "does not do write-path sync". Writes go through your own API. Reads sync as "Shapes" (where-clause plus column subsets over HTTP), which "production apps should request … through your backend API" for auth. The product has since been renamed "Postgres Sync". Its clients are primarily TypeScript; no native Kotlin client was found. — [Electric writes guide](https://electric-sql.com/docs/guides/writes); [Electric shapes](https://electric-sql.com/docs/guides/shapes)
- MongoDB Atlas Device Sync (Realm sync) was deprecated in September 2024, with end of life on **September 30, 2025**. MongoDB listed Ditto, PowerSync, ObjectBox, AWS AppSync and others as alternatives. The on-device Realm database continues as open source. — [MongoDB Device Sync deprecation](https://www.mongodb.com/docs/atlas/device-sdks/deprecation)
- Couchbase Lite / Sync Gateway: not researched in this session (see Gaps).

### Inferences
- **Recommended pattern** (fits Room/SQLCipher unchanged and the existing chunk protocol):
  1. **Client outbox → server inbox.** Each local mutation is an operation `{op_id (UUIDv7), entity, entity_id, base_version, payload, client_ts, device_id}`. The server inserts it into `inbox` with `UNIQUE(op_id)`; a duplicate returns the earlier result (idempotent replay). This mirrors the signed-receipt protocol already used for chunks.
  2. **Versioned records.** Each mutable row has `version bigint` (or xmin-independent revision). Overwrite operations use If-Match/`base_version`, and the server returns 409 with the current state when the version is stale.
  3. **Domain merge instead of last-writer-wins:**
     - HazardFlag status is an append-only `fault_events` log; the server derives current status by rule (for example, `verified` beats `remediated` beats `in_progress`; a later transition never silently reverts an earlier one).
     - Notes and photos are append-only, so they never conflict.
     - Scalar fields (severity, asset link) use field-level LWW with server timestamp and keep the losing value in the audit log.
     - Genuine conflicts go to a "needs review" queue on the dashboard.
     This gives CRDT-like convergence for the fields that matter without a CRDT library.
  4. **Delta pull.** A per-org `change_seq` (bigserial or a sequence assigned in the commit path) and a `GET /sync?since=<cursor>` that is paginated and scoped to the device's patrol zone and assignments. Tombstones are kept for deletes.
- PowerSync is worth a spike only if the team would rather not build pull-sync. Cost: moving from SQLCipher to SQLite3MultipleCiphers, Room 3.0, an extra FSL-licensed service in customer-hosted installs, and logical replication setup. Writes would still need the custom inbox/If-Match backend described above.

### Gaps
- Couchbase Lite/Sync Gateway licensing and Android fit were not researched.
- PowerSync's exact Open Edition GA date is unclear: older blog says Beta, the feature-status page says GA.
- Ditto was not researched.

## 4. Real-time to dashboards and phones: SSE vs WebSockets vs polling; FCM

### Takeaway
Use **SSE for dashboards** (one-way server→browser). It is plain HTTP, browsers reconnect automatically, and the `Last-Event-ID` header lets the server replay missed events. Phones should use **FCM data messages as a wake-up signal plus HTTPS delta pull**, not held-open sockets; this also suits offline and battery limits. Hundreds of dashboards is a small fan-out.

### Cited Findings
- SSE auto-reconnects, and clients send the last event ID on reconnect so the server can replay missed events. WebSockets do not auto-reconnect and have no built-in resume. The SSE `retry:` field sets the reconnect delay in ms. — [websocket.org SSE comparison](https://websocket.org/comparisons/sse/); [Ably](https://ably.com/blog/websockets-vs-http-streaming-vs-sse) **[snippets]**
- Under HTTP/1.1, browsers cap about 6 connections per origin, so use HTTP/2, where many SSE streams share one TCP connection. — [Smashing Magazine](https://smashingmagazine.com/2018/02/sse-websockets-data-flow-http2); [websocket.org](https://websocket.org/comparisons/sse/)
- Reconnect storms: instant reconnects "overwhelm infrastructure". Use exponential backoff with random jitter (for example, capped at 30 s). — [DEV post](https://dev.to/polliog/server-sent-events-beat-websockets-for-95-of-real-time-apps-heres-why-a4l) **[blog]**
- Rule of thumb: choose WebSocket only if the client sends data at the same rate it receives it. — [Railway guide](https://docs.railway.com/guides/sse-vs-websockets.md) **[snippet]**

### Inferences
- **Fan-out design:**
  - Domain events are written to an `events` table (the outbox) in the same transaction as the change.
  - One relay process tails it by `seq`, polling every 250–500 ms, or wakes on a single *batched* NOTIFY (no per-row NOTIFY, per §2). The relay pushes to in-memory per-org subscriber sets in the SSE process.
  - The SSE event `id` equals the outbox `seq`, so `Last-Event-ID` replay is a simple range query.
  - With several API replicas, each runs its own relay, so no Redis is needed.
- Async FastAPI/uvicorn can hold hundreds to low thousands of idle SSE connections per process (assumed from asyncio's design; not measured here **[UNVERIFIED]**). Proxy settings must disable buffering and use long read timeouts.
- **Crew alerts (roadblock/flooding):**
  - Compute the nearby crews with a PostGIS `ST_DWithin` on last-known positions.
  - Send FCM high-priority data messages, and record each delivery attempt.
  - On receipt, the phone pulls the alert by ID.
  - FCM delivery is best-effort, so the app's sync pull is the guaranteed backstop.
- Polling every 15–30 s is an acceptable fallback for customer-hosted installs behind proxies that break streaming.

### Gaps
- No measured connection-per-node numbers for FastAPI SSE were found.
- FCM quotas and rate limits (per-project send rate, collapse keys, high-priority throttling of apps that don't show notifications) were not researched in this session. They are needed before relying on FCM for safety alerts.

## 5. Self-hostable object storage with Object Lock / WORM

### Takeaway
**Garage, the current choice, has no versioning and no Object Lock**, so it cannot provide WORM evidence storage. **MinIO's community repository is archived** (April 25, 2026), with no binaries; it is not a viable base for new customer-hosted installs. For self-hosted WORM, use **SeaweedFS** (Apache-2.0, documents governance/compliance/legal hold), **Ceph RGW** (mature but heavy to operate), or the new **RustFS 1.0** (Apache-2.0, GA September 2026, WORM not yet verified). Hosted: AWS S3 Object Lock. Keep the app on the plain S3 API so the backend can be swapped. Also add app-level tamper evidence (hash chain, signed receipts), because customer-hosted admins control the storage anyway.

### Cited Findings
- **Garage:**
  - "Garage does not (yet) support object versioning." Bucket versioning: Missing.
  - Get/PutObjectLegalHold, Get/PutObjectRetention and Get/PutObjectLockConfiguration: all "❌ Missing."
  - Lifecycle supports only `AbortIncompleteMultipartUpload` and `Expiration`.
  - Multipart upload: fully implemented.
  — [Garage S3 compatibility](https://garagehq.deuxfleurs.fr/documentation/reference-manual/s3-compatibility/)
- **MinIO licence and distribution timeline:**
  - Licence is AGPLv3, and "All usage of MinIO in your application stack requires validation against AGPLv3 obligations" — [minio/minio README](https://github.com/minio/minio)
  - **Feb 26, 2025:** a commit removed the admin UI from the Community Edition console. Admin, policy and OIDC management moved to the `mc` CLI only. — [Blocks & Files, June 19, 2025](https://blocksandfiles.com/2025/06/19/minio-removes-management-features-from-basic-community-edition-object-storage-code/); [Cloudron forum](https://forum.cloudron.io/topic/13844/minio-removing-the-interface-for-community-edition/12)
  - **Late 2025:** the community edition became "distributed as source code only"; legacy binaries "will not receive updates." — [minio/minio README](https://github.com/minio/minio)
  - **Apr 25, 2026:** the repo was archived, with the notice "THIS REPOSITORY IS NO LONGER MAINTAINED" and a pointer to AIStor Free / AIStor Enterprise. — [minio/minio README](https://github.com/minio/minio)
  - The exact date of the source-only change is not in the README **[date UNVERIFIED]**.
  - MinIO's commercial AIStor still documents Object Lock. — [MinIO AIStor docs](https://docs.min.io/aistor/administration/object-locking-and-immutability/)
- **SeaweedFS** wiki:
  - Governance mode (bypassed with `s3:BypassGovernanceRetention`). Compliance mode: "Objects cannot be deleted or modified by any user, including the root user."
  - Legal hold. Requires versioning, and Object Lock must be enabled at bucket creation. Maximum retention 100 years.
  - Warns of version proliferation under high writes. Claims full AWS compatibility without published test evidence.
  — [SeaweedFS wiki: S3 Object Lock and Retention](https://github.com/seaweedfs/seaweedfs/wiki/S3-Object-Lock-and-Retention)
- **RustFS:** Apache-2.0, 1.0.0 GA reported on **September 16, 2026**. A March 2026 guide called it beta and "not positioned as production-ready." Object Lock support is claimed only in secondary sources. A docs page on WORM exists but was not read. — [Linuxiac](https://linuxiac.com/rustfs-1-0-s3-compatible-object-storage-reaches-ga/); [RustFS WORM docs](https://docs.rustfs.com/features/worm) **[Object Lock UNVERIFIED]**
- **AWS S3** Object Lock needs versioning and offers governance/compliance modes and legal holds. — [AWS S3 Object Lock docs](https://docs.aws.amazon.com/AmazonS3/latest/userguide/object-lock.html)
- **Ceph RGW** Object Lock: not fetched in this session (see Gaps).

### Inferences
- Plan: hosted = AWS S3 (or another cloud S3) with Object Lock compliance mode on the evidence bucket. Customer-hosted = SeaweedFS as default, with Ceph RGW for customers who already run Ceph. Drop Garage, or keep it only for non-evidence scratch data.
- Write each evidence object once, with a content-addressed key (`sha256`). Store the hash in Postgres and in the signed receipt. A daily Merkle root over that org's receipts lets tampering be detected even where WORM is absent or admin-bypassable.
- Run a conformance test (put with retention → attempt delete/overwrite → expect AccessDenied) in CI against each supported backend. Vendor "full compatibility" claims are unverified.

### Gaps
- Ceph RGW Object Lock maturity was not fetched.
- RustFS Object Lock is unconfirmed from primary docs.
- No independent audit (for example, a Cohasset SEC 17a-4 assessment) was found for SeaweedFS or RustFS WORM.

## 6. Handling reconnect bursts (thousands of devices after a storm)

### Takeaway
Treat the burst as a **queueing problem with admission control**:
- Accept and durably record small uploads quickly; push everything expensive (STT, extraction) onto prioritised queues.
- Tell clients *when* to retry, using 429/503 with Retry-After, and require client-side jittered backoff.
- Give safety-critical items (crew alerts, hazard reports) a separate fast lane at the API, the queue and the worker pool.
- Scale STT workers on queue depth and age, not on CPU.

### Cited Findings
- Clients must use exponential backoff with jitter; instant reconnects overwhelm servers. — [DEV](https://dev.to/polliog/server-sent-events-beat-websockets-for-95-of-real-time-apps-heres-why-a4l) **[blog]**
- Postgres queue tables degrade at "thousands of concurrent workers" or thousands of jobs/s, mainly through vacuum, WAL and MultiXact effects. Keep the worker count bounded (well under about 100 concurrent dequeuers per queue table) and scale throughput through batch size and STT parallelism instead. — [Microsoft Tech Community](https://techcommunity.microsoft.com/blog/adforpostgresql/potential-consequences-of-using-postgres-as-a-job-queue/4514332)

### Inferences (design, not sourced measurements)
- **Client side (Android WorkManager):**
  - Upload order: (1) hazard and roadblock events plus their GPS fix, (2) event logs and location trails, (3) photos, (4) audio chunks oldest-first.
  - Exponential backoff with full jitter, honouring server `Retry-After`.
  - Random start delay of 0–60 s after connectivity returns.
- **Edge/API:**
  - Per-device and per-org token-bucket rate limits.
  - Admission control on the ingest endpoint: if the queue age for `ingest` exceeds a threshold, return 503 + Retry-After for *bulk* classes only. Never shed the `safety` class.
  - Upload bytes go straight to S3 via presigned multipart URLs so the API is not on the byte path. Verify hashes and signatures on completion.
- **DB:**
  - Run PgBouncer in transaction mode in front of Postgres.
  - Cap API pool size. A 5k-device burst must map to tens of DB connections, not thousands.
- **Workers:**
  - Queue-depth/age autoscaling (KEDA on k8s hosted; a fixed pool plus graceful degradation customer-hosted).
  - STT degrade mode: transcribe the first 30 s of each chunk group or the hazard-tagged chunks first, and backfill the rest.
- **5-minute map SLO:** the location trail and the hazard event (a small JSON) must reach the map without waiting for STT. Make "on the map" depend only on the ingest of event and GPS data, with transcript-derived fields arriving later.

### Gaps
- No published storm-reconnect case study from a field-service or utility vendor was found.
- No measurements of FastAPI ingest throughput per core.

## 7. Multi-tenancy in Postgres and PgBouncer with SET LOCAL

### Takeaway
**Shared schema plus RLS per org** is the right default for many small co-ops on a hosted service. For customer-hosted deployments the tenant count is 1, so RLS still works unchanged. RLS is safe under PgBouncer transaction pooling **only** if tenant context is set transaction-scoped (`SET LOCAL` or `set_config(..., true)`) inside an explicit transaction, and the app connects as a non-owner role with `FORCE ROW LEVEL SECURITY`.

### Cited Findings
- Under transaction pooling, session `SET` leaks to the next client. PgBouncer's feature table marks SET/RESET as "Never" for transaction mode. Use `SET LOCAL` or `set_config('app.tenant_id', $1, true)` inside a transaction; passing `false` leaks context. — [django-rls-tenants pooling guide](https://dvoraj75.github.io/django-rls-tenants/guides/connection-pooling); [Heroku PgBouncer best practices](https://devcenter.heroku.com/articles/best-practices-pgbouncer-configuration) **[snippets; check against the PgBouncer docs]**
- If the app connects as the table owner, RLS does nothing without `FORCE ROW LEVEL SECURITY`; use a dedicated non-owner role. — [Skycloak RLS checklist](https://skycloak.io/blog/postgres-row-level-security-multi-tenant/); [Encore](https://encore.dev/articles/postgres-row-level-security-multi-tenant) **[snippets]**
- PlanetScale argues RLS has performance and debuggability costs ("RLS sounds great until it isn't"), and others recommend treating RLS as a safety net rather than the primary authorization layer. — [PlanetScale](https://planetscale.com/blog/rls-sounds-great-until-it-isnt) **[not fetched]**

### Inferences
- Keep RLS as defence-in-depth, but also always filter by `org_id` in queries. RLS predicates that call `current_setting()` can defeat index use unless written as `org_id = current_setting('app.org_id')::uuid` with `org_id` leading the composite indexes.
- In FastAPI/SQLAlchemy: a request-scoped `async with session.begin(): SET LOCAL ...` dependency. Background workers must set the same context per job, because Procrastinate jobs run outside the request scope. Add a test that runs two tenants' requests interleaved through PgBouncer and asserts no cross-read.
- Schema-per-tenant or DB-per-tenant is only worth it for a large IOU that demands physical isolation. For them, offer a dedicated customer-hosted or single-tenant hosted stack instead.

### Gaps
- PgBouncer's own docs were not fetched. The prepared-statement support added in PgBouncer 1.21 and its effect on asyncpg was not confirmed.

## 8. Python/FastAPI vs Go/Kotlin for this workload

### Takeaway
No measured evidence was gathered this session. On reasoning alone, **stay with Python/FastAPI**:
- The workload is I/O-bound (uploads go to S3 via presigned URLs, DB calls, FCM).
- The CPU-heavy parts (STT, LLM extraction, audio decode) run in native libraries or on GPUs anyway, and Python has the strongest ecosystem for them.
- Rewriting would cost a 2-person team months.

Go or Kotlin would be worth it only for a dedicated high-connection component (SSE fan-out) if profiling shows Python cannot hold the connection count.

### Cited Findings
- None found in this session with measurements relevant to this workload.

### Inferences
- Go/Kotlin would reduce per-connection memory and CPU on the SSE and ingest paths. Kotlin would also allow sharing models with the Android app.
- Python risks: GIL-bound CPU work inside the API process (keep FLAC decode, hashing and JSON-heavy exports in workers), and asyncio event-loop blocking from sync drivers.

### Gaps
- No 2024–2026 benchmark comparing FastAPI (uvicorn) vs Go vs Ktor for long-lived SSE connections or upload handling was found. A load test on Birdseye's own ingest path is the evidence that matters.
