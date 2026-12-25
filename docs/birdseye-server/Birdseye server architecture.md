# Ship Birdseye as a hosted modular monolith

The best server for Birdseye is the stack you already have, tightened rather than replaced. Keep one Python/FastAPI codebase built as a **modular monolith** and run it as a few process roles from one image: API, general workers and a GPU AI worker. Keep **Postgres 18 + PostGIS as the single system of record**, carrying the job queue, the event outbox, sync cursors, the audit chain and the geodata, with row-level security (RLS) per org. Make three changes to the prototype. **Replace Garage**: it has no versioning and no Object Lock, so it cannot hold tamper-proof (WORM) evidence. **Add PgBouncer** with transaction-scoped tenant context. **Add a thin edge layer**: SSE for dashboards, FCM wake-ups plus delta pull for phones, Martin vector tiles, OGC API Features for Esri users, Standard Webhooks, and a MultiSpeak adapter for co-op OMSs. On the AI side, self-host Parakeet TDT for speech-to-text and an 8B model on vLLM for extraction. Both fit on **one 24 GB GPU, which covers a 50-crew co-op's storm peak** with headroom (estimated from published throughput; not measured on Birdseye audio). For this buyer, deliver a **US-hosted multi-tenant SaaS first**. Co-ops already run their CIS, OMS and GIS on vendor clouds (NISC, ArcGIS Online), and a hosted server also stays up when the storm takes out the utility's own building. Offer single-tenant vendor-hosted stacks to IOUs and CIP-sensitive customers, and treat a customer-run Docker Compose appliance as the last resort. Two requirements in the spec should be restated to match: Kubernetes for large sites (SRV-OPS-3) and STT "on premises or in the customer's cloud boundary" (SRV-ASR-1). The architecture's weakest points are all unmeasured: Procrastinate's NOTIFY behaviour under a 100k-job burst, SSE connections per process, STT accuracy on real storm audio, and CPU-only inference speed. Measure those before any number goes into the pitch.

## What the server must do, and why that favours one codebase

The requirements describe a storm-time coordination server, not just a transcription backend. It must ingest resumable, signed audio and photo uploads from phones that were offline for hours. It must turn each upload into a transcript, structured fields and a verified location, and put it on a map: **95% of uploads within 5 minutes of arrival** (SRV-TRI-2), at **≥90% word accuracy in field noise** (SRV-ASR-2) ([15-birdseye-requirements.md](/Users/ovation/Projects/asr-feature-research/docs/android-research/15-birdseye-requirements.md)). Around that pipeline sit:

- a fault state machine with offline conflict rules;
- proximity alerts to crews (roadblock and flooding within 10 miles);
- asset import of 100,000 poles in under 10 minutes;
- smart prioritisation from critical loads and the circuit hierarchy;
- FEMA and regulator exports;
- inbound OMS and outbound webhook integrations;
- a security set from the pitch: IdP brokering, SCIM, tamper-evident audit, break-glass, retention and legal hold;
- **99.9% availability with a 15-minute RPO and 4-hour RTO** (SRV-OPS-1/2).

Section K of the feature list shows how far the prototype is from this. Only `Session`, `Report`, `Device`, `Org` and `User` exist; STT is canned fixtures; there is no dashboard, importer, export or integration ([feature-list.md](/Users/ovation/Projects/asr-feature-research/docs/feature-list.md)).

