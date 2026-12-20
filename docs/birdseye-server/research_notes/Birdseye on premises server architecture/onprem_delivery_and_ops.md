# Birdseye fully on-premises delivery and operations: packaging, offline updates, HA, WORM, identity, support, hardware, security

Scope: how a two-developer vendor can package, run, update and support Birdseye entirely inside a US co-op's or municipal utility's own network, with no vendor-hosted or outside server-side services and no default vendor remote access. This builds on the hosted-first notes in `research_notes/Birdseye server architecture/` (backend_core_stack.md §5 on object storage, ai_pipeline_serving.md §2 on GPU throughput, deployment_and_compliance.md §5–7) and does not repeat them.

**Recommended model, in one paragraph (inference, argued below).** Ship a **customer-owned, vendor-specified "reference appliance"**: one hardened Linux host (Ubuntu LTS or RHEL-compatible, CIS-benchmarked) running the whole stack as **Podman Quadlets or Docker Compose, not Kubernetes**, delivered as a **signed, versioned offline update bundle** (OCI image tarball + migrations + manifest + SBOM, cosign-signed) applied by one `birdseye upgrade` command. Do not drop-ship your own hardware at first. Publish a bill of materials (tower or 2U server, one 24 GB GPU), let the co-op buy it on its own Dell/Supermicro contract (as Milsoft does for most of its software, but unlike Milsoft, which ships its own Dell R640 for IVR telephony). For 99.9% during storms, the tier above the single box is **two identical boxes plus a small witness** (Postgres primary/standby via Patroni with a 3-member etcd, or pg_auto_failover), one ideally at a second site (substation, warehouse, or partner co-op), with nightly offline backups. Support works without remote access: bundled Prometheus/Grafana/Loki, a one-command redacted support bundle the customer reviews and sends, and scheduled screen-share sessions the customer drives.

---

## 1. Packaging: single-VM appliance vs k3s vs hardened OS image vs vendor-shipped physical appliance; what comparable vendors do

### Takeaway
Utility incumbents ship **Windows software onto customer-provided servers or VMs (VMware), single server for small utilities**, and still phone home for licensing. On-prem-first open products ship either a **single-host Docker Compose / tarball** (Sentry, Mattermost) or a Kubernetes path for larger shops. For two developers and IT-light co-ops, a single-host Compose/Quadlet stack on a vendor-specified Linux VM or bare-metal box is the best fit. k3s/Zarf/Replicated add a layer the team must support. A vendor-shipped physical appliance gives the best GPU and driver control but adds logistics, RMA, warranty and import-to-asset-register work. Use it later, as an option.

