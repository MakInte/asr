# Control mapping

Rscribe as built (branch `android-app`, 2026-12-23) against NIST SP 800-53 Rev. 5 (moderate baseline),
IEC 62443-4-2 component requirements, and NERC CIP-011-3. A product can't satisfy a control on its own. Most
moderate controls are about the operator's processes. This mapping covers what the product does and marks
what stays with the utility.

**Status:** **Built** = in code, with a test or measured result. **Partial** = some of it is built and the
gap is named. **Utility** = the utility's process or infrastructure, which the product supports. **Not
built** = planned, not in the product.

Paths are relative to the repository root. `api/` means `services/api/src/fieldvoice_api/`. `tests/` means
`services/api/tests/`. `android/` means `apps/android/`. `birdseye/` means `packages/birdseye/src/birdseye/`.

## NIST SP 800-53 Rev. 5 (moderate)

### AC: Access control

| Control | How Rscribe meets it | Evidence | Status |
|---|---|---|---|
| AC-2 Account management | Accounts live in the appliance's Keycloak. Admins assign the five roles (field_worker, dispatcher, supervisor, admin, auditor), and each change is audited (`user.roles_changed`). Storm guest accounts get a one-time password, an end date and are disabled automatically (`guests.py`, `mutualaid.py`). No directory sync (SCIM). | `deploy/keycloak/realm-fieldvoice.json`; `api/guests.py`; `tests/test_mutualaid.py` | Partial (no SCIM, SRV-SEC-2) |
| AC-3 Access enforcement | Every route names its permission in one table (`access.PERMISSIONS`): role × work function. Territory and tenant are enforced in Postgres by forced row-level security on every tenant table, and the API refuses to start as a role that could bypass it. | `api/access.py`; `tests/test_access.py`; `tests/test_rls.py` (`test_every_tenant_table_has_forced_rls`, `test_api_refuses_to_start_as_a_privileged_role`) | Built (role table provisional, D6) |
| AC-4 Information flow enforcement | Compose networks split the appliance. The AI models and road routing sit on `internal: true` networks with no route out. Only Caddy publishes ports. | `deploy/appliance/docker-compose.yml` (networks); [egress.md](egress.md) | Built |
| AC-5 Separation of duties | Break-glass access needs a second admin's approval, and the database refuses a self-approval. Auditors can read the audit log but can't change data. | `api/breakglass.py`; `tests/test_breakglass.py` | Built |
| AC-6 Least privilege | The phone holds two grants: a read grant, and an upload-only grant that can't read. The API's Postgres role can only insert into and read the audit table. Upload private keys sit only in the `unwrap` service, never in the API process. GIS keys are read-only. | `api/auth.py`; `api/unwrap.py`; `api/giskeys.py`; `tests/test_audit.py` | Built |
| AC-6(9) Log use of privileged functions | Break-glass use writes `break_glass.used` for each action. Role changes, retention rules, legal holds, exports and evidence packs are audited. | `api/breakglass.py`; `api/retention.py`; `api/evidence.py` | Built |
| AC-7 Unsuccessful logon attempts | Keycloak brute-force protection: after 10 failures in 12 h, a wait that starts at 60 s and grows to 15 min. Never a permanent lockout, so nobody can lock a crew out during a storm. | `deploy/keycloak/realm-fieldvoice.json`; `deploy/README.md` | Built |
| AC-11/AC-12 Device lock, session termination | On the phone, content screens need the screen lock or a strong biometric after 5 min idle (read gate). They lock after 7 days without server contact. Server sessions: 10 min access tokens; the read grant ends after 7 d idle or 30 d at most. Refresh tokens can be used once. | `android/core-model/.../security/ReadGate.kt`; realm `accessTokenLifespan`, `revokeRefreshToken` | Built |
| AC-17 Remote access | All access is HTTPS through Caddy. The Keycloak admin console and master realm aren't routed. The vendor has no remote access path; support uses a support bundle the utility exports, with secrets removed. | `deploy/caddy-routes.caddy`; `api/supportbundle.py`; `tests/test_supportbundle.py` | Built |
| AC-19 Access control for mobile devices | Each phone enrolls a hardware-backed key (StrongBox when present), proven with Android key attestation, and tokens are bound to it (DPoP). Revoking a device stops that key alone; an admin revokes from the API and can order a remote wipe, after confirming how many of the phone's recordings haven't arrived. The wipe is signed by the org key the phone pinned at enrolment and names that device, install and key; the phone erases its database, files and Keystore keys, then sends an ack signed by its device key (T8.19). A phone that stays offline never gets it: the 7-day lock and the utility's MDM wipe cover that case. | `api/revocation.py`; `android/sync/.../trust/RemoteWipe.kt`; `app-fieldcrew/.../auth/DeviceWipe.kt`; `tests/test_revocation.py`, `RemoteWipeTest.kt` | Built |