That is a lot of breadth for two developers, and the evidence on application shape points one way. Segment split into 140+ microservices and then went back to a monolith because "our developer productivity quickly declined" ([Segment](https://segment.com/blog/goodbye-microservices)). Shopify, with more than 1,000 developers, chose a modular monolith with enforced component boundaries ([Shopify Engineering](https://shopify.engineering/deconstructing-monolith-designing-software-maximizes-developer-productivity)). Segment's original motive, fault isolation, is real for Birdseye: a runaway STT job must not stall crew alerts. That is solved more cheaply by **separate queues and worker pools per job class, run from the same image**, than by separate services. Customer-hosted delivery strengthens the case, because every extra service is another thing a co-op's IT staff must run, upgrade and back up. Enforce module boundaries (ingest, pipeline, faults/work orders, assets/geo, notifications, exports/integrations, admin) with an import linter such as import-linter or tach. Those tools were not evaluated in this research **[unverified]**.

Stay on Python. No benchmark comparing FastAPI with Go or Ktor for this workload was found. On the design alone, the API path is I/O-bound once upload bytes go directly to object storage, and the heavy work (STT, LLM, audio decode) runs in native libraries or on GPUs, where Python's ecosystem is strongest. Revisit only if profiling shows a specific hot spot, most plausibly SSE fan-out, that Python cannot hold.

### Recommended components

The flow below is a diagram description of the recommended deployment. The same components run in every delivery model; only their count and hosting change.

```
Phones (Room/SQLCipher outbox, DPoP)          Dashboards (React + MapLibre)
   │  HTTPS                                       │  HTTPS/HTTP2, SSE
   ▼                                              ▼
Reverse proxy / TLS (HTTP/2, no buffering on SSE, per-device + per-org rate limits)
   │                 │                                   │
   ▼                 ▼                                   ▼
api role (FastAPI)   tiles (Martin: PostGIS fn sources   Keycloak (realm per tenant,
 REST/OpenAPI 3.1,    + PMTiles)                          OIDC/SAML brokering, SCIM, DPoP)
 sync push/pull,
 presigned uploads, ─────► Object store (S3 API, Object Lock on evidence bucket)
 SSE relay,                  ▲ phones PUT bytes directly via presigned multipart URLs
 OGC API Features            │
   │                         │
   ▼                         │
PgBouncer (transaction mode) │
   ▼                         │
Postgres 18 + PostGIS: domain tables (RLS), inbox/outbox, events(seq), change_seq,
  Procrastinate queues, audit hash chain, staging tables for imports
   ▲                         ▲
worker role (Procrastinate)  ai role (GPU box): STT worker (Parakeet/NeMo or ONNX)
 queues: safety | ingest |     + vLLM (8B, JSON-schema decoding) + deterministic verifier
 geo | notify | webhook |      + geo engine; shadow consumer for challenger models
 export | import | weather
   │                                   
   ├─► FCM (content-free data messages)    Customer edge (optional): connector agent
   ├─► Outbound Standard Webhooks           polls OMS via MultiSpeak, pushes over HTTPS
   └─► NWS alerts poller, PMTiles pack builder
```

| Component | Role | Status vs prototype |
|---|---|---|
| FastAPI modular monolith | All domain logic, REST/OpenAPI, sync, SSE, OGC API Features | **Keep**, add module boundaries |
| Postgres 18 + PostGIS | System of record, queue, outbox, audit, geo, search (FTS + pg_trgm, not researched) | **Keep** |
| RLS per org | Defence-in-depth tenant isolation | **Keep**, extend to territory × role (SRV-SEC-3), add FORCE RLS and a non-owner role |
| Procrastinate | Job queue and periodic tasks | **Keep**, split queues, add transactional step chaining |
| PgBouncer (transaction mode) | Map a 5k-device burst onto tens of DB connections | **Add** |
| Garage S3 | Object storage | **Replace**: AWS S3 Object Lock (hosted), SeaweedFS (self-hosted) |
| Keycloak + DPoP + attestation | Identity, device-bound credentials | **Keep**; add IdP brokering, MFA policy, SCIM |
| SSE relay + events outbox | Live dashboard updates with replay | **Add** |
| FCM wake-up + delta pull | Phone notifications and sync | **Add** (pattern exists, sender is a stub) |
| Martin + PMTiles | Live asset tiles; offline territory packs | **Add** |
| AI worker: Parakeet TDT + vLLM + verifier | STT, extraction, number/ID verification, geo resolution | **Add** (currently a stub) |
| Webhook outbox worker; MultiSpeak adapter; connector agent | Integrations | **Add** |
| Docker Compose | Dev and appliance packaging | **Keep**; add Terraform/IaC for hosted stacks (not researched) |

## Postgres can carry the queue, provided two known failure modes are avoided

Putting the queue, outbox, audit and geodata in one Postgres is the right call for a two-person team that may also ship to customers, but the limits are documented. Microsoft's Azure Postgres team reports that queue tables degrade at "thousands of jobs per second" or "thousands of concurrent workers":

- dead tuples outpace autovacuum;
- the partial pending-job index bloats;
- WAL volume saturates the writer;
- foreign-key checks cause MultiXact contention.

They also say plain `SKIP LOCKED` is "fine under about 100 concurrent workers" ([Microsoft Tech Community](https://techcommunity.microsoft.com/blog/adforpostgresql/potential-consequences-of-using-postgres-as-a-job-queue/4514332)). Birdseye's worst case is far below that. Take 5,000 devices reconnecting, each with 20 thirty-second chunks: that is 100k chunk jobs, or about **110 jobs/s per pipeline step** if spread over 15 minutes. This is a design estimate, and the real bottleneck is STT compute, not the queue. No independent throughput benchmark for Procrastinate, PgQueuer or pgmq exists; a planned postgres.ai comparison has no results yet ([GitLab postgres-ai #77](https://gitlab.com/postgres-ai/postgresql-consulting/tests-and-benchmarks/-/issues/77)).

The sharper risk is **LISTEN/NOTIFY**. At Recall.ai, a transaction that issues NOTIFY took an instance-wide lock at commit (one acquisition took 1,015.921 ms). With tens of thousands of concurrent writers this serialised every commit and caused three outages in March 2025. CPU and I/O *dropped* during the incident, the signature of a global mutex ([Recall.ai](https://recall.ai/blog/postgres-listen-notify-does-not-scale)). Sources disagree on whether Postgres 19 removes the lock. Recall.ai's updated post says it does; DBOS says the patch "does not remove the global lock" ([DBOS](https://dbos.dev/blog/postgres-listen-notify-scalability)). This conflict is unresolved. Procrastinate wakes its workers with LISTEN/NOTIFY. Whether its trigger fires on every job insert, and whether polling can replace it, is **unverified** and must be checked before a storm-scale load test. The rule for Birdseye's own code is simple: **no per-row NOTIFY on hot write paths**.

Within those limits, keep Procrastinate. Its docs confirm retries, task locks, queueing locks, periodic tasks, priority and async support, but no built-in workflows or chaining ([Procrastinate docs](https://procrastinate.readthedocs.io/en/stable/)). Supply chaining yourself with three rules:

1. **One queue and worker pool per class**: `safety`, `ingest`, `stt`, `extract`, `geo`, `notify`, `webhook`, `export`, `import`. A backlog of STT work can then never starve a crew alert.
2. **Idempotent steps keyed by `(upload_id, step)`**. Each step enqueues the next in the same transaction that writes its result (a transactional outbox).
3. **Per-table autovacuum tuning** and scheduled purges of finished jobs.

This gives durable, exactly-once-effect chaining without a workflow engine. DBOS Transact, a library that checkpoints workflows in Postgres ([DBOS docs](https://docs.dbos.dev/explanations/comparing-temporal)), is the upgrade path if the pipeline gains long human-in-the-loop waits. Temporal needs its own server cluster, which is the wrong trade for two developers who ship customer-hosted stacks. The AI-pipeline note suggests Redis Streams or SQS for the hosted deployment. Reject that: at about 110 jobs/s Postgres has ample headroom, and one queue technology in every deployment halves the testing.

Multi-tenancy needs one fix as PgBouncer is added. Under transaction pooling, a session-level `SET` leaks to the next client. Tenant context must therefore be set with `SET LOCAL` or `set_config(..., true)` inside an explicit transaction. The app must connect as a **non-owner role with `FORCE ROW LEVEL SECURITY`**, or RLS silently does nothing for the table owner ([django-rls-tenants pooling guide](https://dvoraj75.github.io/django-rls-tenants/guides/connection-pooling); [Encore](https://encore.dev/articles/postgres-row-level-security-multi-tenant)). Both sources are secondary; check them against PgBouncer's own docs. Procrastinate jobs run outside the request scope, so every worker must set the same context per job. Add a test that interleaves two tenants' requests through PgBouncer and asserts that neither can read the other's rows. Treat RLS as a safety net, not the only filter: always filter by `org_id` in queries, and lead composite indexes with it.

## Storm bursts are a queueing problem with a safety fast lane

The defining load is not steady traffic. It is thousands of phones regaining signal at once after a storm. Design it as admission control. Phones upload bytes **directly to object storage through presigned multipart URLs**, so the API never sits on the byte path; the API verifies hashes and signatures when an upload completes. That matches the chunk-and-receipt protocol already built (decision D9 keeps it) ([15-birdseye-requirements.md](/Users/ovation/Projects/asr-feature-research/docs/android-research/15-birdseye-requirements.md)). Shedding happens at three levels:

- **Edge:** per-device and per-org token buckets.
- **Ingest endpoint:** when the `ingest` queue grows too old, it returns 503 with `Retry-After` for bulk classes only. **The `safety` class is never shed.**
- **Phones:** they upload hazards and roadblocks first, then trails, photos and audio. They use jittered exponential backoff and a random 0–60 s start delay after reconnecting, because instant reconnects "overwhelm infrastructure" ([DEV](https://dev.to/polliog/server-sent-events-beat-websockets-for-95-of-real-time-apps-heres-why-a4l)).

The most important single design choice for the **5-minute map SLO** is that "on the map" depends only on the small hazard JSON and its GPS fix, never on STT. Transcript-derived fields arrive later and enrich the pin. SRV-TRI-2's load test should measure exactly that split.

Real-time delivery splits by audience:

- **Dashboards get Server-Sent Events.** SSE is plain HTTP, browsers reconnect automatically, and `Last-Event-ID` lets the server replay missed events, which WebSockets do not do ([websocket.org](https://websocket.org/comparisons/sse/)). Serve it over HTTP/2 to avoid the browser's roughly 6-connections-per-origin limit under HTTP/1.1 ([Smashing Magazine](https://smashingmagazine.com/2018/02/sse-websockets-data-flow-http2)). The mechanism: domain events go into an `events` outbox table in the same transaction as the change; a relay in each API process tails that table by `seq` every 250–500 ms; the SSE event ID *is* the `seq`, so replay is a range query and no Redis is needed even with several API replicas.
- **Phones get FCM data messages as content-free wake-ups** (`{"t":"sync"}`, APP-ALR-4) followed by an HTTPS delta pull. FCM delivery is best-effort, so the sync pull is the guaranteed backstop for safety alerts.

The "crews within 10 miles" query is a PostGIS `ST_DWithin` over last-known positions. Two things remain unmeasured: how many idle SSE connections one uvicorn process holds **[unverified]**, and FCM quotas and high-priority throttling (not researched). The FCM limits must be known before the product relies on FCM for safety alerts.

Offline sync should stay custom, which confirms decision D2 on its merits. **PowerSync** is the only sync product with a native Kotlin SDK and a self-hostable server, but it has three problems for Birdseye:

- its Room integration is beta and needs Room 3.0 ([PowerSync Room docs](https://docs.powersync.com/client-sdks/orms/kotlin/room));
- its encryption uses SQLite3MultipleCiphers because SQLCipher's API "can't be used to implement our driver API" ([powersync-kotlin PR #288](https://github.com/powersync-ja/powersync-kotlin/pull/288));
- its self-hosted edition is FSL-licensed, not OSI open source ([PowerSync licensing](https://www.powersync.com/legal/overview)).

ElectricSQL syncs reads only ([Electric](https://electric-sql.com/docs/guides/writes)). Realm Device Sync reached end of life on 30 September 2025 ([MongoDB](https://www.mongodb.com/docs/atlas/device-sdks/deprecation)). The server side of the custom protocol has four parts:

1. An **inbox** that deduplicates on the client's UUIDv7 `op_id`.
2. A `version` on every mutable row, with `If-Match`, returning 409 plus the current state when the version is stale.
3. A per-org `change_seq` cursor for paginated delta pulls, scoped to the device's zone and assignments, with tombstones for deletes.
4. **Domain merge instead of last-writer-wins.** HazardFlag status becomes an append-only event log from which the server derives the current status under the §3.5 transition rules. Notes and photos are append-only. Scalar fields use field-level last-writer-wins and keep the losing value in the audit log. Genuine conflicts go to a review queue.

That meets APP-OFF-3 without a CRDT library.

## Garage cannot hold evidence; switch object stores now

Object storage is the one component of the current prototype that is wrong for the job. Birdseye sells signed receipts, evidence packs per WorkOrder (X14) and FEMA-grade documentation, so the evidence bucket needs versioning and Object Lock. Garage's own compatibility table lists **bucket versioning as missing and every Object Lock, retention and legal-hold API as "❌ Missing"**. Its lifecycle support covers only expiration and aborting incomplete multipart uploads ([Garage S3 compatibility](https://garagehq.deuxfleurs.fr/documentation/reference-manual/s3-compatibility/)). That also undercuts SRV-SEC-7's legal hold.

The obvious substitute is gone. MinIO removed admin features from its community console in February 2025 and moved to source-only distribution in late 2025. Its repository was **archived on 25 April 2026** with "THIS REPOSITORY IS NO LONGER MAINTAINED" ([minio/minio](https://github.com/minio/minio); [Blocks & Files](https://blocksandfiles.com/2025/06/19/minio-removes-management-features-from-basic-community-edition-object-storage-code/)).

Use **AWS S3 Object Lock in compliance mode** for the hosted evidence bucket ([AWS docs](https://docs.aws.amazon.com/AmazonS3/latest/userguide/object-lock.html)). Use **SeaweedFS** (Apache-2.0) for self-hosted installs. Its documentation describes governance mode, compliance mode in which "objects cannot be deleted or modified by any user, including the root user", and legal hold ([SeaweedFS wiki](https://github.com/seaweedfs/seaweedfs/wiki/S3-Object-Lock-and-Retention)). It claims full AWS compatibility without published test evidence, and no independent WORM assessment exists. RustFS 1.0 reached GA in September 2026 ([Linuxiac](https://linuxiac.com/rustfs-1-0-s3-compatible-object-storage-reaches-ga/)), but its Object Lock support is **unverified**. Ceph RGW was not researched.

Keep the application on the plain S3 API, and put an Object Lock conformance test in CI for every supported backend: put an object with retention, try to delete or overwrite it, and expect AccessDenied. In a customer-hosted install the admin controls the storage, so WORM alone proves little there. Keep the app-level tamper evidence that is already partly built: content-addressed object keys, hashes in Postgres and in the signed receipt, and the audit hash chain. Add a **daily Merkle root per org** that can be anchored outside the customer's control (design inference).

## One 24 GB GPU covers a co-op's storm peak, so self-host the models

The AI pipeline is where the architecture meets the pitch's main feasibility claim, and the published numbers favour self-hosting small open models. On the Open ASR Leaderboard, **Parakeet TDT 0.6B v2 scores 6.05% average WER at an RTFx of 3,386**, against Whisper large-v3's 7.44% at 145.5 ([arXiv 2510.06961](https://arxiv.org/html/2510.06961v3)). It is licensed CC-BY-4.0 for commercial use. Its average WER rises only to 8.23% at 5 dB SNR in MUSAN noise ([model card](https://huggingface.co/nvidia/parakeet-tdt-0.6b-v2)). MUSAN noise is not wind buffeting or radio squelch, so this is **not evidence that SRV-ASR-2 holds on storm audio**. NeMo's GPU phrase boosting is decisive for this buyer because it works at decode time with no retraining. In its paper, RNN-T beam key-phrase recall rose from 29% to 76% and WER fell from 12.8 to 9.6. Growing the phrase list from 200 to 20,000 entries barely changed F-score, at a cost of 2–5% in speed ([TurboBias arXiv 2508.07014](https://arxiv.org/html/2508.07014v2)). That turns each utility's GIS street, feeder and equipment names into a per-tenant boost list. Pole numbers should not be boosted. They are better recovered by spoken-number normalisation and a fuzzy match against the asset register near the worker (X2).

Use Parakeet as the default. Run **Whisper large-v3-turbo through faster-whisper as a shadow challenger**, and let a field-noise test set that scores pole-ID exact match as well as WER decide between them.

Throughput sets the hardware. On an L4, an independent benchmark measured Parakeet TDT v3 at **80× real time at batch 1 and 239× at batch 8, using about 5.2 GB of VRAM**, and Whisper turbo at 34–41× using about 2.2 GB ([E2E Networks](https://www.e2enetworks.com/blog/benchmarking-asr-models-nvidia-l4-parakeet-whisper-nemotron.md)). For extraction, an 8B model on vLLM produced about 850–950 output tokens/s on one A10 ([TrueFoundry](https://www.truefoundry.com/blog/vllm-benchmark), from a search summary). vLLM V1's JSON-schema decoding adds only marginal per-token overhead ([Red Hat Developer](https://developers.redhat.com/articles/2025/06/03/structured-outputs-vllm-guiding-ai-responses)).

The sizing assumptions are guesses: 50 crews × 20 reports × 60–90 s, with 30% of the day's load in the peak hour. Under them, a co-op's peak hour is 5–8 audio-hours of STT and about 1% of one GPU's extraction capacity. So **STT and an 8B LLM share one 24 GB card with at least 2.5× headroom**, even after halving the benchmark figures. A hosted region serving 20 utilities needs roughly 3–6 L4-class GPUs, autoscaled on queue depth and age.

Run the models as plain Python workers (NeMo or ONNX, plus a vLLM process capped at about 60% of GPU memory). Do not use Riva or NIM. Production support for those needs NVIDIA AI Enterprise at **$4,500 per GPU per year** ([NVIDIA](https://docs.nvidia.com/ai-enterprise/planning-resource/licensing-guide/latest/pricing.html)), which a co-op will not pay. vLLM handled overload badly in one benchmark: 87% of requests timed out at a concurrency of 128 on an A10. Cap LLM concurrency at the client.

The pipeline: upload → object store → `stt` queue → `extract` queue → deterministic verifier → geo engine → map.

- Every stage writes versioned artefacts tagged with an immutable model ID and phrase-list version.
- Shadow mode is a second consumer that writes `shadow=true` results and never publishes to the map.
- Promotion is a configuration flip behind the SRV-ASR-4 gate: block the release if any test set drops by more than one point.
- Schema-constrained decoding guarantees the JSON's *shape*, not its *truth*. The verifier must keep checking every number and asset ID against the transcript and the asset register (SRV-EXT-2).

Self-hosting also simplifies compliance. FERC's FY2026 CIP audit lessons recommend that registered entities limit AI tools' access to BCSI and assess vendor AI risk in their CIP-013 plans ([Morgan Lewis](https://www.morganlewis.com/zh-tw/blogs/powerandpipes/2026/10/lessons-learned-from-fy2026-cip-audits-prioritizes-registration-third-parties-and-ai-usage)). Running Birdseye's own models in its own boundary removes a third-party AI subprocessor from that conversation.

Keep hosted STT as an adapter behind the same worker interface, not as the default. Amazon Transcribe runs batch jobs in both GovCloud regions ([AWS](https://docs.aws.amazon.com/general/latest/gr/transcribe.html)), and Bedrock GovCloud now hosts Claude Sonnet 4.5 among other models at FedRAMP High ([AWS GovCloud docs](https://docs.aws.amazon.com/govcloud-us/latest/UserGuide/govcloud-bedrock.html)). Commercial-region Transcribe list prices conflict, from $0.006 to $0.024 per minute ([AWS pricing](https://aws.amazon.com/transcribe/pricing/); [Activepieces](https://www.activepieces.com/blog/aws-transcribe-pricing-batch-streaming-rates-2026.md)). GovCloud prices were not retrieved. A hosted service also gives up phrase-boost control and shadow evaluation.

## Speak Esri, MultiSpeak and Standard Webhooks at the edges

Integration targets follow the co-op market. Most co-op GIS runs on Esri. NISC and Meridian, which announced a merger in May 2026, are rebuilding their mapping and staking on ArcGIS Pro, and NISC plans Esri as the base visualisation across OMS and mobile ([Holy Cross minutes](https://www.holycross.com/wp-content/uploads/2026/06/4a-Holy-Cross-Board-Meeting-Minutes-5-21-2026-DRAFT.pdf)). The vote's outcome was not found.

The cheapest high-value Esri surface is **read-only OGC API Features plus GeoJSON and KML URLs** from the FastAPI app. ArcGIS Online Map Viewer can add OGC feature layers and refresh them automatically ([ArcGIS Online docs](https://doc.arcgis.com/en/arcgis-online/create-maps/set-refresh-interval-mv.htm)), so a utility's GIS staff can add live Birdseye fault layers with no partnership. Whether ArcGIS requires OGC conformance classes beyond the core is untested. Pushing edits into a customer-owned hosted layer through `applyEdits` comes later. Esri Partner Network entry tiers are free (Startup) or US$2,000 a year (Member) ([Esri](https://www.esri.com/en-us/about/esri-partner-network/partner-esri/become-partner)).

Asset import runs through GDAL/ogr2ogr:

1. Load raw data into per-tenant staging tables.
2. Apply a saved per-tenant mapping profile into the substation → feeder → span → pole model.
3. Produce a validation report.
4. Upsert on the external ID.

This design (inference) meets SRV-DM-3's idempotent re-import. Where the customer's data lacks feeder IDs, infer the hierarchy by network trace.

Map serving splits by data size. **Martin** serves live asset layers from PostGIS function sources that filter by tenant; it was the fastest PostGIS tile server in a head-to-head with pg_tileserv and Tegola ([MIERUNE](https://dev.to/mierune/comparing-postgis-backend-vectortile-servers-tegolamartinpgtileserv-5c6n)). Its PMTiles serving and multi-tenant features were not checked against 2026 docs. Live fault pins, numbering in the thousands, go to MapLibre as GeoJSON with client clustering. Offline territory packs (APP-OFF-4) are PMTiles built by a worker job:

- the basemap is cut from a self-hosted Protomaps build with `pmtiles extract` ([Protomaps docs](https://docs.protomaps.com/guide/getting-started));
- the asset layers are built with tippecanoe;
- the packs are served by HTTP range requests from object storage.

Never use tile.openstreetmap.org: its policy prohibits offline prefetch ([OSMF](https://operations.osmfoundation.org/policies/tiles/)). NAIP imagery is public domain ([USGS](https://index.nationalmap.gov/arcgis/rest/services/USGSNAIPImageryIndex/MapServer/info/iteminfo)). Weather comes from a server-side poller of `api.weather.gov` alerts, which requires a User-Agent and has an unpublished rate limit ([NWS](https://www.weather.gov/documentation/services-web-API)). Alert polygons are stored in PostGIS and intersected with feeders and zones.

For OMS integration, **MultiSpeak** is the co-op standard. It is NRECA-funded, with v5.0 (2015) the latest release ([multispeak.org](https://www.multispeak.org/multispeak-specification/)). Published NISC and Milsoft interoperability assertions use v3 and v4.1 SOAP with separate Outage Detection and Outage Analysis interfaces. Milsoft DisSPatch, for example, has third parties register with its notification server and exchange outage events and crew assignments ([CRC-Link–Milsoft assertion](https://www.multispeak.org/wp-content/uploads/2016/11/CRC-Link-Milsoft-DisSPatch-MultiSpeak-4-1-6-Assertion.pdf)). Two things are unknown: which version current NISC and Milsoft releases expose, and whether v5 has a damage-assessment message.

Many co-op OMSs sit on-premises behind firewalls. Plan a small **on-prem connector agent** that polls the OMS (`GetActiveOutages`) and pushes outbound over HTTPS, rather than asking utilities to open inbound SOAP ports (inference). A MultiSpeak SOAP adapter converts these messages into Birdseye-native JSON events. Inbound events are upserted on `(source_system, source_event_id)`.

For outbound webhooks (INT-3), adopt the **Standard Webhooks** spec verbatim:

- `webhook-id`, `webhook-timestamp` and `webhook-signature` headers;
- HMAC-SHA256 over `id.timestamp.body`;
- multi-signature key rotation;
- a retry schedule of about 3 days;
- `410 Gone` disables an endpoint.

([Standard Webhooks](https://raw.githubusercontent.com/standard-webhooks/standard-webhooks/main/spec/standard-webhooks.md)). Deliveries go out from a Postgres outbox with thin payloads and SSRF guards, and no external service is needed.

Exports should be shaped by what the first buyers file. DOE-417 needs customers affected, restoration estimate, counties, MW and assets impacted ([DOE-417 form](https://doe417.pnnl.gov/files/DOE-417_Form.pdf)). FEMA Public Assistance needs a per-site Damage Inventory under Category F, Utilities ([FEMA IS-1000](https://emilms.fema.gov/is_1000/groups/165.html)). The damage record should therefore carry asset, GPS, county, component, quantity, material, photos, labor, cost and dates. The claim that IOUs are generally ineligible for FEMA PA is still **unverified** against PAPPG v5.

## Host it for co-ops, isolate it for IOUs, ship an appliance only on demand

The buyer settles the deployment model. Co-ops already accept vendor-hosted core systems. NISC, their member-owned software vendor, runs a "Cooperative Cloud" for MDMS, SmartHub and iVUE Connect ([NISC catalog, 2020](https://www.nisc.coop/pdf/2020_NISC_Solutions_and_Services_Catalog.pdf)) and chose AWS for new SaaS products ([AWS](https://aws.amazon.com/blogs/industries/national-information-solutions-cooperative-selects-aws-as-its-preferred-cloud-provider)). Their GIS increasingly runs on multi-tenant ArcGIS Online. NRECA's own article says the worry is losing control of sensitive data, not hosting as such ([NRECA](https://www.cooperative.com/programs-services/bts/Pages/TechSurveillance/Does-the-Cloud-Have-a-Silver-Lining-for-Electric-Cooperatives.aspx)). DOE built the RC3 program precisely because small co-ops have limited cyber staff ([NRECA RC3](https://www.electric.coop/rural-cooperative-cybersecurity-capabilities-program-rc3)). Making on-prem the default would push patching onto people who lack the time for it.

Storms reinforce this. An on-prem server room shares the storm's power and backhaul failures. A cloud region far from the storm needs only the dispatcher's internet link, and phones keep queuing offline through short server outages. That reasoning is not sourced: no after-action report of a utility data-centre outage was found.

| Tier | Who | Shape | Notes |
|---|---|---|---|
| **1. Multi-tenant SaaS (default)** | Small and mid-sized co-ops and municipal utilities | One stack in a US region of a major cloud; shared Postgres with RLS; per-tenant S3 prefixes and data keys; Keycloak realm per tenant brokering to the customer's IdP | Answer the data-control objection with an export guarantee, per-tenant keys, US-only hosting and a named US subprocessor list |
| **2. Single-tenant vendor-hosted** | IOUs, G&Ts, CIP-sensitive or large munis | Same IaC and images, one stack per customer in its own cloud account and chosen region, optional customer-managed KMS | Modelled on GitLab Dedicated, which isolates each tenant in its own AWS account ([GitLab](https://docs.gitlab.com/subscriptions/gitlab_dedicated/)) |
| **3. Customer-run appliance (last resort)** | A customer that refuses any cloud | One hardened VM or Compose bundle, one upgrade command, signed images, offline-update tarball, N-1 support window, needs a 24 GB GPU or accepts CPU degrade | Sentry's self-hosted Compose needs ≥16 GB RAM with community-only support ([Sentry](https://docs.sentry.io/server/)); GitLab keeps separate support tables per delivery model ([GitLab handbook](https://handbook.gitlab.com/handbook/support/workflows/saas_sm_cheatsheet/)) |

All three tiers work only if tenancy is configuration. That means `org_id` on every row, a server that runs happily with one tenant, and no code path that assumes many. RLS then works unchanged in tiers 2 and 3 with a tenant count of 1. Schema-per-tenant buys nothing over tier 2.

This model conflicts with two spec rows, and both should be restated the way §2 of the requirements restates other rows:

- **SRV-OPS-3** asks for Docker Compose for small sites and Kubernetes for large ones. Kubernetes and Helm add operating cost for both the two developers and small co-ops. Large customers are better served by tier 2, which the vendor runs. A Helm chart should wait for an IOU that demands to run the stack itself.
- **SRV-ASR-1** says STT runs "on premises or in the customer's cloud boundary". In tier 1, the boundary is Birdseye's US-hosted environment, governed by contract and subprocessor list. Tiers 2 and 3 satisfy the literal wording.

Compliance follows the same staging. NERC CIP binds registered entities, not vendors. Since CIP-004-7 and CIP-011-3 took effect on 1 January 2024, BCSI may be stored in the cloud ([NERC guidance](https://www.nerc.com/pa/comp/guidance/EROEndorsedImplementationGuidance/CIP-004-7%20R6%20and%20CIP-011-3%20R1%20-%20Cloud%20Solutions%20for%20BCSI%20(RSTC).pdf)). NERC's encryption guideline treats **entity-held keys** as the way to keep a provider's access under the entity's control ([NERC](https://www.nerc.com/comm/RSTC_Reliability_Guidelines/Security_Guideline_BCSI_Cloud_Encryption.pdf)). That makes per-tenant data keys with a customer-managed KMS option the feature to build for tier 2. Tag observations by asset class so substation and transmission records can be segregated. FERC's October 2026 audit lessons stress that an entity "may delegate performance of a task, but not responsibility", so contracts should provide records and audit support.

Distribution-only co-ops are mostly not registered for CIP or own only low-impact assets. The claim that low-impact entities have no CIP-011 obligation is **unverified** against the applicability table. Since CIP will rarely apply to the first buyers, the first credential is a questionnaire pack rather than a certification. **SOC 2 Type II** costs roughly **$20–60K in year one and 6–15 months** ([Drata](https://drata.com/learn/soc-2/cost); [Vanta](https://www.vanta.com/collection/soc-2/soc-2-audit-cost)); time it to the first IOU or G&T deal, which matches SRV-SEC-8's "after the first paid pilot". FedRAMP is neither reachable nor needed. GovRAMP Core is a cheap option if a municipal procurement asks for it ([GovRAMP](https://govramp.org/news/blog/govramp-introduces-core-status)).

For availability, adopt the spec's own figures: 99.9% monthly, RPO 15 minutes and RTO 4 hours. A tighter RPO of 5 minutes and RTO of 1 hour with a warm standby in a second region was suggested in the notes without any source; treat it as a later "storm mode" target to validate with customers. Backup tooling (WAL archiving and point-in-time restore) was not researched.

## Open decisions and measurements that gate the design

| # | Item | Why it matters | How to close it |
|---|---|---|---|
| M1 | Procrastinate's NOTIFY per job insert; whether polling can replace it | Recall.ai-style commit serialisation under a reconnect burst | Read its trigger code; load-test 100k chunk jobs in 15 min through PgBouncer |
| M2 | PG19 NOTIFY fix (sources conflict) | Decides whether the "no NOTIFY on hot paths" rule can relax | Test on 18.x and 19 under concurrent writers |
| M3 | Idle SSE connections per uvicorn process | Decides whether SSE fan-out stays in Python | Soak test with hundreds to thousands of streams |
| M4 | FCM quotas and high-priority throttling | Safety alerts depend on wake-ups | Read FCM limits; drill with real devices |
| M5 | Parakeet vs Whisper turbo on labelled field noise (wind, traffic, machinery, radio), with pole-ID and quantity exact match | SRV-ASR-2 and SRV-EXT-1 are the pitch's main feasibility claims | Build the `evals/` field-noise sets (T6.31); no public storm-audio WER exists |
| M6 | Qwen3-8B vs 4B extraction F1; vLLM on L4 | Model size and GPU sharing | Extraction eval on the same sets |
| M7 | CPU-only throughput for turbo, Parakeet ONNX and a 4B LLM | Decides whether a GPU-less appliance (tier 3) is viable at all | Benchmark on a 16–32-core box; none published |
| M8 | SeaweedFS Object Lock conformance; RustFS and Ceph RGW | Self-hosted evidence integrity | CI conformance test per backend |
| M9 | ArcGIS Online with Birdseye OGC API Features | Whether the zero-partnership Esri path works | Add a live layer in a test AGOL org |
| M10 | MultiSpeak version and messages in current NISC and Milsoft releases; membership cost; damage-assessment message | OMS adapter scope | Ask pilot utilities and vendors; read the v5 WSDLs |
| M11 | Keycloak realm-per-tenant scaling and SCIM support | Identity model for many small tenants | Not researched; spike it |
| M12 | GPU and cloud pricing, including GovCloud and Azure Government | Hosted unit economics and tier-2 pricing | Not researched |
| M13 | Real storm-day volume per crew | Every sizing figure above rests on guessed volumes | Ask pilot utilities; the storm drill (X10) |
| D1 | Restate SRV-OPS-3 (no Helm until requested) and SRV-ASR-1 (tier-1 boundary) | Spec and architecture must agree | Team decision, recorded like D1–D14 |
| D2 | Hosting region: commercial US region vs GovCloud for tier 1 | Cost vs inheriting GovCloud authorisations | Decide after M12 and pilot conversations |
| D3 | Whether DOE SBIR awards impose NIST SP 800-171 or CUI handling | Could raise the security baseline | Read the award terms |
| D4 | NERC Project 2023-09 (draft CIP-016) ballot outcome | Future cloud rules for CIP customers | Track the NERC project page |

## Conclusion

The architecture work left for Birdseye is mostly discipline, not new technology. The prototype's core choices (FastAPI, Postgres with PostGIS and RLS, a Postgres queue, Keycloak with DPoP) already match what a two-person team can operate across three delivery tiers. The parts that fail under the buyer's real conditions are narrow and nameable: a store that cannot lock evidence, a pooler that will leak tenant context unless it is set per transaction, a wake-up mechanism that can serialise commits during exactly the burst that matters, and a map SLO that must not wait on speech-to-text. Fixing those costs weeks. Adding Kafka, Kubernetes or microservices would cost the roadmap.

The less obvious finding is that deployment model, compliance and AI choices reinforce each other. Self-hosted open models on one GPU make the hosted tier cheap and the appliance tier possible. They also remove a third-party AI subprocessor from the CIP and FERC conversation. Hosting away from the storm is both the operational answer and the sales answer for co-ops that already trust NISC's cloud. Until M1, M3, M5 and M7 are measured, the pitch should describe this architecture as the plan and quote only the published benchmarks, labelled as such, never as Birdseye results.