### Cited Findings
- **Milsoft (largest co-op OMS/engineering vendor), Hardware & Software Requirements v66 (Jan 2025):**
  - "Most small utilities can fit all Milsoft® applications on a single server" (models under 100,000 elements).
  - Single-server minimum: 12-core Xeon ≥3.0 GHz, 16 GB RAM (32 GB recommended), RAID1 or better, SSD recommended. Windows Server 2019/2022 Standard, SQL Server 2019/2022 Standard Core licence.
  - VMs supported: "For Virtual Machines, we currently test using VMware® vSphere™ 7+". Milsoft also advises sizing VMs at 110–125% of physical CPU and reserving resources rather than allocating them dynamically.
  - Large utilities (650,001+ elements) get a tailored 4-server layout (dedicated SQL, 2 app servers, a DMZ server).
  - Licensing phones home: the Rights Management System "requires the ability to connect to the Milsoft Licensing endpoint at https://milsoft.prod.sentinelcloud.com/". The Sentinel Cloud Plugin "requires bidirectional communication … across port 443".
  - Hardware: "Milsoft normally supplies a Dell® R640™ for a physical on-site IVR server if your IVR configuration requires physical telephony", but will deploy to a utility-provided VM otherwise.
  - Milsoft's hosted iXp (CIS/FMS/WMS) needs "a constant LAN-to-LAN IPsec VPN connection".
  — [Milsoft Hardware and Software Requirements v66 (PDF)](https://www.milsoft.com/wp-content/uploads/2025/01/MilsoftComputerHardwareandSoftwareRequirementsV66.pdf)
- An earlier Milsoft document says the customer must connect its OMS server to a Milsoft Mobile hosted server in Microsoft Azure via hardware VPN or reverse proxy. — [Milsoft requirements v64 (search snippet)](https://www.milsoft.com/wp-content/uploads/2024/05/MilsoftComputerHardwareandSoftwareRequirementsV64.pdf) **[snippet only; v66 not checked for this line]**
- **Mattermost** has a full "Air-Gapped Operations" doc set. It recommends the tarball install as "the simplest installation method for air-gapped environments", covers mirroring registries (Docker Registry/Harbor) and OS packages (Aptly/debmirror), side-loading the mobile apps, and an offline documentation bundle from v12.1. — [Mattermost: Deploy in air-gapped environments](https://docs.mattermost.com/deployment-guide/deployment-scenarios/air-gapped-deployment); [Mattermost: mirror package repositories](https://docs.mattermost.com/deployment-guide/air-gapped-operations/mirror-package-repositories); [Mattermost air-gapped quick-start runbook](https://docs.mattermost.com/deployment-guide/air-gapped-operations/quick-start-runbook)
- **Sentry self-hosted** ships as Docker Compose (minimum 4 cores / 16 GB RAM) with community-only support. — [Sentry self-hosted docs](https://docs.sentry.io/server/) (from prior notes, deployment_and_compliance.md §5)
- **Replicated Embedded Cluster** (commercial) installs a vendor app plus Kubernetes onto a bare VM from one binary: `sudo ./APP_SLUG install --license license.yaml --airgap-bundle APP_SLUG.airgap`. An air-gapped instance "requires an air gap bundle for each update and does not check for new versions over the internet". Licences carry entitlement flags (Embedded Cluster Enabled, Airgap Download Enabled) set in Replicated's vendor portal. — [Replicated: Air gap installation with Embedded Cluster](https://docs.replicated.com/enterprise/installing-embedded-air-gap); [Replicated: built-in licence fields](https://docs.replicated.com/vendor/licenses-using-builtin-fields)
- **Zarf** (Apache-2.0) is "the airgap native package manager for Kubernetes". It can stand up K3s on Linux, and the FAQ says it is not strictly Kubernetes-only. — [Zarf FAQ](https://docs.zarf.dev/faq/); [zarf-dev/zarf](https://github.com/zarf-dev/zarf)
- **Hauler** (Rancher Government, Apache-2.0) packages images, charts and files as OCI artefacts into a single store. It serves them from an embedded registry/fileserver and keeps signatures, attestations and SBOMs with each artefact for verification before save and after load (cosign). — [hauler-dev/hauler](https://github.com/hauler-dev/hauler); [Rancher Government Hauler docs](https://rancherfederal.github.io/hauler-docs/docs/next/intro)

### Inferences
- **Every incumbent found ships software onto the utility's own VMware/Windows estate.** Co-op IT staff therefore know how to run "a VM the vendor specifies" but not Kubernetes. Offer two install targets from day one: (a) an **OVA/qcow2 VM image** for VMware/Hyper-V/Proxmox shops (no GPU, or with GPU passthrough), and (b) a **bare-metal ISO/kickstart** for the GPU box. Both run the same Quadlet/Compose stack.
- **Podman Quadlets vs Docker Compose:** Quadlets make each container a systemd unit (journald logs, auto-restart, ordering, no daemon). They fit RHEL-family hosts and CIS hardening, and Podman is daemonless and rootless-capable. Compose is more familiar and simpler to document. Either works. Pick one and generate the other from it, never support both by hand. [inference; Quadlet/systemd behaviour from Podman docs, not fetched this session]
- **k3s / Zarf / Replicated:** these pay off when customers already run Kubernetes (some IOUs) or when the vendor has many components. For a modular monolith plus about 8 containers, Kubernetes adds etcd/containerd/CNI upgrade and debugging work that two developers would own at every site. Replicated is a paid SaaS vendor portal. The vendor-side portal is outside the customer's network, so air-gapped customers never contact it, but its licence entitlements are issued from it. Its pricing was not found in this session. Recommendation: **no Kubernetes for co-ops**. Keep a Helm chart only as a later IOU option.
- **Hardened immutable OS (Ubuntu Core, Flatcar, Talos):** atomic OS updates and rollback are attractive. However, NVIDIA driver/CUDA support on Flatcar/Talos needs system extensions, co-op IT and auditors expect a mainstream distro with a CIS benchmark, and Talos implies Kubernetes. A mainstream LTS distro (Ubuntu 24.04 LTS or RHEL/Rocky/Alma 9/10) with CIS Level 1 hardening and a vendor-pinned NVIDIA driver is the lower-risk choice. [inference; not verified against those projects' GPU docs this session]
- **Vendor-shipped physical appliance:** best for repeatability (identical hardware, pre-validated GPU driver, golden image) and the "it just works" message for IT-light co-ops. Milsoft already ships Dell R640s where telephony needs it, so co-ops accept vendor-supplied boxes. Costs for a two-person team: capital tied up in inventory, shipping, warranty/RMA coordination, and becoming a hardware reseller (sales tax, supply-chain questionnaires under CIP-013 at larger customers). Middle path: a **published BOM with a Dell/Supermicro SKU** that the customer orders, plus a USB installer that turns it into the appliance in under an hour.

### Gaps
- No public install docs found for Survalent, NISC (on-prem iVUE), Schneider ADMS/ArcFM or AVEVA PI regarding packaging and phone-home. Only Milsoft was verified. GitLab self-managed offline-install docs were not fetched this session.
- Replicated pricing and any telemetry its air-gapped installer sends (it sends none online, per docs) were not verified in source.
- Zarf's own telemetry behaviour was not stated in the docs read. Verify in source before relying on it.

---

## 2. Air-gapped / no-phone-home updates: offline bundles, signing, migrations, rollback

### Takeaway
Build your own small bundle format with standard tools rather than adopting a platform. Each release is a tarball of OCI images (`skopeo`/`podman save` or a Hauler store) plus Compose/Quadlet files, Alembic migrations, a manifest with digests, a CycloneDX/SPDX SBOM and a cosign signature. The upgrade command verifies the signature, takes a Postgres snapshot, runs migrations once in a "migrate" container, swaps image tags and health-checks. On failure it rolls back to the snapshot. Use only expand/contract migrations so N-1 code runs on the N schema.

### Cited Findings
- Hauler stores images, charts and files as OCI artefacts, serves them from an embedded registry, and keeps signatures, attestations and SBOMs verifiable before saving and after loading (cosign). Licence Apache-2.0; v2.x current. — [hauler-dev/hauler](https://github.com/hauler-dev/hauler)
- Replicated's air-gapped model: every update is a new `.airgap` bundle that the customer uploads; there is no version check over the internet. — [Replicated docs](https://docs.replicated.com/enterprise/installing-embedded-air-gap)
- Mattermost's air-gapped guide calls for a private registry and OS package mirrors inside the enclave (Docker Registry or Harbor; Aptly or debmirror) and side-loaded mobile apps. Telemetry "is enabled by default for all Mattermost deployments" and must be turned off in the System Console, and in-product notices need internet access and can be disabled. — [Mattermost air-gapped deployment](https://docs.mattermost.com/deployment-guide/deployment-scenarios/air-gapped-deployment); [Mattermost: disable phone-home features](https://docs.mattermost.com/deployment-guide/air-gapped-operations/disable-phone-home-features); [Mattermost telemetry](https://docs.mattermost.com/administration-guide/manage/telemetry.html)
- Zarf and Hauler are both Apache-2.0. Zarf targets Kubernetes deployment; Hauler is artefact transport only (no deploy logic). — [Zarf FAQ](https://docs.zarf.dev/faq/); [hauler-dev/hauler](https://github.com/hauler-dev/hauler); comparison blog [pistack.xyz, Dec 2026](https://www.pistack.xyz/posts/2026-12-08-air-gapped-kubernetes-zarf-hauler-harbor-guide/) (secondary)

### Inferences
- **Bundle contents (proposal):** `birdseye-<ver>.tar` = `images/` (OCI layout), `deploy/` (Quadlet or Compose plus env templates), `migrations/` (Alembic), `models/` (Parakeet/Whisper/LLM weights, shipped separately because of size, about 5–20 GB, with their own hash), `sbom.cdx.json`, `manifest.json` (all sha256 digests, min-from-version), `manifest.json.sig` (cosign with a vendor key; public key baked into the appliance at install). Delivery: customer downloads from a vendor portal on an internet-connected workstation, or receives an encrypted USB. The appliance never fetches anything.
- **Migrations:**
  - Expand → deploy → contract across two releases, so N and N-1 code both run on the schema.
  - Never use destructive DDL in the same release that stops using a column.
  - Run migrations from a one-shot container under an advisory lock.
  - For PostGIS/Postgres major upgrades (e.g., 18→19), use a separate, rarely-run, documented `pg_upgrade --link` procedure with a full backup first, not part of routine updates.
- **Rollback:** Postgres-level rollback means restoring the pre-upgrade snapshot. With pgBackRest or a filesystem/LVM/ZFS snapshot taken by the upgrade script, RTO is minutes. Because of expand/contract, most rollbacks only need the previous image tags, with no database restore.
- **Support window:** support only N and N-1 minor versions and require stepping through each major version. Ship at most monthly security bundles plus quarterly feature bundles. This matches the CIP-007 35-day patch-evaluation rhythm some customers will run (see §8).
- **No licence phone-home:** use an offline signed licence file (Ed25519-signed JSON with customer, expiry, seat count), checked locally. Fail soft: a warning banner, never a storm-time lockout. Contrast Milsoft's mandatory Sentinel cloud licensing endpoint (§1), which a no-outside-services buyer would block.
- **OS patches:** the customer's own WSUS-equivalent for Linux (a local apt/dnf mirror, or Ubuntu Pro/Landscape on-prem, RHEL Satellite) or a vendor-curated OS package set inside the bundle. Prefer the customer's mirror where one exists; otherwise ship a monthly OS-patch layer.

### Gaps
- Not verified: whether Zarf or Hauler CLIs make any outbound calls (update checks, telemetry) by default. Read the source before recommending them.
- No source found on how utility vendors (Milsoft, Survalent) deliver patches to fully disconnected customers.

---

## 3. High availability with minimal hardware; storm resilience

### Takeaway
99.9% is about 43.8 minutes of downtime a month. A single well-run box with fast restore can roughly meet it in normal months but not during a storm that takes out the building. Automatic Postgres failover needs **three voters**: two Postgres nodes plus a witness (an etcd-only node for Patroni, or the pg_auto_failover monitor). The witness can be a small VM or mini-PC. The bigger storm risk is site power and WAN, not server failure, so the second node belongs at a **second site** (substation control house, warehouse, partner co-op) with its own UPS/generator. Offline-first phones queue data during short server outages anyway.

### Cited Findings
- Patroni relies on an external DCS. If etcd loses quorum, Patroni cannot fail over, so etcd needs at least 3 members. The common two-database-node design adds a third etcd-only "witness". — [Leschenko blog (Patroni/etcd setup)](https://www.vitaliy.org/en/post/postgresql-ha-cluster-patroni-etcd); [johnvithera01/postgresql-patroni-ha](https://github.com/johnvithera01/postgresql-patroni-ha); [EDB: Do's and Don'ts of Postgres HA pt. 3](https://www.enterprisedb.com/blog/dos-donts-postgres-high-availability-pt-3-tools-rules) (secondary sources)
- pg_auto_failover:
  - Two Postgres nodes plus a monitor is "optimized for Business Continuity". If the standby fails, the primary moves to `wait_primary`, disables synchronous replication and keeps accepting writes. This "also disables failover, since the standby might get arbitrarily far behind".
  - If the monitor is down, replication is unaffected but there is no automatic failover.
  - Since v1.4 a group can have three Postgres nodes, "resilient to losing any one of three nodes".
  — [pg_auto_failover architecture docs](https://pg-auto-failover.readthedocs.io/en/main/architecture.html)
- Blog consensus: pg_auto_failover is simpler to operate, but its monitor is a single point of failure for failover decisions. Mitigating that narrows the complexity gap with Patroni. — [EDB blog](https://www.enterprisedb.com/blog/dos-donts-postgres-high-availability-pt-3-tools-rules); [DEV: Patroni failover patterns](https://dev.to/philip_mcclarence_2ef9475/postgresql-high-availability-patroni-replication-and-failover-patterns-4f6k) (secondary)
- Milsoft supports SQL Server database replication (SQL Server 2016+) as a feature for its on-prem OMS. — [Milsoft requirements v66](https://www.milsoft.com/wp-content/uploads/2025/01/MilsoftComputerHardwareandSoftwareRequirementsV66.pdf)
- SeaweedFS Object Lock requires versioning (see prior notes). Its cross-cluster replication was not re-read this session. — [SeaweedFS wiki: Object Lock](https://github.com/seaweedfs/seaweedfs/wiki/S3-Object-Lock-and-Retention)

### Inferences
- **Tiered HA offer (proposal):**
  - **Tier 0, "Single box"** (small co-op, default):
    - One server on UPS + generator circuit.
    - pgBackRest WAL archiving every ≤60 s plus full/differential backups to a second disk and a NAS. This meets RPO 15 min.
    - Object storage replicated to the NAS hourly.
    - Restore runbook tested at install. RTO 4 h is realistic if spare hardware or a VM host exists.
    - Availability limited by building power/WAN.
  - **Tier 1, "Pair + witness"** (target for the 99.9% storm SLO):
    - Two identical servers, each with a GPU, or GPU on one only, with degraded STT/LLM on CPU if it fails.
    - Patroni with etcd on both nodes plus a third etcd on a small VM on the customer's existing hypervisor, or a $500–800 mini-PC [price unverified]. HAProxy or keepalived VIP.
    - Synchronous replication with `synchronous_mode` (Patroni) for RPO ≈ 0 when both nodes are up.
    - SeaweedFS with replication across both nodes.
  - **Tier 2, "Two sites"**: the second node and witness at a substation or partner co-op over the utility's own fiber/microwave. A mutual-aid pairing (co-op A hosts co-op B's standby and vice versa) is a plausible co-op-native pattern [inference; no co-op example found].
- **CloudNativePG** needs Kubernetes, so it is excluded by the §1 recommendation. Reconsider only for an IOU Helm option.
- **Patroni vs pg_auto_failover:** pg_auto_failover is easier to explain, but its monitor is a Postgres instance to back up and upgrade, and two-node mode silently falls back to async. Patroni plus 3 etcd members is the better-documented industry default. Either way, ship it pre-configured by the installer, never hand-built per site.
- **Storm power:** size the UPS for at least 15–30 min (generator transfer plus a clean shutdown if the generator fails). Configure NUT (Network UPS Tools) to shut down the standby first and the primary last [inference]. GPU servers with one L4 draw about 300–600 W, so a 1.5–3 kVA rack UPS covers one node [inference; measure].
- **Field-side resilience matters more than server HA:** phones are offline-first, so a 2-hour server outage delays dashboards but loses no reports. Put the storm-mode SLO on "dashboard reachable from the EOC" and "no data loss", not on per-request uptime.

### Gaps
- No utility after-action report found quantifying on-prem server outages during hurricanes (also a gap in the prior notes).
- Patroni's own docs on two-node + witness and on `synchronous_mode` were not fetched; the cited material is secondary blogs.
- No sourced number for co-op WAN/fiber availability between headquarters and substations.

---

## 4. Local WORM evidence storage and audit anchoring with no cloud

### Takeaway
Layered approach:
1. **S3 Object Lock in compliance mode** on a self-hosted store. SeaweedFS is documented; Ceph RGW is mature but heavy; RustFS WORM is unverified.
2. **App-level hash chain** in Postgres.
3. A **local RFC 3161 time-stamp** on each periodic chain head, from a TSA running on the appliance (OpenSSL `ts` or a small TSA service with a key in a TPM or HSM).
4. **Exported signed anchors** the customer keeps outside the appliance's control: printed or emailed to the records officer, written to WORM media (LTO-WORM or BD-R), or sent to a partner co-op.

Compliance-mode Object Lock only resists the application, not a root admin who can wipe disks. External anchors are what make tampering detectable.

### Cited Findings
- SeaweedFS Object Lock: governance and compliance modes. In compliance mode "Objects cannot be deleted or modified by any user, including the root user"; legal hold; versioning required; Object Lock must be enabled at bucket creation. — [SeaweedFS wiki: S3 Object Lock and Retention](https://github.com/seaweedfs/seaweedfs/wiki/S3-Object-Lock-and-Retention)
- Garage has no Object Lock. MinIO community edition was archived April 2026. RustFS 1.0 reached GA in September 2026, with WORM unverified. — prior notes, [backend_core_stack.md §5](../Birdseye%20server%20architecture/backend_core_stack.md), citing [Garage S3 compatibility](https://garagehq.deuxfleurs.fr/documentation/reference-manual/s3-compatibility/), [minio/minio](https://github.com/minio/minio), [RustFS WORM docs](https://docs.rustfs.com/features/worm)

### Inferences
- **"Including the root user" applies only at the S3 API layer.** Someone with shell or disk access to the SeaweedFS volume servers can still destroy data. For evidence-grade claims, pair Object Lock with (a) hash-chained metadata, (b) external anchors, and (c) a periodic copy to removable WORM media or a second site the appliance cannot write over.
- **Hash-chained audit log design (proposal):**
  - Each audit row stores `prev_hash`, `row_hash = SHA-256(prev_hash ‖ canonical_json(row))`.
  - Every 15 min, a job writes a "checkpoint" row with the chain head and a Merkle root over new evidence object hashes, and requests an RFC 3161 token from the local TSA.
  - Daily, it produces a one-page signed PDF/JSON anchor (date, chain head, count, TSA token, vendor-appliance signature), which the customer's records officer receives by internal email and/or prints.
  - Monthly, it writes the anchors plus the evidence delta to WORM media.
- **Local TSA:** OpenSSL ships an `ts` command implementing RFC 3161 request/response generation. Small open-source TSA servers exist (e.g., uts-server) [not verified this session]. The TSA key can live in the server's TPM 2.0 or a USB HSM (e.g., a YubiHSM 2 or Nitrokey HSM) [not verified this session]. A locally-run TSA proves ordering and integrity relative to that key, not third-party trusted time. Sync time to a GPS-disciplined NTP source, which many utilities already have for substations/SCADA [inference], and log NTP offsets in the chain.
- **LTO:** an LTO-9 tape drive with WORM cartridges is a known archival option [no 2026 prices found this session]. For a small co-op, the lower-cost equivalent is monthly WORM optical media or a second-site SeaweedFS replica with compliance retention.
- **Chain of custody export:** a "case export" ZIP per incident with the original audio/photo, sha256, Object Lock retention metadata, the audit chain segment, and the covering anchor plus TSA token, verifiable by a stand-alone open-source verifier script.

### Gaps
- Ceph RGW Object Lock and RustFS WORM behaviour were not verified this session.
- No legal source found on what US courts or state PUCs accept as evidence-grade storage for utility damage photos. "Evidence-grade" is a design target, not a regulatory term found.
- OpenSSL `ts`, uts-server and HSM product details are from background knowledge, not fetched this session. **[UNVERIFIED]**

---

## 5. Local identity: Keycloak with on-prem AD/LDAP; MFA without cloud

### Takeaway
Keycloak can federate users from Active Directory/LDAP (read-only, with group-to-role mappers) and supports TOTP and WebAuthn/FIDO2 (including passkeys) natively. Everything runs locally with no cloud IdP. For field crews, use long-lived device sessions with offline tokens plus a PIN/biometric on the phone. Use FIDO2 keys for dispatchers and admins.

### Cited Findings
- No sources on Keycloak were fetched in this session. **Background knowledge, [UNVERIFIED this session]:** Keycloak's Server Administration Guide documents LDAP/AD user federation (READ_ONLY / WRITABLE / UNSYNCED modes, Kerberos/SPNEGO, group and role mappers), OTP policies (TOTP/HOTP), and WebAuthn and WebAuthn Passwordless authenticators. — [Keycloak Server Administration Guide](https://www.keycloak.org/docs/latest/server_admin/)

### Inferences
- **Setup:**
  - One realm per customer.
  - LDAP federation in READ_ONLY mode against AD, with an AD group → Keycloak role mapper (`birdseye-crew`, `birdseye-dispatcher`, `birdseye-admin`).
  - Local break-glass admin accounts in Keycloak, kept offline in a sealed envelope (a common utility practice) [inference].
- **Many co-ops have linemen without AD accounts**, or AD is on a separate IT network from the field. Support Keycloak-local users for crews and mutual-aid contractors (time-limited accounts created at storm start) as well as AD users.
- **MFA:** TOTP (works with any authenticator app, no cloud) and FIDO2 security keys for dashboard and admin users. Phones: device enrollment by QR at the depot, then refresh/offline tokens bound to the device with a local PIN. Do not require interactive MFA in a bucket truck in the rain.
- **Air-gap caveat:** Keycloak and the phone must trust the appliance's TLS certificate. Ship a step-ca or customer-PKI integration and an Android managed-config trust anchor. Customers with an internal AD CS can issue the certificate instead [inference].
- **Mutual-aid crews:** contractors on personal or other-utility phones need a time-boxed "storm guest" flow with no AD dependency.

### Gaps
- Keycloak docs not fetched this session; feature claims should be checked against the current Keycloak release (26.x) before relying on them.
- No data found on what share of small co-ops run on-prem AD versus Entra ID only. Entra-only shops would need a local directory or Keycloak-local users, since an Entra connection would be an outside service.

---

## 6. Local monitoring and support without remote access

### Takeaway
Bundle the observability stack in the appliance:
- OpenTelemetry Collector → Prometheus (metrics), Loki (logs) and optionally Tempo, viewed in Grafana, with pre-built dashboards and alert rules that email or SMS the customer's on-call via their own SMTP or SMS gateway.
- Support is customer-pull: a `birdseye support-bundle` command collects logs, metrics snapshots, config (secrets stripped) and versions, redacts PII and locations, shows the customer what it contains, and produces a file they send by their own channel.
- Live help is a scheduled screen-share that the customer hosts and controls.

This mirrors how air-gapped products are run (Mattermost documents disabling every phone-home feature, telemetry included) and how utility vendors already work over customer-controlled VPNs.

### Cited Findings
- Mattermost: telemetry is enabled by default and admins must opt out. In-product notices need internet and can be disabled. A dedicated page lists the phone-home features to disable in air-gapped mode. — [Mattermost: disable phone-home features](https://docs.mattermost.com/deployment-guide/air-gapped-operations/disable-phone-home-features); [Mattermost telemetry docs](https://docs.mattermost.com/administration-guide/manage/telemetry.html)
- Milsoft's hosted product depends on a customer-maintained LAN-to-LAN IPsec VPN, and its licensing needs outbound HTTPS. So incumbent utility vendors do rely on network paths that customers open for them. — [Milsoft requirements v66](https://www.milsoft.com/wp-content/uploads/2025/01/MilsoftComputerHardwareandSoftwareRequirementsV66.pdf)

### Inferences
- **Default "zero phone-home" posture:** no telemetry, no update checks, no licence calls, no external fonts or CDNs in the React dashboard, no outbound DNS. Document this in a one-page "network egress statement" (listing only customer-internal destinations). That statement is a sales asset for this buyer.
- **Built-in health:** a `/status` page plus Grafana dashboards for queue depth (Procrastinate jobs), STT/LLM latency, GPU memory/temperature (DCGM exporter or nvidia-smi exporter), Postgres replication lag, backup age, Object Lock retention health, disk, UPS state (NUT exporter), and certificate expiry.
- **Self-test before storm season:** a `birdseye preflight` command (and a scheduled job) that checks backup restore, replica lag, GPU, disk headroom and certificate expiry. Its report goes to the customer and, if they choose, is emailed to the vendor.
- **Support bundle redaction:** structured logs with field-level tags (pii, location, audio_ref) let the bundler drop or hash those fields. Never include audio, photos or transcripts unless the customer explicitly adds a specific case.
- **Remote sessions:** customer-initiated Teams/Zoom/WebEx screen share, or the customer's own privileged-access tool (BeyondTrust etc.), with the vendor as a named, MFA-authenticated, session-recorded guest. NERC entities with medium/high impact systems already run Interactive Remote Access through an Intermediate System under CIP-005 [background knowledge, not verified this session]. Offer to fit their process rather than bring your own tool.
- **Support capacity:** for two developers, publish a support policy: business-hours response for normal issues, plus a paid storm on-call add-on during declared events, honoured as best-effort phone response. Without remote access, most diagnosis is by support bundle plus screen share, so a good bundle is the main support tool.

### Gaps
- No published data found on support-ticket volume or the cost of self-hosted support for comparable products (also a gap in the prior notes).
- NERC CIP-005 Interactive Remote Access text was not fetched this session.

---

## 7. Hardware sizing and cost for a co-op with ~50 field crews

### Takeaway
One server with **one 24 GB GPU** comfortably covers ~50 crews. Prior notes measured roughly 35–40 audio-hours/hour with Whisper turbo and 80–240 audio-hours/hour with Parakeet on an L4-class card, leaving VRAM for an 8B quantized LLM. Street prices in late 2026:
- **RTX PRO 4000 Blackwell 24 GB:** about $2,700–3,500. Active cooling, so it suits towers.
- **L4 24 GB:** about $2,000–3,000 third-party. Dell's T560 configurator lists it at $6,999. Passive cooling, 72 W, so it needs server airflow.

A complete GPU tower or 2U server is plausibly $12k–25k per node. The pair-plus-witness tier is about $25k–50k in hardware. CPU-only is viable for STT with Parakeet/whisper-small on a modern 16–32-core CPU, but the 8B LLM on CPU is slow under a storm surge. It suits a "lite" tier with lower SLAs.

### Cited Findings
- NVIDIA L4: 24 GB, PCIe, single-slot low-profile, max TDP 72 W. — [NVIDIA L4 product page](https://www.nvidia.com/en-zz/data-center/l4/)
- L4 hardware price estimates: ~$2,000–3,000 (Jarvislabs 2026 guide), £2,167.65 (UK tracker, May 2026), $2,300–3,900 (Alibaba B2B). No official NVIDIA price. — [Jarvislabs L4 price guide](https://jarvislabs.ai/blog/l4-gpu-price); [magicprices UK](https://magicprices.co.uk/prices/618966/nvidia-l4-24-gb) (secondary/aggregator)
- Dell's PowerEdge T560 configurator lists the NVIDIA L4 24 GB at **$6,999 per card**, with the T560 "starting at" $27,576.77 (snapshot, undated). — [Dell PowerEdge T560](https://www.dell.com/en-us/shop/dell-poweredge-servers/new-poweredge-t560-tower-server/spd/poweredge-t560/pe_t560_16828_vi_vp) (via search summary; **page not fetched, price snapshot unverified**)
- RTX PRO 4000 Blackwell 24 GB GDDR7 ECC: $2,699.99 (Nov 28, 2026, tracker; normal $2,999.99, 159-day average $2,903). Newegg PNY $3,049.99; Insight ~$3,537; one reseller cites MSRP $3,499. — [trackpin price history](https://trackpin.co/p/B0GKZ64H83); [Newegg](https://www.newegg.com/p/pl?d=nvidia+rtx+pro+4000+blackwell+24gb); [Insight](https://prod-b2b.insight.com/en_US/shop/product/VCNRTXPRO4000B-PB/pny%20technologies/VCNRTXPRO4000B-PB/NVIDIA-RTX-PRO-4000-Blackwell-graphics-card-RTX-PRO-4000-Blackwell-24-GB/)
- 2026 R760 reseller/guide prices: base ~$8k–11k; a 2× Xeon Gold 6430 / 256 GB build $8.5k–10.5k; Dell list for flagship R760 configs ~$53k; GPU-dense R760xa is quote-only. — [aloinfousa 2026 price guide](https://www.aloinfousa.com/pages/dell-poweredge-server-price-guide-2026); [PCSP 2026 server cost](https://pcserverandparts.com/news/how-much-does-a-server-cost-2026/) (reseller sources, **unverified**)
- Throughput on one 24 GB GPU: Whisper turbo ~36–41× real time on L4; Parakeet much faster (0.21 Wh per audio-hour vs Whisper 1.6 Wh). — prior notes [ai_pipeline_serving.md §2](../Birdseye%20server%20architecture/ai_pipeline_serving.md), citing [E2E Networks L4 benchmark](https://www.e2enetworks.com/blog/benchmarking-asr-models-nvidia-l4-parakeet-whisper-nemotron.md)
- Milsoft's single-server floor for a small co-op (12-core Xeon, 32 GB RAM, SSD, RAID1) gives a reference point for what co-ops already buy. — [Milsoft v66](https://www.milsoft.com/wp-content/uploads/2025/01/MilsoftComputerHardwareandSoftwareRequirementsV66.pdf)

### Inferences
- **Load estimate:** 50 crews × ~20 voice notes/crew/day × ~30 s ≈ 8.3 audio-hours/day. Even a 5× storm surge (~40 audio-hours over 12–16 h) is a few audio-hours per hour, far below one GPU's capacity. The binding constraint is the **LLM extraction** latency per note and concurrency, not STT. An 8B model at 4-bit/FP8 (~5–9 GB VRAM) plus Parakeet (~2–4 GB) fits in 24 GB with KV-cache headroom. [inference from prior notes; verify with a load test]
- **Reference BOM per node (proposal, prices indicative):**
  - 1× 16–24-core CPU (Xeon Silver/Gold or EPYC 4004/9004)
  - 128 GB ECC RAM
  - 2× 960 GB NVMe RAID1 (OS + Postgres)
  - 4× 4–8 TB SSD or HDD for object storage (audio + photos; ~1 MB/min Opus audio and 2–5 MB per photo [inference])
  - Dual PSU, iDRAC/BMC, TPM 2.0
  - 1× RTX PRO 4000 Blackwell (tower) or L4 (rack)
  - Estimate: $12k–20k from Dell/Supermicro channel with a third-party GPU; $20k–30k if the GPU is bought through Dell's configurator. **[inference; get real quotes]**
- **Rack vs tower:** many small co-ops have a small server room or closet with a rack, but some don't. Offer a tower SKU (Dell T560/T360-class or Supermicro workstation-chassis) with an actively cooled RTX PRO card, and a 2U rack SKU with an L4. Passive L4 cards in a tower without a GPU-qualified airflow kit risk overheating [inference].
- **Power:** an L4 node is roughly 250–500 W typical. Annual energy at 400 W × 8,760 h ≈ 3.5 MWh ≈ $350–$500/yr at $0.10–0.14/kWh [inference]. Negligible compared with hardware.
- **CPU-only tier:** possible for STT (Parakeet ONNX or whisper-small int8 on 16+ cores). An 8B LLM on CPU (llama.cpp Q4) would run at a few tokens/s per stream [background, unverified], so extraction backs up in a storm. If offered, CPU-only should use a smaller (1–3B) extraction model or rules-first extraction with lower accuracy, and be sold as such.
- **GPU licensing:** using vLLM, faster-whisper or NeMo/ONNX directly avoids NVIDIA AI Enterprise ($4,500/GPU/yr per prior notes). The RTX PRO and L4 run with the standard data-centre/enterprise driver without an NVAIE subscription [background knowledge; verify the driver EULA for server use of RTX PRO cards].

### Gaps
- No verified 2026 configured quote for a Dell/Supermicro server with an L4 or RTX PRO 4000. Reseller and guide figures conflict widely.
- RTX PRO 4000 Blackwell TDP and cooling form factor not confirmed from NVIDIA's page this session.
- No measured end-to-end load test of Parakeet + 8B vLLM co-resident on one 24 GB card.

---

## 8. Security expectations a utility applies to an on-prem appliance

### Takeaway
Expect a vendor security questionnaire covering:
- SBOM, signed artefacts, vulnerability disclosure and patch SLAs
- hardening evidence (CIS benchmark scan)
- MFA, logging and secure remote-access practices

Birdseye is probably not a BES Cyber System, but a customer may place it inside or next to CIP-scoped networks. Even then, the customer's NERC programme drives the timelines that matter: CIP-007 R2 patch evaluation **at least every 35 calendar days** and apply-or-mitigate **within 35 days**, CIP-010 baselines (update within 30 days of a change, monitoring every 35 days for high impact), and CIP-013 supply-chain plans (reviewed every 15 months) that ask vendors about incident notification, remote access coordination, and software integrity and authenticity. Most small co-ops and munis are low impact or not registered, so these matter mainly for the later IOU segment, but co-ops increasingly copy the questions.

### Cited Findings
- CIP-007-6 R2.2: "At least once every 35 calendar days … evaluate security patches for applicability". R2.3: "Within 35 calendar days of the evaluation completion, take one of the following actions: apply the applicable patches; or create a dated mitigation plan; or revise an existing mitigation plan". A NERC case cited an entity for assessing patches at 37 instead of 35 days. — [NERC CIP-007-6](https://nerc.com/pa/stand/reliability%20standards/cip-007-6.pdf); [White & Case, NERC case notes CIP-007-6](https://whitecase.com/publications/alert/nerc-case-notes-reliability-standard-cip-007-6); [Texas RE patch-management presentation, Feb 2026](https://www.texasre.org/Documents/Presentations/CIPWG/CPIWG%20-%20Security%20Patch%20Management%20-%20February%206%2C%202026.pdf)
- CIP-010: baseline configuration (OS/firmware, commercial and open-source software, logical ports, security patches). Update the baseline within 30 calendar days of a change. For high impact systems, monitor for baseline changes at least every 35 days. Applicability is high and medium impact BES Cyber Systems and associated EACMS/PACS/PCAs. — [Industrial Defender CIP-010 overview](https://www.industrialdefender.com/ot-cybersecurity/nerc-cip-010-configuration-change-management); [CIPSentry CIP-010-4 guide](https://cipsentry.com/nerc-cip/cip-010) (secondary; Industrial Defender's "R1 within 35 days" wording conflicts with other sources that put 35 days in R2 monitoring)
- CIP-013-2 R3: review and get CIP Senior Manager approval of the supply chain risk management plan at least every 15 calendar months. — [NERC CIP-013 implementation documents (search summary)](https://nercstg.nerc.com:443/pa/Stand/Project201903_Cyber%20Security%20Supply%20Chain%20Risks/2019-03_Implementation_Plan_clean_10072020.pdf)
- NERC has filed to retire the -6/-7/-4/-2 versions of CIP-002 through CIP-013 in favour of virtualization-aware revisions. Confirm which version is in effect for each customer. — [NERC virtualization CIP petition (errata)](https://nerc.com/FilingsOrders/us/NERC%20Filings%20to%20FERC%20DL/Errata_and_Supplemental_Petition_for_Approval_Virtualization_CIP_signed.pdf)
- Prior notes: NERC CIP obligations fall on registered entities, not vendors; field observation data is usually not BCSI. — [deployment_and_compliance.md §2](../Birdseye%20server%20architecture/deployment_and_compliance.md)

### Inferences
- **What to have ready (vendor security pack):**
  1. CycloneDX SBOM per release (images, Python and JS deps, model files with hashes).
  2. cosign signatures and the public key, plus a written procedure for "verify software integrity and authenticity before install". This answers CIP-013 R1.2.5-style questions; that requirement numbering is from background knowledge, not verified this session.
  3. CIS Level 1 benchmark scan report (OpenSCAP/`usg` or Lynis) of the appliance image, and the hardening deltas with reasons.
  4. Vulnerability policy: monthly security bundle; critical CVEs (CVSS ≥9 or KEV-listed) within 14 days; a VEX statement for non-exploitable CVEs. Monthly fits inside a customer's CIP-007 35-day cycle.
  5. A **baseline manifest** per release (packages, versions, listening ports, services) that the customer can diff for CIP-010 change tickets. Generate it automatically in the bundle.
  6. Incident notification and vulnerability disclosure contacts; a statement that the vendor has no standing remote access, and how session-based access is coordinated (CIP-013 R1.2.3/R1.2.6-type questions) [background knowledge].
  7. Network egress statement (§6) and port list.
- **Placement:** advise customers to run Birdseye on the corporate/IT network or a DMZ, not inside an Electronic Security Perimeter. Phones must reach it, typically through a reverse proxy or the customer's MDM VPN. This keeps it out of CIP-005/007/010 scope at most utilities. Integrations with OMS/SCADA should be one-way exports or read-only APIs [inference].
- **Cost to the vendor:** the SBOM, signing and CIS scan can be automated in CI (syft, cosign, OpenSCAP) at near-zero cost. The real cost is staffing a monthly patch cadence, about 1–3 developer-days a month, ongoing [inference].

### Gaps
- CIP-013 and CIP-003 applicability by impact level were not confirmed from the standard text this session. CIP-013 is generally understood to apply to high and medium impact BES Cyber Systems [background knowledge, **UNVERIFIED this session**].
- No co-op-specific vendor security questionnaire found (e.g., NRECA or APPA templates). Worth asking pilot customers for theirs.
- The effective dates of the virtualization-aware CIP revisions were not verified.