### AU: Audit and accountability

| Control | How Rscribe meets it | Evidence | Status |
|---|---|---|---|
| AU-2/AU-3 Event logging, content | The API audits reads of reports, photos and messages; exports and evidence packs; role changes; break-glass; retention and legal hold; device registration and refused keys; every fault status change. Each records actor, time, action, subject and detail. Keycloak records sign-ins, failures, sign-outs, credential changes, lockouts and admin changes. | `api/audit.py`; realm `eventsEnabled`, `adminEventsEnabled` | Built |
| AU-4/AU-11 Storage, retention | Audit events aren't deleted by retention. Keycloak events are kept 365 days. Disk-space alerts fire at low and nearly-full. | realm `eventsExpiration`; `deploy/appliance/monitoring/alerts.yml` (`DiskLow`, `DiskNearlyFull`) | Built |
| AU-6 Review, analysis, reporting | `GET /audit/events` exports to a SIEM as JSON lines or RFC 5424 syslog, or pushes to one (`FV_SIEM_SYSLOG`). | `api/audit_api.py`; `tests/test_anchoring.py` | Built |
| AU-8 Time stamps | UTC with microseconds in each event. Phone clocks are checked against the server and flagged when off. The time source is the host's NTP, which the utility runs. | `api/audit.py`; `api/sessions.py` (clock flags) | Built / Utility (NTP) |
| AU-9 Protection of audit information | A hash chain per org: each event hashes the previous one. A trigger refuses UPDATE, DELETE and TRUNCATE. Every 15 min, a checkpoint stores the chain head and a Merkle root, time-stamped by a local RFC 3161 TSA. A signed anchor file each day can be kept off the appliance and checked offline. | `api/audit.py`; `api/anchoring.py`; `api/tsa.py`; `tools/birdseye-verify.py`; `tests/test_audit.py`, `tests/test_tsa.py` | Built |
| AU-10 Non-repudiation | The phone signs each recording's manifest with its device key. The appliance signs a receipt the phone keeps. Evidence packs can be checked away from the appliance. | `api/signing.py`; `api/evidence.py`; `tests/test_signing.py`, `tests/test_evidence.py` | Built |
| AU-12 Audit record generation | Events are written in the same transaction as the change, so a rolled-back change leaves no event. A refused action is recorded in a transaction of its own. | `api/audit.py` | Built |

### CM: Configuration management

| Control | How Rscribe meets it | Evidence | Status |
|---|---|---|---|
| CM-2/CM-3 Baseline, change control | A release is one signed bundle: images, compose files, a manifest. `birdseye preflight` checks that the running files still match the signed manifest. Upgrades go through `birdseye upgrade` with a minimum from-version. | `birdseye/manifest.py`; `birdseye/lifecycle.py`; `birdseye/ops.py`; `packages/birdseye/tests/test_release.py` | Built |
| CM-6 Configuration settings | One environment file, checked by preflight for every required setting. Secrets are generated at install, never defaulted. | `birdseye/lifecycle.py` (`generated_secrets`); `birdseye/ops.py` | Built |
| CM-7 Least functionality | No outbound features unless an admin turns them on. The dev-only CLI client and tunnel aren't in the appliance bundle. Grafana's update checks and analytics are off. Keycloak's Liquibase analytics call is off (found by the egress lab). | [egress.md](egress.md); `deploy/appliance/docker-compose.yml` | Built |
| CM-8 Component inventory | A CycloneDX 1.6 SBOM in each release, and one for each APK variant (`<variant>Sbom`: Maven purls with the pinned SHA-256s, dependency edges). | `birdseye/sbom.py`; `app-fieldcrew/build.gradle.kts` (`ApkSbom`) | Built |
| CM-14 Signed components | Bundle and manifest signatures are checked before unpacking and at each preflight. Licences are Ed25519-signed and data packs ES256-signed, each against keys shipped in the signed bundle. | `birdseye/sig.py`; `api/licence.py`; `api/datapack.py` | Built |

