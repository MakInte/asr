# Threat model (as built)

A summary for reviewers. The full design threat models, STRIDE per component, are
`docs/android-research/10-android-security.md` (phone) and `docs/android-research/11-server-security.md`
(server). Those were written before the code and describe some things not built. This page covers only
what is built, as of 2026-12-23.

## What is protected

| Asset | Where | Why it matters |
|---|---|---|
| Field reports: audio, transcripts, photos, extracted hazards | Phone until uploaded; appliance object store and Postgres | Evidence for safety, insurance and regulators; may show bystanders |
| Scouter positions and tracks | Phone; appliance (urgent lead-in always, shift trail only if the org turns it on) | Employee privacy, safety |
| Asset and circuit data, protocols | Appliance (imported by the utility) | May be BES Cyber System Information |
| Audit log | Appliance Postgres, anchors kept off the appliance | Accountability; legal evidence |
| Keys: device keys, org receipt and upload keys, content key secret, TSA key, release keys | Phone Keystore; appliance `/etc/birdseye` and the `unwrap` service | Each protects one of the above |

## Who threatens it

| Actor | Can | Main controls |
|---|---|---|
| Outsider on the utility network | Reach Caddy on 443 | TLS; OIDC; DPoP-bound tokens; attested device keys; body caps; only the product realm routed |
| Thief of a phone | Hold a locked or unlocked phone | Keystore keys; screen lock; read gate; hardened mode on API 35+; device revocation; signed remote wipe |
| Malicious or curious insider (dispatcher, supervisor) | Use a valid account | Permission table; forced RLS by org and territory; every read of reports, photos and exports audited |
| Admin or DB superuser | Change data directly | Hash chain plus no-update trigger; time-stamped checkpoints; daily anchors kept off the box; break-glass needs a second admin |
| Compromised dependency or tampered release | Ship code | Signed bundles checked at install and at each preflight; locked hashes; Gradle checksum verification; SBOMs for the appliance and the APK; known-exploited CVE gate in CI; reproducible APK builds with provenance |
| A vendor or cloud service | Receive data | Nothing leaves: no outbound connections, proven by the egress lab; no Firebase; no telemetry |

## Trust boundaries

1. **Phone ↔ appliance:** HTTPS through Caddy. The phone trusts system CAs plus one pinned certificate, and
   never user-installed CAs. Every call carries a DPoP proof from the attested device key.
2. **Caddy ↔ services:** the Compose default network. Only Caddy publishes a port.
3. **Services ↔ AI and routing:** separate `internal: true` networks with no route out. Only the workers
   and the API that need them are attached.
4. **API ↔ keys:** the API never reads an upload private key; the `unwrap` service opens a session key for
   one test decrypt.
5. **Appliance ↔ outside:** nothing, by default. Weather and public-data pulls are off unless an admin turns
   them on. They send only area codes, station ids or state names, under a generic User-Agent.
6. **Appliance ↔ vendor:** none at run time. Releases, licences, data packs and revocation lists arrive as
   signed files the utility installs.

## Main threats, controls, and what is left

| Threat | Controls | Residual risk |
|---|---|---|
| Stolen token replayed from another device | DPoP binding plus a jti replay check in Postgres; 10 min access tokens; refresh tokens used once | A token and the device key both stolen from an unlocked, rooted phone |
| Fake or emulated phone enrolls | Android key attestation to Google's roots; offline revocation list; software keys refused unless the dev flag is set | A stale revocation list (preflight warns after 30 days) |
| Cross-tenant or cross-territory read | Forced RLS on every tenant table, tested from the catalog; the API refuses a bypass role | The role table is provisional (D6) |
| Insider edits or deletes evidence | Hash chain; no-update trigger; signed manifests from the phone; receipts; evidence packs checkable offline | A superuser can rewrite the chain *and* the checkpoints; only anchors kept off the box catch that |
| Lost phone | Screen lock; read gate (5 min idle, 7 days offline); hardened mode; revocation; remote wipe signed by the org key the phone pinned, acknowledged by the device key | A phone that never reaches the server again never gets the wipe (the 7-day lock and the utility's MDM wipe cover it); hardened columns open whenever the phone is unlocked |
| Upload abuse (squatting, oversized, malformed) | Per-route caps; validation; SHA-256-keyed objects; squatted parts dropped | A volume flood from a valid device (bounded per worker, not rate-limited globally) |
| Data leaves the site | No outbound features by default; egress check in CI; egress lab | Docker forwards bare service names to the site's DNS while a container restarts |
| Tampered release | Bundle signature before unpack; manifest re-checked by preflight | The release signing key's custody at the vendor |
| Backup disk stolen | Photos and guides are encrypted by the API before storage, and audio from hardened-mode phones arrives encrypted, so the mirror holds those as ciphertext | Other audio, the database base backups and WAL aren't encrypted by the product; disk encryption belongs to the utility |
| AI output misleads a dispatcher | Each extracted field is grounded in the transcript; recommendations need a person to act on them; verification by the scouter | The model can still be wrong; it is a suggestion, never an automatic dispatch |
