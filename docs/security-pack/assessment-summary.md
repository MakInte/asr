# Security assessment summary

**No independent penetration test of Rscribe has been done.** This page summarizes the security testing
that has been done, which is internal and not a substitute, and proposes the scope for a third-party test
before the first pilot goes live.

## 1. Internal adversarial reviews

The development team (AI-assisted) attacked the design and the code. These reviews weren't independent.
Every fix is its own commit, prefixed `Red team:` (`git log --grep '^Red team'`), with a test where one
could be written.

### Round 1 and round 2 (2026-12-15 and 2026-12-16)

Two rounds against the phone app, the upload protocol, the API and the development stack. About 50 fixes
were in Rscribe's own code. The rest were in a separate firmware prototype, which isn't part of Rscribe.

| Area | Found | Fixed by |
|---|---|---|
| Tenant and token handling | Bearer tokens accepted where a device key was expected; a role removed in Keycloak kept working until the token expired; a revoked device key could enrol again under a new install | DPoP required unless the org opts out; roles re-read on each call; revoked keys refused at enrolment (`device.revoked_key_refused`) |
| Upload protocol | A chunk, events part or draft uploaded first by someone else ("squatted") could block or corrupt a session; event parts became context before matching the signed manifest; one worker could store unbounded data | Squatted parts dropped at finalize; event parts accepted only once they match the manifest; objects keyed by their whole SHA-256; per-worker bounds |
| Gaps and deletion | A phone could drop a recording without the server noticing; cancel and discard didn't reach the server | Each sealed session takes a numbered place, signed at the seal, so a gap shows; `fieldvoice-admin integrity` lists them; cancel and discard delete on the server |
| Audit | Server records could be edited quietly | The hash-chained audit log with a no-update trigger (later anchored, plan 5.4) |
| Phone at rest | In hardened mode, report text, drafts and trail positions sat in the phone's database in clear | Sealed to a key that opens only on an unlocked phone |
| Phone behaviour | Setting the clock back reopened the offline-locked read gate; a full disk kept the microphone; redirects were followed | elapsedRealtime for offline time; storage, battery, heat and write errors stop recording; no redirects; Retry-After capped |
| Build and deployment | Example secrets could reach a running stack; software attestation and stub reports were on by default; the tunnel could reach more than it needed | `up.sh` refuses example secrets; both off unless asked; the tunnel reaches only Caddy and only the product realm; manifest policy failures stop the APK build |

### Later findings, during feature work

| When | Found | Fixed |
|---|---|---|
| 2026-12-20, egress lab | Prometheus asked DNS for the GPU exporter on appliances without a GPU | The target is listed only with `FV_GPU_METRICS` (665865e) |
| 2026-12-23, egress lab | Keycloak's Liquibase asked `config.liquibase.com` about analytics during schema migration | Turned off (8059767d) |
| 2026-12-23, T8.12 | An imported attestation revocation list never looked stale (its age was counted from when it was read) | Age from the listing date, a preflight warning, the list recorded in each verdict |
| 2026-12-23, T8.17 | The Keycloak realm had no password policy and recorded no sign-in events | Policy of at least 12 characters, history of 3; explicit lockout; login and admin events kept a year |

## 2. Automated security checks

| Check | Runs | What it proves |
|---|---|---|
| `tools/check-egress.py` | CI, every push | No new outbound host, SDK or Google service in the code without a written reason |
| Egress lab | By hand, per release | The running appliance looks up no outside name and can't reach a public address ([egress.md](egress.md)) |
| `test_rls.py` | CI, real Postgres | Every tenant table has forced RLS; no cross-tenant reads or writes; the API won't run as a bypass role |
| `test_dpop.py`, `test_attestation.py`, `test_webkeys.py` | CI | Proof replay, wrong method or URL, wrong key, expired nonce; forged, expired, revoked or software-only attestation chains |
| `test_audit.py`, `test_anchoring.py`, `test_tsa.py` | CI | An edited, deleted or reordered event is detected; anchors and time-stamp tokens verify offline |
| Merged-manifest policy check | Every APK build | No backup, no cleartext, no user CAs, no Firebase, only allowlisted exported components |
| Gradle dependency verification | Every Android build | Every dependency matches its pinned checksum |
| `test_revocation.py`, `RemoteWipeTest.kt` | CI | Revocation refuses the device's key; a wipe is obeyed only when the pinned org key signed it for this device, install and key; the ack is checked against the device key |
| `tools/repro-build.sh` | CI (`supply-chain`) | Two clean release builds hold the same 1573 entries, signatures aside (first run 2026-12-23); provenance statement written |
| `tools/sbom-gate.py` | CI (`supply-chain`) | No component with a CVE in CISA's KEV catalog. 2026-12-23: APK 192 components, 1 advisory (Guava, fixed in 33.7.2), 0 known exploited; API Python 65 components, 1 advisory (pypdf, fixed in 7.2.0), 0 known exploited |
| Restore drill | By hand | RPO 45.6 s, RTO 27.4 s on synthetic data |

## 3. Known open issues

| Issue | Effect | Plan |
|---|---|---|
| A remote wipe needs the phone to reach the server | An offline lost phone keeps its data behind its screen lock, the read gate and the 7-day lock | The utility's MDM wipe |
| No MFA requirement for console users; no IdP brokering or SCIM | Console sign-in is a password, plus a passkey if the user set one; access ends when the Keycloak account is disabled, by hand | SRV-SEC-1, SRV-SEC-2 |
| Hardened columns open whenever the phone is unlocked | Not only after the app's read gate | Open from round 2 |
| CVE gate covers packages, not container images | OS packages inside the images are checked only by the utility's own scanner | To add (image SBOMs into the same gate) |
| Two open, not-known-exploited advisories | Guava 33.3.1-android (deserialization memory use; the app doesn't deserialize untrusted Java objects) and pypdf 7.1.1 (crafted CMap memory use; only admins upload guides) | Upgrade both |
| Service names reach the site's DNS while a container restarts | Docker forwards a bare name such as `idp` to the host's resolver. No data goes with it. | Documented in [egress.md](egress.md) |
| Not FIPS 140-validated cryptography | Standard algorithms, but not validated modules | A FIPS build if a buyer requires it |

## 4. Proposed scope for the independent penetration test

The appliance and the app, as one release bundle and one APK, installed on the tester's hardware, with
synthetic data:

1. **External surface:** Caddy on 443: the API, the Keycloak `fieldvoice` realm, the console, OGC
   Features with GIS keys. Authentication, session handling, DPoP replay, IDOR across orgs and
   territories, upload protocol abuse (squatting, oversized and malformed chunks), export and evidence pack
   access.
2. **Phone:** a rooted test phone, an emulator, and a stock phone. Data at rest (locked and unlocked),
   exported components, deep links and the OAuth redirect, attestation bypass, certificate pinning, what a
   revoked device can still do.
3. **Appliance host:** container escape paths, secrets on disk, backup disk contents, the support bundle,
   the restore path, the release upgrade with a tampered bundle.
4. **Insider:** a dispatcher, supervisor or auditor reaching beyond their role or territory; break-glass
   abuse; audit chain tampering by a database superuser, and whether the anchors catch it.

The report's summary will replace this page.