### CP: Contingency planning

| Control | How Rscribe meets it | Evidence | Status |
|---|---|---|---|
| CP-9 System backup | A base backup each day, plus WAL archived at least every 60 s, onto a second disk that preflight checks is separate. The object store is mirrored every hour. Deletions reach the mirror, so retention holds in the backup too. | `deploy/appliance/backup/`; `api/objbackup.py`; `tests/test_objbackup.py` | Built |
| CP-10 Recovery and reconstitution | Restore scripts and a measured drill: RPO 45.6 s, RTO 27.4 s (synthetic data, 2026-12-20). | `birdseye/restoredrill.py`; `evals/backup-drill/` | Built |
| CP-2/CP-4 Plan, testing | The drill above, and stale-backup alerts. The plan itself belongs to the utility. | `alerts.yml` (`DatabaseBackupStale`, `ObjectBackupStale`, `WalArchiveFailing`) | Utility |

### IA: Identification and authentication

| Control | How Rscribe meets it | Evidence | Status |
|---|---|---|---|
| IA-2 Users | OIDC through the appliance's Keycloak, with Authorization Code + PKCE for the phone and the console. Passkeys (FIDO2) are offered on top of the password. MFA isn't required by policy, and there is no brokering to the utility's IdP yet. | realm clients; `deploy/README.md` (T6.8, T8.8) | Partial (MFA policy, IdP brokering: SRV-SEC-1) |
| IA-2(1)/(2) MFA | Phones: a password, plus a hardware-bound device key the server checks on every call (DPoP), behind the phone's screen lock. That is two factors in practice, but Keycloak doesn't require a second factor for console users. | `api/dpop.py`; `api/webkeys.py` | Partial |
| IA-3 Device identification | Each device enrolls with attested hardware keys. Only an enrolled key's tokens are accepted when the org requires DPoP. The console's browser keys are registered the same way, for oversight roles only. | `api/devices.py`; `api/attestation.py`; `api/webkeys.py`; `tests/test_webkeys.py` | Built |
| IA-5 Authenticator management | Password policy: at least 12 characters, not the user name or e-mail, not one of the last three. Guest one-time passwords are random and must be changed at first sign-in. GIS keys are stored only as SHA-256. Device attestation is checked against Google's revocation list, imported offline (T8.12). | realm `passwordPolicy`; `api/giskeys.py`; `birdseye/attestation.py` | Built |
| IA-11 Re-authentication | Sensitive actions (break-glass decisions) need a sign-in within `step_up_max_age_s` (RFC 9470). | `api/deps.py` (`fresh_sign_in`) | Built |

### IR, MA, MP, RA, SA

| Control | How Rscribe meets it | Evidence | Status |
|---|---|---|---|
| IR-4/IR-5 Incident handling, monitoring | Prometheus alert rules (16, with tests) for API health, backups, WAL archiving, certificates, disk, queues and licence. The incident process belongs to the utility. | `deploy/appliance/monitoring/alerts.yml`, `alerts.test.yml` | Built / Utility |
| MA-4 Nonlocal maintenance | There is no vendor remote access. The support bundle the utility sends carries no user data and no secrets. | `api/supportbundle.py` | Built |
| MP-6 Media sanitization | Retention deletes audio, photos and transcripts by rule, keeps their hashes, and propagates deletion to the object mirror. Disk disposal belongs to the utility. | `api/retention.py`; `tests/test_retention.py` | Built / Utility |
| RA-5 Vulnerability scanning | CI checks the APK SBOM and the API's Python packages against OSV advisories and fails on any CVE in CISA's Known Exploited Vulnerabilities catalog; other advisories are listed. A stale catalog or missing data fails rather than passes. The SBOMs can also go to the utility's scanner. Container images aren't scanned yet. | `tools/sbom-gate.py`; `tests/test_sbom_gate.py`; `.github/workflows/ci.yml` (`supply-chain`) | Built (images: partial) |
| SA-11 Developer testing | CI runs the egress check, the RLS tests, the API tests against real Postgres and SeaweedFS, JVM tests and lint, merged-manifest checks on the APK, and the accuracy gates. | `.github/workflows/ci.yml` | Built |
| SA-11(5) Penetration testing | None independent yet. See [assessment-summary.md](assessment-summary.md). | | Not built |

