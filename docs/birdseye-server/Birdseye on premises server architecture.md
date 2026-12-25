# Run Birdseye entirely inside the utility

Under a no-outside-services rule, Birdseye's server should ship as a **customer-owned, vendor-specified appliance**. It is one hardened Linux host running the same modular monolith as before (FastAPI, Postgres 18 + PostGIS as the only database and queue, Keycloak, a GPU worker with Parakeet and an 8B model on vLLM) as Docker Compose services, not Kubernetes. It is installed and updated only from **cosign-signed offline bundles**, with a signed licence file and no phone-home of any kind. The application design from the earlier hosted report survives almost intact. What changes is everything around it. **Garage gives way to SeaweedFS** with Object Lock. **FCM gives way to a Server-Sent Events (SSE) stream held by the shift foreground service**, which Android exempts from network restrictions. **Play Integrity is dropped** in favour of key-attestation fields checked on-premises. **Managed Google Play becomes one optional channel** beside MDM line-of-business push. **The AWS audit anchor becomes a local RFC 3161 time-stamp plus signed anchors** that the utility's records officer keeps. **Hosted tiles, STT and LLMs disappear.** The default install needs **zero outbound connections**. Three public feeds (Google's attestation revocation list, NWS weather and basemap/imagery data) arrive through either a customer-approved proxy or an offline import, and the product works without them. For a co-op with about 50 crews, one node with one 24 GB GPU is enough. Its plausible cost is $12k–20k, which still needs real quotes. Meeting the spec's 99.9% target through a storm takes **two nodes plus a small witness, ideally at two sites, for roughly $25k–50k**. These figures are estimates, not measurements. Choosing this model contradicts several rows already in the spec: SRV-OPS-3's Kubernetes and government cloud, SRV-ASR-1's "customer's cloud boundary", APP-ALR-4 and T5.15's FCM, T5.14's Play Integrity, T6.46's AWS anchor, D3's store listings and APP-PLT-4's Fused Location. Each needs restating before more code is written against it.

## The buyer's rule removes the hosting tier but not the architecture

The server's job has not changed. It must:

- take resumable, signed uploads from phones that were offline for hours;
- turn each upload into a transcript, verified fields and a location, with **95% on the map within 5 minutes** (SRV-TRI-2) at **≥90% word accuracy in field noise** (SRV-ASR-2);
- run a fault state machine with offline conflict rules;
- alert crews within 10 miles of roadblocks and flooding;
- import 100,000 assets in under 10 minutes;
- score work orders by critical loads;
- produce FEMA and regulator exports;
- integrate with the OMS and other systems;
- meet the pitch's security list and **99.9% availability with a 15-minute RPO and 4-hour RTO** ([15-birdseye-requirements.md](/Users/ovation/Projects/asr-feature-research/docs/android-research/15-birdseye-requirements.md)).

The prototype still has only `Session`, `Report`, `Device`, `Org` and `User`. Its STT is canned, and it has no dashboard, importer or integration ([feature-list.md §K](/Users/ovation/Projects/asr-feature-research/docs/feature-list.md)).

The earlier report argued for a modular monolith because the breadth is large and the team is two people. Segment's 140-service retreat ("our developer productivity quickly declined") and Shopify's enforced-boundary monolith support that ([Segment](https://segment.com/blog/goodbye-microservices); [Shopify Engineering](https://shopify.engineering/deconstructing-monolith-designing-software-maximizes-developer-productivity)). On-premises delivery strengthens the argument. **Every extra service is now something a co-op's IT staff must run, patch and back up at every site**, and the vendor must debug it without remote access. The same reasoning rules out Kubernetes. Utility incumbents ship onto the customer's own Windows/VMware estate: Milsoft says "most small utilities can fit all Milsoft® applications on a single server" and tests VMs on vSphere 7+ ([Milsoft requirements v66](https://www.milsoft.com/wp-content/uploads/2025/01/MilsoftComputerHardwareandSoftwareRequirementsV66.pdf)). Co-op IT staff know how to run "a VM the vendor specifies". Nothing found suggests they run etcd, a container network interface (CNI) and container upgrades (inference).

The buyer's rule also removes one argument and adds one requirement. The earlier report's main case for hosting was that a cloud region far from the storm stays up when the utility's building does not. That remains true and unsourced, but it no longer matters, because the buyer will not accept it. The storm risk has to be handled on the customer's own sites instead (see the HA section). The new requirement is that **the product must be complete and correct with every outbound path closed**. Every feature that quietly assumed an outside service now needs a local equivalent or a graceful "off" state.

Tenancy becomes simpler but not trivial. Each install serves one utility, yet `org_id` and RLS stay. One reason is that SRV-SEC-3 already requires RLS by permission role × territory × work function. Another is that a G&T or a mutual-aid pairing can host more than one org on one install. A third is that the same code still runs for an IOU with several operating companies (inference). Keycloak runs one realm per install.

### Component table for the on-premises appliance

| Component | Role on the appliance | Outside dependency removed | Status vs prototype |
|---|---|---|---|
| FastAPI modular monolith (api, worker, ai roles from one image) | Domain logic, REST/OpenAPI 3.1, sync push/pull, SSE for dashboards **and phones**, OGC API Features | None needed | **Keep**; enforce module boundaries |
| Postgres 18 + PostGIS, RLS | System of record, Procrastinate queue, events outbox, audit hash chain, geodata, staging tables | None | **Keep**; FORCE RLS, non-owner app role, `SET LOCAL` tenant context |
| Procrastinate | Per-class queues (`safety`, `ingest`, `stt`, `extract`, `geo`, `notify`, `webhook`, `export`, `import`, `maint`) | None | **Keep**; split queues, transactional chaining |
| PgBouncer (transaction mode) | Caps connections during the reconnect burst | None | **Add** (bundled, small) |
| SeaweedFS (S3 API, versioning, Object Lock compliance mode) | Audio, photos, PMTiles packs, evidence bucket | AWS S3 Object Lock | **Replace Garage** |
| Keycloak + DPoP + key attestation | Identity; LDAP/AD federation; local users for crews and mutual aid; TOTP/WebAuthn | Cloud IdP brokering becomes optional; Play Integrity dropped | **Keep**; add federation, MFA policy, guest flow |
| Local CA (customer AD CS or bundled step-ca) | TLS for proxy, Keycloak, API; optional device client certificates | Public CA and public DNS name (optional) | **Add** (replaces T5.9's "production domain and CA") |
| Reverse proxy (nginx, HAProxy or Envoy) in the DMZ | Exposes only `/auth` and `/api` on 443; rate limits; no buffering on SSE | None | **Add** |
| AI worker: Parakeet TDT (NeMo or ONNX), Whisper turbo shadow, vLLM with Qwen3-8B/4B, deterministic verifier, geo engine | STT, extraction, verification, location | AWS Transcribe, Bedrock, Azure | **Add** (currently a stub); no hosted adapter |
| Local RFC 3161 TSA + anchor exporter | Time-stamps chain heads; daily signed anchor out to records officer and WORM media | AWS anchor bucket, KMS, freeTSA | **Add** (replaces T6.46/doc 26 design) |
| Martin + PMTiles builder (Planetiler/`pmtiles extract`, tippecanoe) | Live asset tiles; offline territory packs; basemap | Hosted tile/basemap services | **Add** |
| Import service (`birdseye import`) | Signed data packs: OSM/Protomaps basemap, NAIP imagery, critical-load datasets, attestation list, model weights | Nightly internet loaders | **Add** |
| Optional egress poller (off by default) | NWS alerts, attestation status list, via the customer's proxy | — | **Add**, disabled by default |
| Webhook outbox + MultiSpeak adapter | Signed webhooks to internal systems; polls the OMS on the LAN | Cloud-side connector agent | **Add**; no separate agent needed |
| Prometheus, Loki, Grafana, OpenTelemetry Collector, node/DCGM/NUT exporters | Monitoring, alerting through the customer's SMTP/SMS gateway | Vendor telemetry and hosted monitoring | **Add** |
| `birdseye` CLI | install, upgrade, backup, restore, preflight, support-bundle, licence | Phone-home updates and licensing | **Add** |
| Docker Compose on Ubuntu 24.04 LTS or RHEL-family 9, CIS Level 1 | Runtime and packaging | Kubernetes, managed cloud | **Keep Compose**; harden host |

## Postgres, queues, bursts and the AI pipeline carry over unchanged

The core decisions from the hosted design still hold on one box, and most get easier. Postgres remains the one database and the queue. Microsoft's Postgres team puts queue-table trouble at "thousands of jobs per second" or "thousands of concurrent workers" and calls `SKIP LOCKED` "fine under about 100 concurrent workers" ([Microsoft Tech Community](https://techcommunity.microsoft.com/blog/adforpostgresql/potential-consequences-of-using-postgres-as-a-job-queue/4514332)). A single co-op is far below that. Assume 50 crews plus visiting mutual-aid crews, a few hundred devices, each reconnecting with about 20 chunks. That is thousands of jobs per burst, not the hosted design's 100k (design estimate). The LISTEN/NOTIFY hazard still deserves its rule. At Recall.ai, NOTIFY's commit-time global lock serialised every commit under tens of thousands of writers ([Recall.ai](https://recall.ai/blog/postgres-listen-notify-does-not-scale)), and sources disagree on whether Postgres 19 removes it ([DBOS](https://dbos.dev/blog/postgres-listen-notify-scalability)). Keep **no per-row NOTIFY on hot write paths**, and still check whether Procrastinate fires one per job ([Procrastinate docs](https://procrastinate.readthedocs.io/en/stable/)). The risk is smaller per install, but an IOU install brings it back.

Chaining keeps the three rules from the earlier design:

1. one queue and worker pool per class, so an STT backlog never starves a crew alert;
2. idempotent steps keyed by `(upload_id, step)`, each enqueuing the next in the same transaction (a transactional outbox);
3. per-table autovacuum tuning and scheduled purges of finished jobs.

The tenant-context fix also stays. Under PgBouncer transaction pooling, set context with `SET LOCAL` inside a transaction, and connect as a non-owner role with `FORCE ROW LEVEL SECURITY` ([Encore](https://encore.dev/articles/postgres-row-level-security-multi-tenant); [django-rls-tenants](https://dvoraj75.github.io/django-rls-tenants/guides/connection-pooling); both secondary). Burst handling is also unchanged:

- phones PUT bytes directly to object storage through presigned URLs;
- the `safety` class is never shed;
- bulk classes get 503 with `Retry-After`;
- phones send hazards first, with jittered backoff.

**"On the map" depends only on the hazard JSON and its GPS fix, never on STT.**

The AI choices carry over because they were already self-hosted. Parakeet TDT 0.6B v2 scores **6.05% average WER at RTFx 3,386**, against Whisper large-v3's 7.44% at 145.5 ([arXiv 2510.06961](https://arxiv.org/html/2510.06961v3)). It is CC-BY-4.0 ([model card](https://huggingface.co/nvidia/parakeet-tdt-0.6b-v2)). NeMo's decode-time phrase boosting turns each utility's street, feeder and equipment names into a boost list without retraining ([TurboBias](https://arxiv.org/html/2508.07014v2)). On an L4, Parakeet ran at **80× real time at batch 1 and 239× at batch 8 in about 5.2 GB**, and Whisper turbo at 34–41× in about 2.2 GB ([E2E Networks](https://www.e2enetworks.com/blog/benchmarking-asr-models-nvidia-l4-parakeet-whisper-nemotron.md)). An 8B model on vLLM produced about 850–950 output tokens/s on one A10 ([TrueFoundry](https://www.truefoundry.com/blog/vllm-benchmark), search summary only).

So STT and an 8B extractor share one 24 GB card at co-op volume. The extraction model is Qwen3-8B or 4B (Apache-2.0 per the earlier notes) with JSON-schema decoding. A deterministic verifier checks every number and asset ID against the transcript and the asset register (SRV-EXT-2). Under the on-premises rule, the earlier report's hosted STT adapter is removed. Nothing ships that can call AWS Transcribe, Bedrock or Azure. The worker interface stays so challenger models can run in shadow mode. Avoiding Riva and NIM also avoids NVIDIA AI Enterprise at **$4,500 per GPU per year** ([NVIDIA](https://docs.nvidia.com/ai-enterprise/planning-resource/licensing-guide/latest/pricing.html)). Model weights (about 5–20 GB) travel as their own signed, hashed artefact in the update bundle, never downloaded by the appliance (inference).

Integrations get simpler because the server now sits on the same network as the OMS. The earlier plan was an on-premises connector agent pushing to a cloud server. Instead, the Birdseye server polls the OMS's MultiSpeak interface directly on the LAN. MultiSpeak is NRECA-funded with v5.0 the latest; published NISC and Milsoft assertions use v3 and v4.1 SOAP ([multispeak.org](https://www.multispeak.org/multispeak-specification/); [CRC-Link–Milsoft assertion](https://www.multispeak.org/wp-content/uploads/2016/11/CRC-Link-Milsoft-DisSPatch-MultiSpeak-4-1-6-Assertion.pdf)). The connector is the same code with no internet hop. Outbound webhooks keep the Standard Webhooks spec verbatim ([Standard Webhooks](https://raw.githubusercontent.com/standard-webhooks/standard-webhooks/main/spec/standard-webhooks.md)), but their default allow-list holds only internal destinations. OGC API Features plus GeoJSON and KML still give GIS staff a zero-partnership Esri path, but with one caveat. **ArcGIS Online is itself a cloud service.** For AGOL to refresh a Birdseye layer ([ArcGIS Online docs](https://doc.arcgis.com/en/arcgis-online/create-maps/set-refresh-interval-mv.htm)), Esri's cloud must reach the appliance inbound. That is the customer's decision to make. ArcGIS Pro and ArcGIS Enterprise on the LAN work without it (inference). Exports keep their DOE-417 and FEMA Category F shapes ([DOE-417](https://doe417.pnnl.gov/files/DOE-417_Form.pdf); [FEMA IS-1000](https://emilms.fema.gov/is_1000/groups/165.html)).

## Phones reach the server through the utility's own front door, and alerts ride the shift service

Phones on cellular must reach a server inside the utility. Three patterns do it without any SaaS:

- **(a) a DMZ reverse proxy** exposing only Keycloak and the API on 443;
- **(b) the utility's device VPN**;
- **(c) a carrier private network.**

Co-ops already use (b) and (c) for laptops in trucks. Absolute Secure Access (formerly NetMotion) describes rural co-op 4-County Electric's linemen keeping one connection all day on weak cellular ([Absolute case study](https://absolute.com/customers/case-studies/4-county-electric); vendor-reported). Verizon's Mobile Private Network keeps traffic off the public internet and can use the enterprise's own IP addressing ([Verizon MPN](https://www.verizon.com/business/products/networks/connectivity/mobile-private-network/); snippet). Oklahoma Electric Cooperative joined FirstNet for linemen during disasters ([FirstNet](https://beta.firstnet.gov/oklahoma-electric-cooperative-joins-firstnet-connect-lineman-during-disasters-and-emergencies); snippet only). NRTC, Southern Linc and Anterix signed agreements with Ericsson in 2024 to offer private LTE to co-ops on 900 MHz ([Ericsson](https://www.ericsson.com/en/press-releases/6/2024/ericsson-nrtc-southern-linc-and-anterix-ink-landmark-agreements)).

**Make (a) the supported baseline and run unchanged inside (b) or (c).** The deciding reason is mutual aid (inference). Visiting crews (X11) arrive on another utility's phones, outside the host's MDM and VPN. A DMZ proxy with DPoP-bound tokens and a time-limited enrolment code is the only path that works for them on day one of a storm. Pin the utility's own CA or SPKI, not a public CA, with a backup pin for rotation (inference). Where an MDM exists, the DPC can push a per-device client certificate silently with `installKeyPair()` ([Android DPC security](https://developer.android.com/work/dpc/security)). Optional mTLS then costs nothing, which also answers the pitch's original mTLS ask (D8). A self-hosted Headscale tailnet is a plausible VPN for a small co-op that has none. Tailscale's Android app supports an alternate coordination server ([Tailscale](https://tailscale.com/docs/how-to/set-up-custom-coordination-server?tab=android)), but **whether the client still reaches Tailscale-hosted DERP relays or log servers is unverified**. Until that is checked it cannot be called "no outside calls".

### Server-Sent Events from the foreground service replace FCM

FCM is not needed, because the alerts that matter arrive during a shift, and during a shift Birdseye already runs a microphone|location foreground service. Android's resource-limit table gives a process running a foreground service **Network = "No restrictions"** ([Android power details](https://developer.android.com/topic/performance/power/power-details)). The same page's device-state table says network is "Restricted during doze", and it does not say explicitly that an FGS overrides Doze. The practical evidence comes from ntfy. Its FCM-free build delivers "even when your phone is in doze mode", and this is "achieved with a foreground service"; its F-Droid build uses that instant delivery for every subscription ([ntfy docs](https://docs.ntfy.sh/subscribe/phone/)). Android also lists apps with a "technical dependency on another messaging service" and safety apps as acceptable reasons for the battery-optimisation exemption, and Play's restriction on that exemption does not apply to MDM-distributed apps ([Doze and App Standby](https://developer.android.com/training/monitoring-device-state/doze-standby)).

The design (inference) has the FGS hold one SSE stream to `/api/events/device`. It uses the same events outbox and `seq` IDs that feed the dashboards, so phones and browsers share one relay. The server sends a heartbeat every 25–60 s to outlive carrier NAT timeouts. The phone reconnects with jittered backoff and `Last-Event-ID` replay, so no alert is lost across a dead zone. Payloads stay content-free (`{"t":"sync"}` and an event type), and the phone pulls the alert over the authenticated API. That preserves APP-ALR-4's privacy intent while changing its transport. The connection must live in the FGS's own coroutine, not WorkManager, because Android 16 limits job execution even while an FGS runs ([Android power details](https://developer.android.com/topic/performance/power/power-details)). Off shift, nothing needs real-time delivery. The app syncs when opened, plus an optional WorkManager poll every 15 minutes or more that accepts Doze deferral. A self-hosted ntfy/UnifiedPush distributor is the fallback if a customer wants off-shift alerts ([UnifiedPush ntfy](https://unifiedpush.org/users/distributors/ntfy/)), at the cost of a second app on every phone.

Two things are unmeasured: the battery cost of the held connection on cellular, and whether OEM battery killers such as Samsung's still end the FGS. Both need a device test. MDM allow-listing is the usual mitigation (unverified).

### Distribution, attestation, location and maps without Google's servers

Managed Google Play private apps still store the APK on Google's servers. Without Play, the paths are:

- **MDM line-of-business push.** Intune without GMS says "Use Line-of-business app instead" ([Microsoft Learn](https://learn.microsoft.com/en-us/mem/intune/apps/manage-without-gms)). Intune supports direct LOB deployment only for fully managed and dedicated Android Enterprise devices ([Microsoft Learn LOB](https://learn.microsoft.com/th-th/mem/intune/apps/lob-apps-android); snippet).
- **Closed-network enrolment.** Workspace ONE enrols Android Enterprise devices "without the creation and assignment of a managed Google Play account", but "the only means of pushing apps is sideloading APKs" ([Bayton](https://bayton.org/blog/2019/08/vmware-ws1-uem-1908-supports-android-enterprise-enrolments-on-closed-networks-and-aosp-devices/)).

**Ship a signed APK for MDM LOB push as the primary channel.** Offer an on-premises updater (or a self-hosted F-Droid repo) only for customers without an MDM, and keep Managed Play as an option for those who accept it. Most co-op MDMs are themselves SaaS (Intune, Workspace ONE). The utility has already accepted that service, so Birdseye adds no new dependency by using it, but it must not require one (inference). The ML models now ship inside the APK or download from the appliance, not as a Play asset pack (T5.13).

Key attestation survives intact because chain verification is offline signature checking against pinned Google roots. The roots include a 2025 ECDSA root valid to 2035 and an ML-DSA-87 root valid from 2026-10-30, so pin both now. Google says to "send the certificates to a separate server that you trust for validation" ([Android key attestation](https://developer.android.com/privacy-and-security/security-key-attestation)). The **revocation list** is a plain JSON file at `android.googleapis.com/attestation/status` whose `Cache-Control` header sets how often to refresh it, and Google revokes keys "within several days of discovery" (same source). It enters by the egress poller or a signed import. The appliance warns when the list is older than about 7 days but still verifies (proposed policy). **Play Integrity is dropped from the on-premises flavour.** It needs Google's servers, and Intune lists it as unavailable without GMS ([Microsoft Learn](https://learn.microsoft.com/en-us/mem/intune/apps/manage-without-gms)). The key-attestation fields (`verifiedBootState`, `deviceLocked`, `osPatchLevel`, package and signing digest) become the local tamper signal.

One limit is outside Birdseye's control. Devices launching with Android 16 support only Remote Key Provisioning, whose short-lived certificates the phone OS renews from Google (same source). A utility that firewalls phones from Google entirely needs a device test of how long attestation keeps working. Whether Google's Kotlin verifier accepts an injected local status list is also unverified.

On the phone, the on-premises flavour must also remove:

- **Fused location.** It is part of Play services and runs only on GMS devices ([Microsoft Learn Xamarin](https://learn.microsoft.com/en-us/xamarin/android/platform/maps-and-location/location); snippet). Replace it with `LocationManager` `GPS_PROVIDER`, using GNSS time for evidence timestamps.
- **Unbundled ML Kit**, which downloads models on demand through Play services ([ML Kit](https://developers.google.com/ml-kit/tips/installation-paths)).
- **Firebase.** Crashlytics goes; crash reports post to the appliance instead (ACRA-style, unverified).

A Gradle dependency guard should fail the build if any `com.google.firebase` or `com.google.android.gms` artefact appears. Maps need no service: MapLibre with a local style, glyphs and sprites reads PMTiles cut on the appliance from an imported Protomaps/Planetiler build ([Protomaps docs](https://docs.protomaps.com/guide/getting-started)). Protomaps tiles are ODbL-licensed OSM data usable commercially with attribution ([Protomaps terms](https://protomaps.com/terms)). The OSM tile servers' policy forbids offline prefetch ([OSMF](https://operations.osmfoundation.org/policies/tiles/)).

## A signed bundle, a reference box and a witness make up the delivery model

### Packaging and updates without phone-home

Delivery is a **published bill of materials (BOM) and an installer, not vendor-shipped hardware at first**. The customer buys a Dell or Supermicro server on its own contract. A USB/ISO installer (bare metal, for the GPU box) or an OVA/qcow2 image (for VMware, Hyper-V or Proxmox shops) turns it into the appliance. Milsoft shows both sides of this. It usually deploys onto utility-provided servers or VMs, but ships its own Dell R640 when IVR telephony needs physical hardware ([Milsoft v66](https://www.milsoft.com/wp-content/uploads/2025/01/MilsoftComputerHardwareandSoftwareRequirementsV66.pdf)), so co-ops accept both. For two developers, drop-shipping adds inventory, RMA and supply-chain questionnaires, so keep it as a later option (inference).

Keep Docker Compose because the prototype already uses it, run it under a systemd unit, and wrap it in the `birdseye` CLI. Podman Quadlets fit RHEL and CIS shops well. If a customer demands them, generate them from the Compose file rather than maintaining both by hand (inference; Quadlet behaviour not fetched). Commercial and Kubernetes-centred air-gap tools exist. Replicated installs from one binary with an `.airgap` bundle and "does not check for new versions over the internet" ([Replicated](https://docs.replicated.com/enterprise/installing-embedded-air-gap)). Zarf is "the airgap native package manager for Kubernetes" ([Zarf FAQ](https://docs.zarf.dev/faq/)). But Replicated issues entitlements from a vendor SaaS portal, and both assume Kubernetes, so a small home-made bundle is cheaper. Hauler (Apache-2.0) is worth borrowing as a transport. It stores images and files as OCI artefacts and keeps cosign signatures and SBOMs verifiable before saving and after loading ([Hauler](https://github.com/hauler-dev/hauler)). Whether its CLI makes outbound calls is unverified.

Each release is a tarball containing:

- OCI images;
- the Compose files;
- Alembic migrations;
- a manifest of sha256 digests with a minimum from-version;
- a CycloneDX SBOM;
- a cosign signature, checked against a public key baked in at install.

Model weights travel as a separate signed artefact. The customer downloads the bundle on an internet-connected workstation or receives it on encrypted media, so **the appliance itself never fetches anything**.

`birdseye upgrade` runs these steps:

1. verifies the signature;
2. snapshots Postgres;
3. runs migrations once from a one-shot container under an advisory lock;
4. swaps image tags;
5. runs health checks;
6. rolls back on failure.

Migrations follow expand/contract across two releases, so N-1 code runs on the N schema and most rollbacks need only the old tags. Postgres major upgrades (18→19) are a separate `pg_upgrade --link` runbook with a full backup first. The cadence is a monthly security bundle, critical CVEs within 14 days, quarterly features, and support for N and N-1 only. A monthly bundle fits inside the **35-day patch-evaluation and 35-day apply-or-mitigate cycle** that NERC CIP-007 R2 imposes on customers who scope it ([NERC CIP-007-6](https://nerc.com/pa/stand/reliability%20standards/cip-007-6.pdf)). OS patches come from the customer's own apt/dnf mirror where one exists, or from an OS layer in the bundle.

Licensing is an **Ed25519-signed JSON licence file checked locally that fails soft**: a banner, never a storm-time lockout. The contrast matters to this buyer. Milsoft's licensing "requires the ability to connect to the Milsoft Licensing endpoint at https://milsoft.prod.sentinelcloud.com/" ([Milsoft v66](https://www.milsoft.com/wp-content/uploads/2025/01/MilsoftComputerHardwareandSoftwareRequirementsV66.pdf)), which a no-outside-services buyer would block. Telemetry is off and absent, not merely off by default. Mattermost's air-gap guide shows what happens otherwise: telemetry "is enabled by default" and needs a page of phone-home features to disable ([Mattermost](https://docs.mattermost.com/deployment-guide/air-gapped-operations/disable-phone-home-features)). The React dashboard loads no external fonts or CDNs.

### High availability is three tiers, and the storm risk is the building

99.9% monthly availability allows about 43.8 minutes of downtime a month. A single well-run box can meet that in ordinary months, but not in a storm that takes out the building's power or WAN. Automatic Postgres failover needs **three voters**. Patroni cannot fail over without etcd quorum, so the common two-database-node layout adds an etcd-only witness ([EDB](https://www.enterprisedb.com/blog/dos-donts-postgres-high-availability-pt-3-tools-rules); [Leschenko](https://www.vitaliy.org/en/post/postgresql-ha-cluster-patroni-etcd); secondary sources). pg_auto_failover's two-node-plus-monitor mode is simpler, but if the standby fails it "disables failover, since the standby might get arbitrarily far behind" ([pg_auto_failover docs](https://pg-auto-failover.readthedocs.io/en/main/architecture.html)). CloudNativePG needs Kubernetes and is excluded.

| Tier | Shape | Meets | Notes |
|---|---|---|---|
| **0. Single box** (small co-op default) | One node on UPS and generator circuit; WAL archived every ≤60 s plus full/differential backups to a second disk and a NAS; SeaweedFS copied to the NAS hourly | RPO 15 min; RTO 4 h if spare hardware or a VM host exists | Availability is bounded by the building's power and WAN |
| **1. Pair + witness** (the 99.9% storm target) | Two identical nodes (GPU on both, or on one with CPU-degraded AI on the other); Patroni with 3-member etcd, third member a VM on the existing hypervisor or a mini-PC; keepalived/HAProxy virtual IP; synchronous replication; SeaweedFS replicated | RPO ≈ 0 with both nodes up | Installer pre-configures it; never hand-built per site |
| **2. Two sites** | Second node and witness at a substation, warehouse or partner co-op over the utility's own fibre or microwave | Survives loss of HQ | Mutual-aid pairing (co-op A hosts B's standby) is a plausible co-op-native pattern; no example found |

Three refinements matter more than the tier choice (inference):

- **Write the storm SLO on what crews and the EOC need**: "dashboard reachable from the EOC" and "no data loss". Per-request uptime is the wrong target, because phones are offline-first, so a two-hour server outage delays dashboards but loses no reports.
- **Size the UPS for 15–30 minutes**, and have NUT shut down the standby before the primary.
- **Include a `birdseye preflight` command.** It checks restore, replica lag, GPU, disk and certificate expiry before storm season.

Backup tooling (pgBackRest or equivalent) was not researched in either round, so verify it before quoting RPO figures. No utility after-action report quantifying on-premises server outages in hurricanes was found.

### Sizing and cost on the customer's hardware

| Item | Figure | Source / status |
|---|---|---|
| Co-op load (50 crews) | ~8 audio-hours/day at ~20 × 30 s notes per crew; peak hour 5–8 audio-hours under heavier assumptions | Design guesses; ask pilots (M13) |
| One 24 GB GPU capacity | Parakeet 80–239× real time (~5.2 GB); Whisper turbo 34–41× (~2.2 GB); 8B vLLM ~850–950 tok/s on A10 | [E2E](https://www.e2enetworks.com/blog/benchmarking-asr-models-nvidia-l4-parakeet-whisper-nemotron.md); [TrueFoundry](https://www.truefoundry.com/blog/vllm-benchmark) (summary) |
| NVIDIA L4 (rack, passive, 72 W) | ~$2,000–3,000 third-party; **$6,999** in Dell's T560 configurator | [NVIDIA](https://www.nvidia.com/en-zz/data-center/l4/); [Jarvislabs](https://jarvislabs.ai/blog/l4-gpu-price); [Dell](https://www.dell.com/en-us/shop/dell-poweredge-servers/new-poweredge-t560-tower-server/spd/poweredge-t560/pe_t560_16828_vi_vp) (page not fetched) |
| RTX PRO 4000 Blackwell 24 GB (tower, active) | $2,699.99 (Nov 2026 low), $3,049.99 Newegg, ~$3,537 Insight | [trackpin](https://trackpin.co/p/B0GKZ64H83); [Newegg](https://www.newegg.com/p/pl?d=nvidia+rtx+pro+4000+blackwell+24gb); [Insight](https://prod-b2b.insight.com/en_US/shop/product/VCNRTXPRO4000B-PB/pny%20technologies/VCNRTXPRO4000B-PB/NVIDIA-RTX-PRO-4000-Blackwell-graphics-card-RTX-PRO-4000-Blackwell-24-GB/) |
| Reference node | 16–24-core CPU, 128 GB ECC, 2 × 960 GB NVMe RAID1, 4 × 4–8 TB for objects, dual PSU, BMC, TPM 2.0, one GPU | Proposed BOM |
| Node cost | **$12k–20k** with a third-party GPU; $20k–30k if the GPU is bought through Dell | Inference from reseller guides ([aloinfousa](https://www.aloinfousa.com/pages/dell-poweredge-server-price-guide-2026)); get quotes |
| Tier 1 hardware | **~$25k–50k** (two nodes + witness) | Inference |
| Power per node | ~250–500 W; ~$350–500/yr at $0.10–0.14/kWh | Inference |
| Reference floor co-ops already buy | 12-core Xeon, 32 GB RAM, RAID1 SSD, Windows/SQL Server | [Milsoft v66](https://www.milsoft.com/wp-content/uploads/2025/01/MilsoftComputerHardwareandSoftwareRequirementsV66.pdf) |
| Vendor monthly cost | SBOM, signing, CIS scan automated in CI at near-zero cost; **1–3 developer-days a month** for the patch cadence | Inference |

Offer a tower SKU with the actively cooled RTX PRO card for co-ops without a rack, and a 2U SKU with the L4. A passive L4 in a tower without GPU-rated airflow risks overheating (inference). The RTX PRO's driver EULA for server use is unverified.

A **CPU-only "lite" tier** is possible for STT. On an 8-thread desktop CPU, faster-whisper int8 ran Whisper *small* at about 7.6× real time, or 15× batched ([faster-whisper README](https://github.com/SYSTRAN/faster-whisper)). An 8B extractor on CPU, however, would back up during a storm. Lite should use a 1–4B model or rules-first extraction, be sold as lower accuracy, and be benchmarked before it is offered.

### Support without remote access

Support works without remote access. The appliance carries Prometheus, Loki and Grafana with dashboards for:

- queue depth and age per class;
- STT and LLM latency;
- GPU memory and temperature;
- replica lag and backup age;
- Object Lock health;
- UPS state;
- certificate expiry.

Alerts go through the customer's own SMTP or SMS gateway. `birdseye support-bundle` collects logs, metric snapshots, versions and secret-stripped config. It drops fields tagged `pii`, `location` or `audio_ref`, shows the customer the contents, and produces a file the customer sends by their own channel. Live help is a screen-share the customer hosts. Alternatively, the vendor joins as a named, MFA-authenticated, recorded guest in the customer's own privileged-access tool. Milsoft's hosted products depend on a customer-maintained IPsec VPN ([Milsoft v66](https://www.milsoft.com/wp-content/uploads/2025/01/MilsoftComputerHardwareandSoftwareRequirementsV66.pdf)). Birdseye's selling point is that **the vendor has no standing access at all**. With two developers, publish business-hours support plus a paid best-effort storm on-call. The support bundle is the main diagnostic tool, so build it early.

## Trust roots move in-house: evidence, identity and certificates

### Evidence integrity

The hosted design anchored the audit chain in a separate AWS account with Object Lock and timestamped anchors with freeTSA ([26-tamper-evident-audit-log.md](/Users/ovation/Projects/asr-feature-research/docs/feature-research/26-tamper-evident-audit-log.md)). Both are outside services. The replacement has four layers:

1. **SeaweedFS Object Lock in compliance mode** for the evidence bucket. SeaweedFS documents that in this mode "objects cannot be deleted or modified by any user, including the root user". It requires versioning and enabling at bucket creation ([SeaweedFS wiki](https://github.com/seaweedfs/seaweedfs/wiki/S3-Object-Lock-and-Retention)). Garage has neither versioning nor Object Lock ([Garage S3 compatibility](https://garagehq.deuxfleurs.fr/documentation/reference-manual/s3-compatibility/)), and MinIO's repository was archived on 25 April 2026 ([minio/minio](https://github.com/minio/minio)).
2. **The existing Postgres hash chain**, with checkpoint rows every 15 minutes carrying the chain head and a Merkle root over new evidence hashes.
3. **A local RFC 3161 time-stamp** on each checkpoint, from a TSA on the appliance. Its key lives in the TPM or a USB HSM, and the clock is synced to the utility's GPS-disciplined NTP.
4. **Signed daily anchors exported outside the appliance's control**: emailed internally to the records officer or printed, and written monthly with the evidence delta to WORM optical or LTO-WORM media or to a partner co-op.

The layers exist because the "root user" clause holds only at the S3 API. Anyone with shell or disk access can still destroy volumes, so the external anchors are what make tampering *detectable* (inference). A local TSA proves ordering and integrity relative to the utility's own key, not third-party trusted time. If a customer wants third-party time, a public TSA can be reached through the proxy as an opt-in. OpenSSL `ts`, uts-server and the HSM products were not verified this session. Every per-WorkOrder evidence pack (X14) includes the covering anchor and TSA token, plus an open-source stand-alone verifier.

### Identity and certificates

Keycloak federates on-premises Active Directory over LDAP in read-only mode, with group-to-role mappers. It supports TOTP and WebAuthn natively, with no cloud IdP ([Keycloak admin guide](https://www.keycloak.org/docs/latest/server_admin/); **not fetched this session**). Field crews enrol by QR at the depot and get device-bound offline tokens plus a phone PIN or biometric, never interactive MFA in a bucket truck. Dispatchers and administrators use FIDO2 keys. Crews without AD accounts and mutual-aid contractors get Keycloak-local, time-boxed "storm guest" accounts.

Entra-only shops raise a question the spec currently assumes away. Brokering to the customer's own Entra or Okta tenant (APP-AUTH-1, SRV-SEC-1) and SCIM from it (SRV-SEC-2) depend on the customer's cloud. That is the customer's choice to allow, but Birdseye must not need it. An inbound SCIM push from Entra would also require the cloud to reach the appliance (inference). For AD shops, an LDAP periodic sync is the local way to hit the 15-minute deprovisioning target. Its timing in Keycloak is unverified.

TLS comes from the customer's AD Certificate Services or a bundled step-ca. Phones receive the trust anchor and pin through MDM managed configuration (inference).

### Security pack and network placement

The security pack the buyer will ask for can be generated in CI:

- a CycloneDX SBOM per release;
- cosign signatures and a written verification procedure;
- a CIS Level 1 scan;
- a VEX statement;
- a **per-release baseline manifest** of packages, ports and services that customers can diff for CIP-010 change tickets;
- the egress statement below.

Advise placing Birdseye on the corporate network or in the DMZ, outside any Electronic Security Perimeter, with OMS and SCADA links one-way or read-only. That keeps it out of CIP-005/007/010 scope at most utilities (inference). NERC CIP binds registered entities, not vendors. CIP-013 plans still ask vendors about integrity, authenticity and remote-access coordination ([NERC CIP-013 implementation plan](https://nercstg.nerc.com:443/pa/Stand/Project201903_Cyber%20Security%20Supply%20Chain%20Risks/2019-03_Implementation_Plan_clean_10072020.pdf); search summary).

## The network egress statement lists no required connection

This table is the one-page statement to hand to buyers. The default install opens **no outbound connection to the internet**. Everything else is customer-internal, an opt-in through the customer's proxy, or an offline import.

| # | Connection | Direction and endpoint | Required? | Default | Without it |
|---|---|---|---|---|---|
| 1 | Phones and dashboards → appliance | Inbound 443 to DMZ proxy (`/auth`, `/api`, SSE), or via VPN/APN | **Yes (internal)** | On | — |
| 2 | Appliance → customer AD/LDAP, SMTP, SMS gateway, NTP, syslog/SIEM, OMS (MultiSpeak), GIS, internal webhook targets | Outbound to customer-internal hosts only | Per feature | Configured at install | Feature off; local Keycloak users |
| 3 | Appliance → Google `android.googleapis.com/attestation/status` and `/root` | Outbound via customer proxy, daily | **No** | Off; signed import instead | Verify against last imported list; warn when >7 days old |
| 4 | Appliance → NWS `api.weather.gov` alerts | Outbound via customer proxy | **No** | Off | Weather layer hidden or from manual import |
| 5 | Appliance → public RFC 3161 TSA | Outbound via proxy | **No** | Off | Local TSA plus exported anchors |
| 6 | Appliance → OS package mirror | To customer's internal mirror | No | Customer choice | OS layer in the monthly bundle |
| 7 | Vendor updates, model weights, licence file | **None from appliance**: workstation download or encrypted media, then signed import | — | — | — |
| 8 | Basemap (Protomaps/Planetiler from Geofabrik extract), NAIP imagery, critical-load datasets (EIA, NCES, USGS, CMS), Sentinel-2 for X15 | Signed offline data packs | No | Imported at install, refreshed quarterly | OSM-only basemap; layer shows its date |
| 9 | Phone app → anything but the appliance | **None** (no Firebase, FCM, Play Integrity, Fused Location, unbundled ML Kit, Crashlytics, external tiles) | — | Enforced by Gradle guard and an egress test | — |
| 10 | Outside Birdseye's control | Phone OS ↔ Google (updates, RKP, connectivity checks), carrier A-GPS, SaaS MDM, ArcGIS Online pulling OGC layers | Customer's platform | — | Customer's existing decision |

Row 10 is the honest edge of the claim. A GMS phone still talks to Google at the operating-system level, and a SaaS MDM is a service the utility already chose. Birdseye can promise that **its own server and app make no outside calls**, and it should verify that claim on a firewalled test device by watching for blocked DNS lookups.

## What changes in the prototype and which spec rows now conflict

### Keep, replace or add relative to the prototype

| Prototype piece | Verdict | Reason |
|---|---|---|
| FastAPI | **Keep** | Same modular monolith; add SSE for phones |
| Postgres 18 + PostGIS with RLS | **Keep** | Extend RLS to role × territory × work function; FORCE RLS; `SET LOCAL` |
| Procrastinate | **Keep** | Per-class queues; check NOTIFY behaviour |
| Garage S3 | **Replace** with SeaweedFS | No versioning or Object Lock |
| Keycloak with DPoP | **Keep** | Add AD/LDAP federation, MFA policy, storm-guest flow; key attestation against a mirrored revocation list |
| Docker Compose | **Keep** | Becomes the product's packaging, wrapped by `birdseye` CLI, signed bundles, hardened host |
| Android T5.15 (Firebase and FCM) | **Replace** | FGS-held SSE with `Last-Event-ID`; off-shift sync on open or poll |
| Android T5.14 (Play Integrity) | **Drop** in on-premises flavour | Use key-attestation fields |
| Android T5.13 (Managed Play, Play App Signing, install-time asset pack) | **Replace as default** | MDM LOB APK signed with the vendor's own key; models in APK or from appliance; Managed Play optional |
| Fused Location (APP-PLT-4) | **Replace** | `LocationManager` `GPS_PROVIDER` |
| — | **Add** | PgBouncer, DMZ proxy, local CA, Martin and PMTiles builder, import service, local TSA and anchor exporter, observability stack, Patroni/etcd for tier 1, support bundle, offline licence |

### Spec rows that conflict with the on-premises rule

| Item | Current text | Conflict | Proposed restatement |
|---|---|---|---|
| **SRV-OPS-3** | Compose for small sites, Kubernetes for large, "in the customer's data center or a government cloud region" | Government cloud is an outside host; Kubernetes is an operating burden | "Runs on customer-owned hardware or VMs as a signed Compose appliance; Helm chart only when an IOU requires it" |
| **SRV-OPS-1/2** | 99.9%, RPO 15 min, RTO 4 h | The vendor no longer runs the hardware | Tiered: tier 0 meets RPO/RTO; tier 1/2 meets 99.9%; storm SLO stated as EOC reachability and no data loss |
| **SRV-ASR-1** | STT "on premises or in the customer's cloud boundary" | Cloud boundary no longer allowed | "On the customer's premises"; no hosted adapter ships |
| **APP-ALR-4 / SRV-TRI-4 / T6.15 deps** | Content-free push via FCM (T5.15) | FCM is a Google service | Content-free events over the FGS SSE stream; test on the event payload |
| **T5.14** | Play Integrity verdict | Needs Google servers | Removed; attestation fields flag `integrity_weak` |
| **T5.3** | Revocation list from Google | Live fetch | Mirrored list via proxy or import, with staleness policy |
| **T5.13, T6.30, D3, APP-PLT-3, OPS-REL-2, D10** | Private listings on Managed Play; apps reach phones only via Play, ABM or MDM | Play hosts the APK; Play asset packs | MDM LOB APK primary; on-premises updater only where no MDM exists (needs "install unknown apps", so D10 must allow it); store listings optional |
| **APP-PLT-4** | Names Fused Location | Play services dependency | Platform `LocationManager` only |
| **T6.46 / doc 26 / threat model 11 §7.6** | Hourly anchors to AWS S3 Object Lock in a separate account, KMS-signed, freeTSA | AWS, KMS and public TSA are outside services | Local TSA, TPM/HSM key, daily exported anchors, monthly WORM media |
| **T5.9** | Production domain and CA | Public DNS and CA optional | Customer PKI; pin customer CA |
| **APP-AUTH-1, SRV-SEC-1/2, T6.42** | Brokered sign-in tested against Entra ID or Okta; SCIM | Cloud IdP | AD/LDAP federation primary; cloud IdP brokering only at the customer's choice |
| **OPS-DATA-1, X15, WEB-2 weather** | Nightly loaders of public data; Sentinel-2 imagery | Internet fetches | Signed data packs; NWS via optional proxy |
| **T6.2, T6.7, T6.23 marked [EXT] for outside accounts** | Need STT account, CI remote, data sources | STT account no longer needed | T6.2 needs only model weights; T6.7's in-app update check points at the appliance |
| **SRV-SEC-8** | SOC 2 Type II after first paid pilot | The vendor no longer holds customer data | Lead with the security pack (SBOM, signing, CIS scan, baseline manifest, IEC 62443-4-1 evidence); SOC 2 only if an IOU asks |

## Open decisions and measurements

| # | Item | Why it matters | How to close it |
|---|---|---|---|
| D1 | Confirm the on-premises-only model and restate the rows above | Spec and tickets must agree before T5.13–T5.15 and T6.46 are built | Team decision, recorded like D1–D14 |
| D2 | Compose vs Quadlets; Ubuntu LTS vs RHEL-family as reference host | One supported runtime only | Ask the first two pilots what their IT runs |
| D3 | Patroni + etcd vs pg_auto_failover for tier 1 | Failover behaviour and what customers must back up | Spike both in the installer; Patroni docs not yet read |
| D4 | Ship hardware or publish a BOM | Capital, RMA, CIP-013 questionnaires | Start with BOM; revisit after five installs |
| D5 | Whether visiting mutual-aid phones use the DMZ path | Decides whether a public-facing proxy is mandatory | Ask pilots how visiting crews reach host systems today |
| D6 | Cloud IdP brokering and SCIM policy for Entra-only shops | Affects SRV-SEC-1/2 | Survey pilots' directory setups |
| M1 | Battery cost of an FGS-held SSE connection with heartbeats on cellular; OEM FGS kills | Alerts depend on it | Shift-length test on the field-device models |
| M2 | Procrastinate NOTIFY per insert; burst load test at co-op and IOU scale | Commit serialisation | Read its trigger; load-test through PgBouncer |
| M3 | Parakeet + 8B vLLM co-resident on one 24 GB card under a storm burst; SRV-TRI-2 end to end | The sizing claim | Load test on an L4 and an RTX PRO 4000 |
| M4 | CPU-only STT and 1–4B extraction throughput | Whether a lite tier exists | Benchmark on a 16–32-core box |
| M5 | Parakeet vs Whisper turbo on labelled field noise, with pole-ID exact match | SRV-ASR-2 is the pitch's main claim | `evals/` field-noise sets (T6.31) |
| M6 | SeaweedFS Object Lock conformance and replication; backup and restore with pgBackRest or equivalent | Evidence integrity and RPO | CI conformance test; restore drill |
| M7 | Attestation on RKP devices cut off from Google; Kotlin verifier with an injected list | Enrolment could fail in closed networks | Device test; read the library API |
| M8 | Egress test of the on-premises APK and appliance (Headscale client too) | Proves the egress statement | Firewalled lab with DNS logging |
| M9 | Real configured quotes for both node SKUs and the witness | Cost figures are inference | Dell/Supermicro quotes |
| M10 | MultiSpeak versions in current NISC and Milsoft releases | OMS adapter scope | Ask pilots and vendors |
| M11 | Real storm-day volume per crew | All sizing rests on guesses | Pilot data; storm drill (X10) |

## Conclusion

The on-premises rule changes Birdseye's delivery model far more than its software. The application layers chosen for a hosted product are FastAPI, one Postgres doing queue, audit and geodata, per-class queues and small self-hosted models. They turn out to be exactly what an appliance needs, because each one avoids a service the customer would otherwise have to run. The real work moves to the edges. The release pipeline must produce signed, self-verifying bundles. The phone must stop leaning on Google for push, integrity, location and distribution. And the evidence story must move its trust anchor from an AWS account to the utility's own records officer. That last change is an upgrade rather than a compromise for this buyer: "the vendor holds nothing and can reach nothing" is easier to defend in a CIP-013 questionnaire than any subprocessor list.

The new risk is concentration. With no vendor cloud to absorb a storm, availability now depends on the customer's building, power and WAN, and on two developers diagnosing problems through support bundles instead of shells. That makes the pair-plus-witness tier, a tested restore and a good support bundle part of the product, not optional extras. It also makes the storm drill a sales instrument. A co-op that watches its own box survive a simulated storm, with phones holding their queues through a pulled power cord, has seen the strongest proof this architecture can give. Until M1, M3 and M5 are measured, every capacity and accuracy number above remains a plan built on published benchmarks, not a Birdseye result.