### SC: System and communications protection

| Control | How Rscribe meets it | Evidence | Status |
|---|---|---|---|
| SC-7 Boundary protection | Only Caddy (443) is published. The `ai` and `routing` networks (the models and OSRM) are Docker `internal` networks with no route out. The `default` network keeps the host's route so the opt-in pulls can work; a site that wants no route at all blocks it at its firewall. The egress lab (every network cut off) shows no outside lookups and no direct connections. | [egress.md](egress.md) | Built |
| SC-8 Transmission confidentiality | TLS 1.2+ via Caddy, with the utility's certificate. The phone refuses cleartext and user-installed CAs, and requires Certificate Transparency for publicly trusted certificates. An appliance on a private CA is trusted through one pinned certificate set at connection. The release build fails if the merged manifest allows cleartext. | `deploy/appliance/Caddyfile`; `android/app-fieldcrew/src/main/res/xml/network_security_config.xml`; `android/sync/.../connect/ServerTrust.kt`; `android/app-fieldcrew/build.gradle.kts` (manifest check) | Built |
| SC-12/SC-13 Key management, cryptography | P-256 device keys in Android Keystore (StrongBox when present). Tink StreamingAead for files on the phone. HPKE (RFC 9180) wraps each recording's key to the org's upload key. AES-256-GCM for objects at rest, with keys from HKDF per org and version. ECDSA P-256 receipts. Ed25519 licences. Algorithm choice is standard; the libraries aren't FIPS-validated builds. | `api/sealed.py`; `api/hardened.py`; `api/signing.py`; `android/core-model/.../security/SecretStore.kt` | Built (not FIPS-validated) |
| SC-23 Session authenticity | DPoP: each call carries a one-time proof (nonce, jti replay check in Postgres) bound to the request and the token. | `api/dpop.py`; `tests/test_dpop.py` | Built |
| SC-28 Protection at rest | Photos and guides are encrypted by the API (AES-256-GCM) before the object store. On API 35+ phones, hardened mode seals each recording to the org's upload key, so its audio stays ciphertext on the phone and in the store; audio from other phones is stored as uploaded. The phone excludes its data from Android backup. Full-disk encryption of the appliance belongs to the utility. | `api/sealed.py`; `tests/test_sealed.py`, `tests/test_hardened.py`; `android/app-fieldcrew/src/main/res/xml/data_extraction_rules.xml` | Built / Utility (disk) |
| SC-39 Process isolation | Speech decoding runs in the STT worker. AI models run in their own containers on an internal network. | `deploy/appliance/docker-compose.yml` | Built |

### SI: System and information integrity

| Control | How Rscribe meets it | Evidence | Status |
|---|---|---|---|
| SI-4 System monitoring | Prometheus, Alertmanager, Loki and Grafana are on the appliance. An ops exporter covers backups, certificates, the licence and API health. | `deploy/appliance/monitoring/` | Built |
| SI-7 Software, information integrity | The bundle is checked against its signed manifest. Manifests are signed by the device. Gradle dependency verification pins every Android dependency by checksum, and the uv lock pins Python packages by hash. Container images are pinned by digest in development and by bundle in the appliance. | `birdseye/manifest.py`; `android/gradle/verification-metadata.xml`; `services/api/uv.lock` | Built |
| SI-10 Input validation | Request body caps per route in Caddy and the API, typed validation (Pydantic) of every upload and manifest, import size limits, and export row caps. | `deploy/caddy-routes.caddy`; `api/dataimport.py`; `api/exports.py` | Built |
| SI-12 Information retention | Retention per org and data type: audio defaults to 90 days. Legal hold stops deletion, and setting or releasing one is audited. | `api/retention.py`; `tests/test_retention.py` | Built |

## IEC 62443-4-2 component requirements

The foundational requirements (FR 1–7), with the component requirements (CR) the product addresses. A
security level (SL) claim needs an assessment against 62443-4-1 development practices, which hasn't been
done. This table maps to SL-C 2 requirements, with no certification claimed.

| FR / CR | Rscribe | Status |
|---|---|---|
| CR 1.1 Human user identification and authentication | Keycloak OIDC, unique accounts | Built |
| CR 1.1 RE 1 Unique identification and authentication | No shared accounts; guests are individual and time-limited | Built |
| CR 1.2 Software process and device identification | Attested device keys and DPoP; service-to-service by internal network and credentials | Built |
| CR 1.3 Account management | Keycloak plus audited role changes; no SCIM | Partial |
| CR 1.5 Authenticator management | Password policy, one-time guest passwords, hashed GIS keys | Built |
| CR 1.7 Strength of password-based authentication | At least 12 characters, history of 3 | Built |
| CR 1.9 Strength of public key authentication | Attestation chain to Google roots, offline revocation list | Built |
| CR 1.11 Unsuccessful login attempts | Growing wait after 10 failures | Built |
| CR 2.1 Authorization enforcement | Permission table plus forced RLS | Built |
| CR 2.1 RE 3 Supervisor override | Break-glass with a second approver, expiry, audit | Built |
| CR 2.5 Session lock | Read gate on the phone after 5 min idle | Built |
| CR 2.8 Auditable events | API audit chain plus Keycloak events | Built |
| CR 2.9 Audit storage capacity | Disk alerts; Keycloak event expiry | Built |
| CR 2.11 Timestamps | UTC, local RFC 3161 TSA | Built |
| CR 3.1 Communication integrity | TLS; DPoP proofs; signed manifests and receipts | Built |
| CR 3.4 Software and information integrity | Signed bundles, preflight check | Built |
| CR 3.9 Protection of audit information | Hash chain, no-update trigger, anchors | Built |
| CR 3.14 Integrity of the boot process | Belongs to the host OS and hardware | Utility |
| CR 4.1 Information confidentiality | Encryption at rest of evidence and phone data; TLS in transit | Built |
| CR 4.2 Information persistence | Retention deletion including backups | Built |
| CR 4.3 Use of cryptography | Standard algorithms; not FIPS-validated | Partial |
| CR 5.1 Network segmentation | Internal Compose networks for AI and routing | Built |
| CR 6.1 Audit log accessibility | Audit API and SIEM export | Built |
| CR 6.2 Continuous monitoring | Prometheus alerts | Built |
| CR 7.3 Control system backup | Base and WAL backups, object mirror | Built |
| CR 7.4 Control system recovery and reconstitution | Measured restore drill | Built |
| CR 7.7 Least functionality | No outbound features by default, egress lab | Built |
| 62443-4-1 Secure development lifecycle | Threat models (docs/android-research 10, 11), CI gates, adversarial reviews; no formal SDL assessment | Partial |

## NERC CIP-011-3: Information protection

Rscribe isn't a BES Cyber System: it doesn't control or monitor the grid in real time. It may hold BES
Cyber System Information (BCSI), for example asset locations and circuit ids, so the utility may need to
cover it under its CIP-011 program.

| Requirement | Rscribe | Status |
|---|---|---|
| R1.1 Identify BCSI | The utility classifies. Asset and circuit data come only from the utility's own imports. | Utility |
| R1.2 Protect and securely handle BCSI in storage, transit and use | On-premises only, no outbound connections; TLS; encryption at rest of evidence; role and territory access; every read of reports, photos and exports audited | Built |
| R2.1 Prevent unauthorized retrieval before reuse | Retention deletion reaches the backup mirror. Disk wiping before reuse belongs to the utility. | Built / Utility |
| R2.2 Prevent unauthorized retrieval before disposal | The utility's media disposal process | Utility |
| CIP-004 R4 (access to BCSI) | Who has access is visible in Keycloak and the role table; reads are audited; access ends when the account is disabled. No SCIM, so the 15-minute target needs a manual step. | Partial |

## Gaps, in the order they matter to a buyer

1. No independent penetration test (SA-11(5)).
2. No MFA policy for console users, and no brokering to the utility's IdP (IA-2(1), SRV-SEC-1). SCIM is not
   built (AC-2, SRV-SEC-2).
3. A remote wipe reaches only a phone that contacts the server again (AC-19). An offline phone keeps what it
   holds behind the screen lock, the read gate and its 7-day lock until the utility's MDM wipes it.
4. The CVE gate covers Maven and Python packages, not the container images' OS packages (RA-5).
5. Cryptography uses standard algorithms but not FIPS 140-validated modules (SC-13).
6. The role table is provisional (AC-3, D6).
7. Audio from phones without hardened mode (below API 35), the database backups and the WAL archive aren't
   encrypted by the product; the appliance's disks need the utility's own encryption (SC-28).
