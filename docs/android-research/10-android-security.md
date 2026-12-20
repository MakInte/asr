# 10 — Android app security design and threat model

Status: proposal, 2026-12-10. Scope: the **phone app** (`apps/android/`, all modules in 07 §5.1) and the **phone↔server channel as seen from the phone**. Server-side controls (RLS, Keycloak hardening, object-store policy) are out of scope except where the phone depends on them. These are listed under "Server must" notes.

Checklists: OWASP **MASVS v2** (24 controls, current release v2.1.0) and **MASTG** test IDs from the MASTG repository's `master` branch as of 2026-12-10. Threat method: **STRIDE** per component.

**How to read the evidence tags**
- **[V]** means verified on 2026-12-10 against the primary source linked beside it.
- **[V-03]** means verified in [03-android-and-wake-word.md](03-android-and-wake-word.md) and not re-fetched here.
- **[U]** means unverified: plausible and widely reported, but I did not confirm it in a primary source. Test or check it before relying on it.
- **[D]** means a design judgement (this document's recommendation), not a platform fact.

---

## 0. Summary: the twelve decisions that matter most

1. **Idle audio cannot reach disk or network.** The design makes this a structural property, not just a policy. The 2 s ring buffer is a fixed, preallocated RAM type with no serialiser. Only a `RecordingSession` capability, which the state reducer creates on a local trigger, can open the FLAC writer. A test that fails the build checks that no code path leads from the ring buffer to `storage`/`sync` (§5.1). [D]
2. **No remote start, ever.** The server, FCM, managed config and other apps can *stop*, *pause* or *wipe*. Nothing off the device can *start* listening or recording. Indicators, earcons, the privacy log and the pause control are not configurable by the admin (§5.2). [D]
3. **Keys.** The Android Keystore holds a non-exportable wrapping key (StrongBox when available). Under it sits a Tink keyset for the install, and each session gets its own data key (DEK). Audio is encrypted with Tink **StreamingAead** (AES-GCM-HKDF). Room uses **SQLCipher** with a random passphrase wrapped by the Keystore key. Deleting a session's wrapped DEK after the server acknowledges it is the secure-deletion mechanism ("crypto-shredding") (§4). [D]
4. **Capture works with the screen locked, so the capture keys can't require user authentication.** Read access (playback and review) can be gated separately. On Android 15+, wrap DEKs to an unlocked-device-required key through public-key encryption (§4.3). [V: Keystore docs] [D]
5. **Device identity is a Keystore EC P-256 key that has been attested** (verified against the Google roots and the revocation list on the server). Its thumbprint binds the OIDC tokens through **DPoP (RFC 9449)**, and the same key signs every session manifest (§6). [V]
6. **Play Integrity is a signal, not a gate, for safety reports.** A failed verdict flags the report and never drops a hazard report (architecture principle 6) (§6.5). [V for API semantics] [D]
7. **Network.** Cleartext is off and only system CAs are trusted. Certificate Transparency is on (API 36 opt-in, default on API 37). Pinning is CA-level for the SaaS endpoint, and for on-prem the pin comes from the enrolment QR. DPoP binding makes stolen bearer tokens useless, which reduces how much pinning has to carry (§7). [V] [D]
8. **FCM carries no data:** `{"t":"sync"}` only, after which the app fetches over an authenticated channel. FCM is not end-to-end encrypted [V] (§7.4).
9. **Backups, screenshots, clipboard, logs, notifications:** backups excluded from both cloud and device-to-device transfer, `FLAG_SECURE` and no Recents screenshot on every screen that shows content, sensitive clipboard (or no copy), no content in logcat, and only the report type on the lock screen (§4.6–4.9). [V]
10. **Shift-bounded location with no background-location permission.** The trail stays on the phone. Only a slice attached to a report is uploaded, and the 90-minute slice should become "trail on demand" (§10). [V-03] [D]
11. **Distribution:** a private app through Managed Google Play for fleets. If listed publicly on Play, it is treated as an employee-monitoring app under the Stalkerware policy (persistent notification, `IsMonitoringTool`, store disclosure) (§5.4, §9). [V]
12. **Supply chain:** Gradle dependency verification (bootstrap output reviewed), a pinned wrapper checksum, model files bundled in the signed app or verified against a signed manifest, and Play App Signing (§8). [V]

---

## 1. System model

### 1.1 Assets

| ID | Asset | Where on the phone | Sensitivity | Why it matters |
|---|---|---|---|---|
| A1 | **Idle audio** (2 s ring buffer, KWS features) | RAM only | Critical | Bystander speech and the worker's private life. It must never persist (wiretap and all-party-consent law, 01 §5.1) |
| A2 | Report audio (FLAC chunks, pre-roll) | Files, encrypted | High | Personal data of the worker and bystanders, and evidence |
| A3 | Transcripts (draft or final), extracted fields, AI results | Room (SQLCipher) | High | Personal data, safety-critical content |
| A4 | Location trail (90 min idle ring) and the slices attached to reports | Room and file ring, encrypted | High | Precise geolocation is sensitive personal information (CPRA). It is also an employee-monitoring vector |
| A5 | Sensor and context events (`events.jsonl`) | Files, encrypted | Medium | Activity and movement inference |
| A6 | Credentials: refresh token, access token, DPoP key, enrolment state | Keystore, encrypted file, RAM | Critical | Account takeover, impersonating the device, uploading fake evidence |
| A7 | Cryptographic keys (wrapping key, keyset, DEKs, SQLCipher passphrase) | Keystore, `no_backup` | Critical | Unlock A2–A5 |
| A8 | Integrity of evidence (chunk hashes, signed manifest, clock anchors) | Manifest | High | Hazard reports drive dispatch, and evidence may be used in disputes or litigation |
| A9 | The **capture capability itself** (mic + location FGS) | Process | Critical | Abusing it turns the app into a covert surveillance tool |
| A10 | Org config (managed config, server URL, pins) | Restrictions bundle, prefs | Medium | Redirecting uploads, weakening controls |
| A11 | Models and native libraries (sherpa-onnx, onnxruntime, KWS and VAD models) | APK / app files | High | A tampered wake model raises the recording rate. A parser bug gives code execution from audio |
| A12 | Privacy log (per-shift transparency record) | Room, hash-chained | Medium | The worker's evidence of what was and wasn't captured |

### 1.2 Actors (threat agents)

| ID | Actor | Capability assumed | Main goals |
|---|---|---|---|
| T1 | **Thief / finder of a lost phone** | Physical possession. The phone may be locked or unlocked (left in a truck). Off-the-shelf forensic tools; may root or flash it | Read reports, audio and location; use the session to file or read reports |
| T2 | **Malicious co-worker** | Brief physical access to an *unlocked* phone; knows the wake word; shares the truck | Listen to playback, file a fake report as the victim, delete reports, enable recording to spy |
| T3 | **Malicious app on the device** | Unprivileged app with normal permissions. Can send intents, broadcasts and media keys, draw overlays if granted, read shared storage, abuse accessibility if the user grants it | Trigger recording, steal data through IPC, intercept PendingIntents, tapjack the confirm step |
| T4 | **Network attacker** | Hostile Wi-Fi or captive portal, rogue base station, TLS-inspecting middlebox, possibly a CA it can get to mis-issue | Read or alter uploads, steal tokens, replay requests, inject fake results |
| T5 | **Compromised server / tenant breach** | Controls the API responses, FCM sends, config served to the device; maybe the object store | Turn the fleet into bugs (remote listening), exfiltrate data, push malicious models or config |
| T6 | **Curious manager / insider (admin)** | Legitimate dashboard and MDM rights within one org | Track workers off-shift, listen beyond what's needed, silently raise collection |
| T7 | **Supply-chain attacker** | Compromises a dependency, Gradle plugin, model download, CI or signing key | Ship malicious code in a signed update |
| T8 | **Rooted owner / reverse engineer** (the worker themselves) | Full control of their own device; Frida | Fake evidence (location, time, audio), dodge controls, extract the API surface |

### 1.3 Trust boundaries

```
TB1  Mic/GPS hardware → AudioRecord / FusedLocation         (OS mediates; privacy indicators)
TB2  App process ↔ other apps                               (Binder IPC: intents, PendingIntents,
                                                              media keys, tiles, widgets, notifications)
TB3  App process ↔ app-private storage                      (FBE at rest; attacker with root crosses it)
TB4  App process ↔ Android Keystore / TEE / StrongBox       (keys never enter the process)
TB5  Device ↔ network                                       (TLS 1.3; DPoP; pinning)
TB6  Device ↔ server API (tenant)                           (authn/authz; server is semi-trusted, T5)
TB7  Device ↔ FCM (Google)                                  (not E2E; untrusted content)
TB8  Device ↔ MDM / managed config / Play                   (admin-trusted config; validated)
TB9  Build/CI ↔ dependency repos, model hosts, Play signing (supply chain)
```

### 1.4 Data-flow diagram (phone side)

```
                 ┌──────────────────────────── App sandbox (UID) ───────────────────────────────┐
 [Mic]─TB1─► AudioRecord ─► RingBuffer(2 s, RAM, fixed) ─► KWS+VAD (native, sherpa-onnx)       │
                 │               │  (no serializer)          │ Detection(t, score) only        │
                 │               ▼                            ▼                                 │
                 │      [RecordingSession capability] ◄─ StateReducer ◄─ local triggers ─TB2──── notification action /
                 │               │ (only on local trigger)      ▲    (PendingIntent immutable,     tile / widget / media key /
                 │               ▼                              │     explicit, non-exported)      in-app button
                 │   FLAC writer ─► Tink StreamingAead(DEK_s) ─► files/sessions/<ulid>/*.enc ─TB3─┐
 [GPS]─TB1─► FusedLocation ─► TrailRing(90 min, enc) ─► slice on report ──────────────────────────┤
                 │                                                                                 │
                 │   Room+SQLCipher: session rows, wrapped DEKs, transcripts, privacy log ◄──────┤
                 │                 ▲ passphrase unwrapped by K_wrap                               │
                 │   Keystore(TB4): K_wrap (AES-256-GCM), K_dev (EC P-256 sign, attested),        │
                 │                  K_read (EC P-256 agree, unlocked-device-required, API 35+)    │
                 │                                                                                 │
                 │   UploadWorker ─► OkHttp (TLS1.3, CT, CA pins) ─TB5/TB6─► PUT /sessions/{id}/chunks/{seq}
                 │      Authorization: DPoP <AT>, DPoP: <proof signed by K_dev>, Content-Digest: sha-256
                 │      POST /sessions/{id}/commit  (JWS manifest signed by K_dev + Play Integrity token)
                 │   FCM ─TB7─► {"t":"sync"} ─► SyncWorker ─► GET /devices/me/inbox (DPoP) ─► results
                 │   Managed config ─TB8─► ConfigValidator (allowlist + caps) ─► ToolConfig
                 │   Review UI (FLAG_SECURE) ◄─ decrypt via K_read (device unlocked) ─► playback/TTS
                 └───────────────────────────────────────────────────────────────────────────────────┘
```

---

## 2. STRIDE threat model per component

Residual risk is rated **L/M/H** after the mitigations are in place. "Req" refers to the requirement IDs in §11.

### 2.1 C1 — CaptureService, audio pipeline, wake word

| STRIDE | Threat | Actor | Mitigation | Residual |
|---|---|---|---|---|
| S | Another app forges a "start recording" trigger (intent to the service, notification action, widget broadcast) | T3 | Service and receivers `exported=false`. Notification and widget actions are **explicit + `FLAG_IMMUTABLE`** PendingIntents [V: [PendingIntent risks](https://developer.android.com/privacy-and-security/risks/pending-intent)]. Android 14 throws on mutable implicit PendingIntents and delivers implicit intents only to exported components [V: [Android 14 behaviour changes](https://developer.android.com/about/versions/14/behavior-changes-14)]. Req SEC-03, SEC-23 | L |
| S | Another app injects a media-button key event to start recording (any app can dispatch media keys to the active media session) [U: test `AudioManager.dispatchMediaKeyEvent` against our session] | T3 | Media-button trigger is **off by default**. When enabled: double-press pattern, only while a headset route is active, start earcon, privacy-log entry. Shown as a residual risk in the settings text | M |
| S | Someone nearby (co-worker, radio, TV) says the wake word | T2 | Start earcon + notification state + max length + silence auto-stop (07 §2). Optional opt-in wearer verification (07). Every recording appears in the privacy log | M |
| T | Tampered KWS model (lower threshold, broader keywords) raises the false-accept rate, so the app records much more | T5/T7/T8 | Models bundled in the signed AAB, or downloaded only against an **offline-signed** manifest with sha256 checked before load. The threshold has a floor in code. Server monitors false-accept rate (07 §7) | L |
| R | Worker denies having recorded, or claims the app recorded without a trigger | T8/T6 | Privacy log entry per recording (trigger type, KWS score, start/stop reason), hash-chained and synced to `audit_event` | L |
| I | **Idle audio persisted or sent** (bug, debug feature, crash dump, analytics SDK) | all | §5.1 structural isolation; no third-party analytics or crash SDK with access to audio; `debuggable=false`; ArchUnit/Konsist test; MASTG-TEST-0207 runtime scan in CI | L |
| I | Memory scraping of the ring buffer or DEK on a rooted phone | T8/T1 | Out of scope for an unprivileged threat model. A single preallocated buffer, zeroed on Pause/Off, with no copies | M (rooted) |
| D | OEM killer stops listening; mic silenced by a phone call or the system toggle | env | Paused state with spoken notice; "tap to resume" notification (03 §4.2) | M (availability) |
| E | Native parser bug (sherpa-onnx/onnxruntime) exploited through crafted audio. Anyone who can speak near the phone controls the input | T2/T5 | Keep native libs updated (SBOM + CVE scan); PIC + stack canaries (MASTG-TEST-0222/0223); fuzz the frame and feature path; no exported native entry points | M |

### 2.2 C2 — Context sources and location trail

| STRIDE | Threat | Mitigation | Residual |
|---|---|---|---|
| S | Mock location or Frida-spoofed GPS used to fake a report location | Mark `Location.isMock()` in events; server flags; Play Integrity/attestation on commit. A rooted owner can still fake it | M (T8) |
| T | Clock tampering shifts the trail/audio alignment | Monotonic `elapsedRealtimeNanos` anchors (07 §1.2) + server receive time; record UTC anchor drift | L |
| I | Trail used for off-shift tracking or commute inference | Shift-bounded collection; pause stops location; trail never uploaded by itself; slice-on-report; retention caps (§10) | M (policy-dependent, T6) |
| I | Location leaked through notifications, logs, FCM, crash reports | Rules in §4.7–4.9, §7.4 | L |
| E | `ACCESS_BACKGROUND_LOCATION` requested later "for convenience" | Not declared; a CI manifest check fails the build if it appears | L |

### 2.3 C3 — Local storage (files, Room, keys)

| STRIDE | Threat | Mitigation | Residual |
|---|---|---|---|
| I | Stolen phone, **locked**: forensic extraction | Android file-based encryption, plus app-layer encryption with Keystore-wrapped keys. On API 35+, read keys need the device unlocked (§4.3) | L (patched device) / M (old, unpatched device) |
| I | Stolen phone, **unlocked**, or co-worker access | App lock for the review/playback screens (re-auth after inactivity; §4.4); local audio deleted soon after ack; remote revoke + wipe (§6.6) | M |
| I | Backups or device-to-device transfer copy the data | `allowBackup=false` + `dataExtractionRules` exclude everything for cloud **and** device-transfer (some OEMs ignore `allowBackup=false` for D2D on Android 12+) [V: [Auto Backup](https://developer.android.com/identity/data/autobackup)] | L |
| I | Data written to external/shared storage or cache by a library | Write only through the `storage` module API; MASTG-TEST-0200/0201/0202 | L |
| T | Ciphertext modified on disk (root) | StreamingAead is authenticated: "impossible to change the encrypted plaintext … without being detected" [V: [Tink Streaming AEAD](https://developers.google.com/tink/streaming-aead)]. Associated data = `ulid‖seq` stops chunks being swapped between sessions | L |
| D | Keystore key invalidated (lock screen removed, OEM bug) leaves queued reports undecryptable | Capture keys are not auth-bound. Queue sends ciphertext + server-wrapped DEK where §4.3 hardened mode applies. Detect `KeyPermanentlyInvalidatedException` and surface it | M |
| R | Local deletion of an unsent report by a co-worker | Local deletion of un-acked sessions requires device credential; privacy-log entry | L |

### 2.4 C4 — Sync/upload and API client

| STRIDE | Threat | Mitigation | Residual |
|---|---|---|---|
| S | Stolen access token replayed from another machine | **DPoP**: tokens bound to K_dev's JWK thumbprint (`cnf.jkt`). Proof has `htm`, `htu`, `iat`, `jti`, `ath`, and a server nonce [V: [RFC 9449](https://www.rfc-editor.org/rfc/rfc9449.html)]. K_dev non-exportable [V: [Keystore](https://developer.android.com/privacy-and-security/keystore)] | L |
| S | Fake device (emulator or script) enrolls and uploads | Key attestation at enrolment, checked on the server against the Google roots + CRL [V: [Key attestation](https://developer.android.com/privacy-and-security/security-key-attestation)] + Play Integrity | L |
| T | Chunk altered in transit or by a TLS-inspecting proxy | TLS 1.3 + `Content-Digest: sha-256` per chunk ([RFC 9530](https://www.rfc-editor.org/rfc/rfc9530.html), not re-read) + signed manifest listing every chunk hash; server rejects mismatches with 409 and never overwrites a committed chunk | L |
| T | Evidence fabricated on a rooted device (signed by a genuine key) | Attestation proves the key, not the content. Flag sessions whose commit-time integrity verdict is weak | M (T8) |
| R | "I never sent that report" | Manifest signed by the device key + user binding through the token + privacy log | L |
| I | Metadata leaks (URLs with ids, query strings) | ULIDs only; no PII in paths or query strings; no `Referer` | L |
| D | Upload starvation (Doze, Android 16 job quotas while the FGS runs) | Expedited work for hazards; user-initiated data transfer jobs for large uploads (03 §4.3) | M |
| E | Server returns objects that make the client act (URLs to fetch, code, config) | The client never follows server-supplied absolute URLs outside the pinned origin; never loads code; config passes through the allowlist validator | L |

### 2.5 C5 — FCM handler and result fetch

| STRIDE | Threat | Mitigation | Residual |
|---|---|---|---|
| S | Forged push (compromised server or FCM credentials) tells the app to do something | The push carries only `{"t":"sync"}`. Every command comes from an authenticated fetch, and commands are server-signed and **cannot include start-recording** | L |
| I | Push content visible to Google or intermediaries | No content in the push. FCM is "not end-to-end encrypted" [V: [FCM message types](https://firebase.google.com/docs/cloud-messaging/customize-messages/set-message-type)] | L |
| D | Push flood drains the battery | Coalesce with WorkManager unique work; rate-limit fetches | L |

### 2.6 C6 — Review UI, playback, TTS, notifications

| STRIDE | Threat | Mitigation | Residual |
|---|---|---|---|
| S | Tapjacking or overlay on "Confirm" (hazard severity, location) | `HIDE_OVERLAY_WINDOWS` on review activities [V: [Sensitive activities](https://developer.android.com/security/fraud-prevention/activities)]; `filterTouchesWhenObscured` on confirm buttons | L |
| I | Screenshots, screen recording, Recents thumbnail, casting | `FLAG_SECURE` + `setRecentsScreenshotEnabled(false)` + Compose dialog `SecureFlagPolicy.SecureOn` (MASTG-TEST-0291..0294) | L |
| I | Lock-screen notification shows transcript ("Transformer down on NH-48…") | Lock-screen `VISIBILITY_PRIVATE` with a public version showing type + severity only. Full text after unlock (org option: `none`). MASTG-TEST-0315 | L |
| I | Spoken summary (TTS) heard by bystanders | Inherent to the voice UX. Org setting to read summaries only on a headset route | M |
| I | Clipboard / IME learning on transcript edits | No copy by default, or `EXTRA_IS_SENSITIVE` [V: [Clipboard](https://developer.android.com/privacy-and-security/risks/secure-clipboard-handling)]; `IME_FLAG_NO_PERSONALIZED_LEARNING` on edit fields [U]; MASTG-TEST-0258 | L |

### 2.7 C7 — Enrolment and auth (AppAuth, Keycloak)

| STRIDE | Threat | Mitigation | Residual |
|---|---|---|---|
| S | Authorization code interception through a malicious app claiming the redirect | PKCE + https App Link redirect (verified links) [V: [AppAuth-Android](https://github.com/openid/AppAuth-Android): RFC 8252, Custom Tabs, App Links API 23+]; `state` validated; MASTG-TEST-0393 | L |
| S | Phished or replayed enrolment QR | QR holds a single-use, 15-minute enrolment code bound to the org, useless without the user's OIDC login and a fresh attested key | L |
| T | WebView-based login spoofing | No WebView. AppAuth uses Custom Tabs ("WebView is not supported") [V] | L |
| E | Shared phone: the next user inherits the previous user's session or data | Per-user key alias. Sign-out = upload or explicitly discard, then delete the user's keys (crypto-shred) | L |

### 2.8 C8 — IPC surface (exported components)

Inventory and rules are in §8.1. Main threats: intent spoofing (S), data leaks through exported providers (I), PendingIntent hijack (E), deep-link abuse (T). Residual risk is **L** if §8.1 holds, which the CI manifest diff enforces.

### 2.9 C9 — Build, dependencies, models, signing

| STRIDE | Threat | Mitigation | Residual |
|---|---|---|---|
| T | Malicious dependency or plugin | Gradle dependency verification (checksums + PGP); review the bootstrap output ("it trusts whatever is currently in your repositories") [V: [Gradle: Securing dependencies](https://docs.gradle.org/current/userguide/securing_dependencies.html)]; `distributionSha256Sum` [V: [Gradle security best practices](https://docs.gradle.org/current/userguide/best_practices_security.html)]; no dynamic versions; SCA (MASTG-TEST-0272/0274) | M |
| T | Signing key theft | Play App Signing (Google holds the app signing key; upload key can be reset) [V: [Play App Signing](https://support.google.com/googleplay/android-developer/answer/9842756)]; upload key in a CI HSM/secret manager with two-person release | L |
| E | Debuggable build or WebView debugging in production | MASTG-TEST-0226/0227 as CI gates | L |

### 2.10 Cross-cutting: the compromised server (T5) and curious insider (T6)

The phone can't stop a compromised server from reading what was uploaded. It *can* make sure a compromised server or insider **cannot widen collection**:
- There is no remote start (§5.2).
- Managed or server config can only *tighten* within hard caps compiled into the app: maximum recording length, retention, location precision. No setting turns off indicators, earcons, the privacy log, pause, or the shift boundary.
- No server-supplied code or models without the **offline release-signing key** (separate from TLS and API keys).
- The trail is sent only as slices attached to reports, so the server never gets continuous location.
- The privacy log is visible to the worker on the device, so silent changes are detectable. Config changes are logged with their source.

Residual: **M**. A malicious app *update* signed through Play is the remaining path (§8.3).

---

## 3. Platform baseline

- **minSdk.** 07 says minSdk 26. Recommendation: **minSdk 29 for the product** [D]. API 29+ removes background clipboard access [V: clipboard page] and is the oldest level where scoped storage and background-location separation apply. The hardened key mode in §4.3 needs **API 35**, so it is gated at runtime. MDM can enforce `minimumApiLevel` [V: [AMAPI Policy](https://developers.google.com/android/management/reference/rest/v1/enterprises.policies)].
- **targetSdk 36** matches Play's requirement: new apps and updates must target API 36 from 31 Aug 2026 [V: [target SDK](https://developer.android.com/google/play/requirements/target-sdk)]. Permanently private org apps are exempt from that requirement [V, same page]. Keep 36 anyway.
- **Attestation verification library:** Google now recommends its Kotlin [keyattestation](https://github.com/android/keyattestation) library over custom verifiers [V: key attestation page]. Use it on the server.

---

## 4. Data at rest

### 4.1 Key hierarchy (baseline, all supported API levels)

```
Android Keystore (TEE; StrongBox if FEATURE_STRONGBOX_KEYSTORE and algorithm supported)
 ├─ K_wrap/<userId>   AES-256-GCM, PURPOSE_ENCRYPT|DECRYPT, non-exportable,
 │                    randomized encryption required (default), no user-auth binding
 │     └─ wraps ─► Tink keyset "install" (AndroidKeysetManager, master key URI android-keystore://…)
 │                   stored in noBackupFilesDir/keysets/<userId>.pb
 │     └─ wraps ─► SQLCipher passphrase (32 random bytes) → noBackupFilesDir/db.key.enc
 │     └─ wraps ─► refresh token → noBackupFilesDir/auth.enc
 ├─ K_dev             EC P-256, PURPOSE_SIGN, SHA-256, attested (challenge from server),
 │                    StrongBox preferred → device identity, DPoP proofs, manifest JWS
 └─ K_read/<userId>   (hardened mode, API 35+) EC P-256 PURPOSE_AGREE_KEY,
                      setUnlockedDeviceRequired(true)  — see §4.3

Per session s:  DEK_s = fresh Tink StreamingAead keyset (AES256_GCM_HKDF_1MB)
                wrapped by K_wrap (baseline) or HPKE-to-K_read.pub (hardened)
                stored in Room row session_key(ulid, wrapped_dek, mode)
                AAD for chunk n = "fv1|" + ulid + "|" + n
```

Facts this relies on:
- Keystore key material "never enters the application process", and hardware-bound keys can't be extracted even if the OS is compromised, though they can still be *used* on the device [V: [Keystore](https://developer.android.com/privacy-and-security/keystore)].
- StrongBox (API 28+) supports AES-128/256, ECDSA/ECDH P-256, HMAC-SHA256 and RSA-2048. It is "slower, more resource-constrained", and generation throws `StrongBoxUnavailableException` when it can't comply, so fall back to TEE [V, same page].
  - Use StrongBox only for K_wrap and K_dev, which are used rarely: once per session or request. Never use it on the per-frame audio path, because Tink does the bulk crypto in software with the unwrapped DEK [D].
- Tink's `AndroidKeysetManager.Builder.withMasterKeyUri("android-keystore://…")` exists and supports a StrongBox master key [V: [source](https://github.com/tink-crypto/tink-java/blob/main/src/main/java/com/google/crypto/tink/integration/android/AndroidKeysetManager.java)].
- Jetpack `security-crypto` (EncryptedFile/EncryptedSharedPreferences): "Deprecated all APIs in favour of existing platform APIs and direct use of Android Keystore" (1.1.0-alpha07/beta01, 2025) [V: [release notes](https://developer.android.com/jetpack/androidx/releases/security)]. Don't use it.

### 4.2 Audio and file encryption (Tink StreamingAead)

- **Stream directly:** FLAC encoder → `StreamingAead.newEncryptingStream(out, aad)` → `sessions/<ulid>/audio/NNNN.flac.enc`. No plaintext temp file. FLAC chunking at 30 s gives natural boundaries. Each chunk is its own stream, so a crash loses at most the open chunk [D].
- **Key type: `AES256_GCM_HKDF_1MB`**, or `_4KB` if memory-constrained. Tink: segmented, each segment authenticated, nonce prefix random, "Nothing about the plaintext is known, except its length", and segments can't be removed or reordered [V: [Tink Streaming AEAD](https://developers.google.com/tink/streaming-aead)].
  - Length leaks speech duration. Accept it [D].
- **Associated data** binds ulid and sequence, so chunks can't be swapped between sessions. Associated data isn't secret [V], so never put PII in it.
- `events.jsonl`, `trail.jsonl` and `draft.json` use the same DEK with distinct AAD labels.
- **Truncation:** Tink's docs don't explicitly cover truncation [V: the page "does not explicitly address truncation"], and a finished chunk's length isn't authenticated across files anyway. The manifest's chunk count + per-chunk sha256, signed by K_dev, closes this end to end [D].

### 4.3 Hardened mode for data the phone captures while locked (API 35+, SHOULD)

The problem: recording happens in a pocket with the screen locked, so K_wrap must be usable while locked. A thief who roots a locked phone after first unlock can then use K_wrap through the OS to decrypt queued audio.

The Keystore offers an asymmetric escape hatch. With `setUnlockedDeviceRequired(true)`, **public-key operations stay allowed while the device is locked**, and the docs suggest exactly this kind of pattern for "encrypt data while the device is locked such that it can only be decrypted while the device is unlocked" [V: [KeyGenParameterSpec.Builder](https://developer.android.com/reference/android/security/keystore/KeyGenParameterSpec.Builder)]. Bugs in this feature on Android 12–14 (keys deleted when the lock screen is removed; face unlock not re-authorising) are "fixed in Android 15" [V, same page], hence the API 35+ gate.

Design [D]:
1. K_read = Keystore EC P-256 `PURPOSE_AGREE_KEY` with `setUnlockedDeviceRequired(true)`. Export its public key once.
2. Per session: wrap DEK_s with HPKE/ECIES to `K_read.pub` (Tink `HybridEncrypt`, done in software, which needs no unlock). Also wrap DEK_s to the **org's server public key** (`org_upload_pub`, delivered at enrolment and signed by the server's offline key).
3. **Upload works while locked.** Upload ciphertext chunks + `wrapped_dek_for_server`; the server decrypts after receipt. This gives app-layer end-to-end protection from the phone to the processing worker, so TLS-terminating proxies, CDNs and object-store leaks see only ciphertext.
4. Local playback needs the ECDH unwrap with K_read, which only works when unlocked.
5. Ingestion cost: one HPKE decrypt per session on the server. Chunk hashes are computed over **ciphertext** for transport (Content-Digest) and over **plaintext** in the signed manifest (verified by the server after decryption).

Don't make the baseline depend on this. Ship baseline first and enable hardened mode by device capability [D].

### 4.4 Read gate: app lock for content screens (SHOULD)

- Screens that show content (report list, transcript, playback, map) require the device credential or a strong biometric if the app was idle for more than N minutes (org config, default 5).
- Implement the gate with a Keystore key using `setUserAuthenticationParameters(timeout, AUTH_BIOMETRIC_STRONG | AUTH_DEVICE_CREDENTIAL)` [V: Keystore docs]. Wrap a small "UI session token" with it, so the gate is enforced by the Keystore and not by a boolean.
- **Don't** use `setInvalidatedByBiometricEnrollment(false)` on this key. Default invalidation on new enrolment stops an attacker who knows the PIN from enrolling their own fingerprint [V: KeyGenParameterSpec docs].
- Hands-free voice confirmation ("confirm"/"cancel") stays available without unlock, because it only confirms a summary that was already spoken. It can't browse history [D].

### 4.5 Key invalidation and user change

| Event | Effect | Mechanism |
|---|---|---|
| User signs out / shift hand-off on a shared phone | Must upload or explicitly discard (with confirmation) that user's unsent sessions, then delete `K_wrap/<user>`, `K_read/<user>`, the keyset file and token file. Data becomes cryptographically unreadable | Per-user aliases [D] |
| Lock screen removed or reset by admin | Auth-bound keys (read gate) are "irreversibly invalidated" [V]. Capture keys are not, by design. Force re-enrolment of the read gate | `KeyPermanentlyInvalidatedException` handling |
| New biometric enrolled | Read-gate key invalidated (default) [V] → require device credential, regenerate | same |
| Device revoked (server) | App gets `401 device_revoked` → full local wipe (§6.6) | server-signed command |
| App reinstall | Keystore entries of the old install are not usable [U: Keystore keys are deleted on uninstall]. Restored backups would be ciphertext without keys, which is why backups are disabled | §4.6 |
| Device must have a secure lock screen | Enrolment refused if `KeyguardManager.isDeviceSecure()` is false. MDM `passwordPolicies` can enforce it [V: AMAPI] | [D] |

### 4.6 Backups and device transfer

- Default `allowBackup` is `true`. Set it to `false` explicitly. On Android 12+, some OEMs keep doing device-to-device transfer despite `allowBackup=false` [V: [Auto Backup](https://developer.android.com/identity/data/autobackup)].
- Therefore ship `android:dataExtractionRules` with `<cloud-backup>` and `<device-transfer>` that exclude `root`, `file`, `database`, `sharedpref`, `external` and the `device_*` domains. Also exclude from `<cross-platform-transfer>` (Android 16 QPR2+) [V, same page].
- Also ship `fullBackupContent` excluding everything for API ≤ 30 [V].
- Keep keysets, tokens and the DB passphrase under `getNoBackupFilesDir()`, which is always excluded [V].
- The FCM token must not be restored. Google's own guidance lists FCM tokens as typical excludes [V].
- Test: MASTG-TECH-0127/0128, MASTG-TEST-0216/0262.

### 4.7 Screenshots, screen capture, overlays

- `FLAG_SECURE` on all activities that show content [V: [Sensitive activities](https://developer.android.com/security/fraud-prevention/activities)].
  - Caveat from Google: it covers only about 70% of devices on API ≤ 30 (keyboard taps may be recorded) [V, same page]. Another reason for minSdk 29+ and MDM `screenCaptureDisabled` [V: AMAPI].
- `Activity.setRecentsScreenshotEnabled(false)` ("never take a screenshot … for recents") [V: [Activity reference](https://developer.android.com/reference/android/app/Activity)]. Compose dialogs need `SecureFlagPolicy.SecureOn` (MASTG-TEST-0294).
- Android 14 screenshot *detection* (`DETECT_SCREEN_CAPTURE`) only notices hardware-button screenshots, not adb [V: [screenshot detection](https://developer.android.com/about/versions/14/features/screenshot-detection)]. Android 15 adds `WindowManager.addScreenRecordingCallback` [V: [Android 15 features](https://developer.android.com/about/versions/15/features)].
  - With FLAG_SECURE these are redundant. Use them only to write a privacy-log entry if an org disables FLAG_SECURE for training videos [D].
- `HIDE_OVERLAY_WINDOWS` on review/confirm activities [V].

### 4.8 Clipboard and keyboard

- Transcript text is not copyable by default. Where copying is enabled (an org option), set `ClipDescription.EXTRA_IS_SENSITIVE` [V: [clipboard](https://developer.android.com/privacy-and-security/risks/secure-clipboard-handling)].
- Android 13+ auto-clears the clipboard and Android 12+ shows a paste toast [V, same page].
- Edit fields: no personalised IME learning [U], `inputType` without `textAutoComplete` suggestions persisting (MASTG-TEST-0258).

### 4.9 Logs, crash reports, telemetry

- **Release builds:** strip `Log.v/d/i` with R8 `-assumenosideeffects`. A single `SafeLog` facade with an allowlist of event names and numeric fields; never transcript text, coordinates, user IDs, tokens or URLs with IDs. MASTG-TEST-0203/0231 [D].
- **Crash reporting:** a self-hosted OpenTelemetry/Sentry-style endpoint, or none. Strip breadcrumbs and do not attach logcat. No third-party analytics SDK with mic or location access (Play's Spyware policy names SDKs that record audio "without explicit user consent and policy-compliant functionality") [V: [Play policy](https://support.google.com/googleplay/android-developer/answer/9888380)].
- Phone telemetry (battery, KWS false accepts/h, queue lag) is aggregate numbers only.

### 4.10 Secure deletion after server acknowledgement

- **Flash storage + FBE:** overwriting files doesn't reliably erase them on flash. The reliable primitive is **deleting the key** [D].
- **Ack definition:** the server returns `committed` only after (a) every chunk's hash matches the signed manifest, (b) the object store confirms durable write, and (c) for hardened mode, a test decrypt succeeded. The ack body is server-signed and names `{ulid, chunk_count, manifest_sha256}`.
- **On a valid ack:**
  1. Mark the session `acked` in Room.
  2. When local retention expires, delete the `session_key` row (the wrapped DEK). This is the crypto-shred point.
  3. Delete the files.
  4. Run `PRAGMA secure_delete=ON` (set at DB open) and checkpoint the WAL.
- **Local retention after ack** (managed config, capped): default *until the report is confirmed or 24 h, whichever comes first*. Playback after that streams from the server. Hazard sessions: same, because the server holds the evidence.
- **Never delete un-acked sessions automatically**, not even on a long offline period. A lost hazard report is worse than retained data [D, matches 07 principle 1].

---

## 5. The always-on microphone

### 5.1 Making sure idle audio is never stored or sent (structural design)

| Layer | Control | Type |
|---|---|---|
| Types | `IdleRing` (in `core-audio`) is a preallocated `ShortArray(32 000)` (2 s × 16 kHz). Its only read API is `forEachFrame { kws.accept(it) }`. It has no `toByteArray`, no `Parcelable`, no `Serializable` and no `copyTo(OutputStream)` | [D] |
| Capability | The `FlacChunkWriter` constructor takes a `RecordingSession` token. `RecordingSession` has an `internal` constructor that only `StateReducer` can call, and only on `Event.LocalTrigger(type)` where `type ∈ {WAKE, BUTTON, TILE, WIDGET, NOTIFICATION, MEDIA_KEY}` | [D] |
| Module graph | `storage`, `sync` and `capture-sdk` can't depend on the `IdleRing` class. Enforced by a Konsist/ArchUnit rule run in CI (fails the build) | [D] |
| Pre-roll | The persisted pre-roll is capped at **≤ 2 s** in code. Default 0.5 s before wake-word *end*, so the wake phrase plus a short guard. Shown in onboarding. The final value is a **legal-review item** (01 §5.1) | [D] |
| KWS output | `Detection(t_mono, keywordId, score)` only. No embeddings or frames leave native code. False-accept *diagnostic audio capture* is off by default; if ever enabled it is per-user, opt-in, shows its own indicator, and is time-boxed | [D] |
| Zeroisation | Ring buffer and native KWS state are zeroed on `Pause`, `Off` and `onTrimMemory(RUNNING_CRITICAL)`. A best-effort limit in the JVM; documented as residual | [D] |
| No draft STT on idle audio | On-device ASR runs only on `RecordingSession` audio | [D] |
| Verification | CI instrumented test: play a 60 min idle corpus with marker tones through a virtual mic, then (1) scan the app sandbox for any file growth during idle, (2) use Frida hooks on `FileOutputStream`, `RandomAccessFile`, `okhttp3.RealCall` and `android.util.Log` to assert zero bytes while state ≠ Recording, (3) assert no marker-tone fingerprint in pcap or in any file (MASTG-TEST-0207, 0206) | §12 |

### 5.2 Resisting use as a covert surveillance tool (employer or attacker)

Requirements that can't be configured away [D]:
1. **Visible state, always.**
   - Persistent FGS notification with the state word (Listening, Recording 0:23, Paused).
   - The OS mic indicator is always shown while capturing and can't be hidden (Android 12+) [V-03: [privacy indicators](https://source.android.com/docs/core/permissions/privacy-indicators)].
   - Start and stop earcons on every recording.
   - An optional LED/flash cue for bystanders (org setting, on by default in all-party-consent jurisdictions).
2. **Only local starts.** Listening (shift) starts only from a visible user action. Android 14+ forbids creating a mic FGS from the background anyway [V-03]. Recording starts only from the local triggers in §5.1.
   - The server, FCM, managed config, other apps and accessibility services get **no API** to start either.
   - Remote commands allowed: `pause`, `end_shift`, `wipe`, `sync`, `config_update` (tighten-only).
3. **Pause is the user's.**
   - One-tap Pause in the notification, Quick Settings tile, in-app, and by voice ("pause listening"). Pause stops mic **and** location.
   - Auto-resume only by explicit user action, or the user's own pre-chosen timer.
   - Admins can't disable Pause.
   - What the server sees about pauses is a **policy decision for each org's works council or legal review**. Default: "listening unavailable" intervals without a reason code, so pauses aren't punishable details [D].
4. **Shift boundary.**
   - Max shift length (default 12 h, cap 16 h) → auto end with a notification.
   - Optional "end shift when the phone stays at the home geofence" is off by default, because it needs a home location.
5. **Per-shift privacy log (on device, user-visible).** Append-only, hash-chained (each entry stores the sha256 of the previous one), stored in SQLCipher and synced to `audit_event`. Entries:
   - shift start/end;
   - pause/resume;
   - each recording: trigger, KWS score, start/stop reason, duration, uploaded-at;
   - location mode changes;
   - every remote command received and its outcome;
   - every managed or remote config change, with old/new values and source;
   - app-lock events;
   - wipe requests.

   The worker can view and export it (PDF/JSON). The "What your manager can see" page derives from the same data.
6. **Tighten-only config.** Remote and managed config pass through `ConfigValidator`:
   - an allowlist of keys;
   - hard caps compiled into the app (max recording ≤ 5 min, local retention ≤ 7 days, idle trail ≤ 90 min, pre-roll ≤ 2 s);
   - unknown keys ignored and logged.
7. **No hidden mode.** No launcher-icon hiding, no notification suppression, no "silent recording" flag anywhere in code. A unit test greps the manifest and resources for `setComponentEnabledSetting` on the launcher activity.

### 5.3 Attackers who try to make the app listen

| Path | Result with the design above |
|---|---|
| Malicious app sends intents/broadcasts | No exported start path (§8.1). Media-key path is off by default (§2.1) |
| Accessibility-service malware taps "Start shift" / "Record now" | Possible if the user granted accessibility (OS-level compromise). Visible indicators and earcons still fire. `appAccessRiskVerdict` from Play Integrity reports apps that are `CONTROLLING` [V: [verdicts](https://developer.android.com/google/play/integrity/verdicts)]: show a warning and flag the session. Residual **M** |
| Compromised server | Can't start, only tighten or stop. Can push a malicious *app update* only if it also holds the Play upload key + console access (§8.3) |
| Rogue admin via MDM | Can force-install and configure. **Can't** grant the mic permission silently [U: Android 12+ blocks admins from granting sensor permissions in personally-owned work profiles; verify for fully managed devices]. Can't remove indicators. Every config change is in the privacy log |

### 5.4 Play policy compliance (mic and location)

| Requirement | Source | How we comply |
|---|---|---|
| Prominent in-app disclosure *before* the runtime prompt; must say what data is collected and how it is used; affirmative action; navigating away is not consent | [V: [User Data policy](https://support.google.com/googleplay/android-developer/answer/10144311)] | Onboarding screens for mic (wake word + recordings) and location (shift trail), each with "Agree" before `RECORD_AUDIO` / `ACCESS_FINE_LOCATION` |
| Handle personal data securely, "transmitting it using modern cryptography" | [V, same] | §4, §7 |
| Data safety section accurate | [V, same] | Declare: audio (collected, not shared), precise location, user IDs; encrypted in transit; deletion on request |
| FGS type declarations (microphone, location) with feature description and video | [V-03: [FGS declaration](https://support.google.com/googleplay/android-developer/answer/13392821)] | Video shows Start shift → wake → recording indicator → Pause |
| Stalkerware: monitoring apps allowed only if "exclusively designed and marketed for monitoring another individual" such as "enterprise management of individual employees". Must not hide tracking; must show "a persistent notification at all times when the app is running"; must use the **`IsMonitoringTool`** metadata flag; disclose in the store listing; prominent disclosure + consent | [V: [Malware/Stalkerware policy](https://support.google.com/googleplay/android-developer/answer/9888380)] | Because the employer receives the worker's location and recordings, **assume this policy applies** if listed publicly. Add `IsMonitoringTool` [U: exact allowed values, e.g. enterprise value; check the Play Console help before submission] |
| Spyware: "Recording audio or recording calls" and hidden collection named as violations | [V, same] | Recording only on a visible, user-started shift with indicators. Never record during calls (Paused on call) |
| Background location policy | [V-03: [location policy](https://support.google.com/googleplay/android-developer/answer/9799150)] | Not requested |
| Android 17 "location button" policy for session-only location | [V: [location permissions](https://developer.android.com/develop/sensors-and-location/location/permissions)] | Doesn't apply: shift-long FGS trail, not session-only. Re-check when targeting 37 |

**Recommendation:** distribute to fleets as a **private app through Managed Google Play** [D]. A public listing is a later option, for small contractors. Content policies still apply to private apps [U].

---

## 6. Device identity, enrolment and authentication

### 6.1 Enrolment flow (QR + OIDC Authorization Code + PKCE via AppAuth)

```
Admin dashboard ──creates──► enrolment {org_id, code(single-use,15 min), issuer, api_origin,
                                        pin_spki[] (on-prem only), org_upload_pub (signed)}
        │ shows QR (or pushes the same fields via managed config on MDM devices; code via QR only)
        ▼
App  1 GET  /enrol/challenge?code=…            → {challenge (32 B), enrol_id}
     2 Keystore: generate K_dev (EC P-256, SIGN, setAttestationChallenge(challenge),
                 StrongBox→TEE fallback); generate K_wrap, K_read
     3 AppAuth: authorization_code + PKCE(S256), Custom Tab, https App Link redirect,
                scope=openid offline_access fieldvoice.device, DPoP-bound token request
                (DPoP proof signed by K_dev)                        → AT (5–10 min), RT (rotating)
     4 Play Integrity standard request, requestHash = sha256(enrol_id‖challenge‖K_dev.pub)
     5 POST /devices  {attestation chain, integrity token, K_dev JWK, app version}
        Server: verify chain to a Google root + not on the CRL, attestationSecurityLevel ∈
        {TrustedEnvironment, StrongBox}, attestationChallenge == challenge,
        attestationApplicationId = our package + Play app-signing cert digest,
        RootOfTrust.verifiedBootState == Verified && deviceLocked, osPatchLevel ≥ org floor;
        verify integrity verdict; bind device_id ↔ jkt ↔ user ↔ org; burn the code.
     6 ← {device_id, org_upload_pub (signed), config (tighten-only)}
```

Verified facts used:
- **Attestation:** verify on a *separate trusted server* ("Don't complete the following validation process on the same device"); check every certificate against the CRL at `https://android.googleapis.com/attestation/status`; trust only the first attestation extension in the chain.
  - **A new ECDSA root started signing on 1 Feb 2026**, so the server must trust both current roots (the JSON list is at `https://android.googleapis.com/attestation/root`).
  - Devices launched with Android 16 use RKP-only keys with short-lived certificates, whose validity *must* be checked. Expired factory certificates under the old root are still trustworthy unless revoked.

  [V: [Key attestation](https://developer.android.com/privacy-and-security/security-key-attestation)]
- **Extension fields:** `attestationApplicationId` holds package names, versions and SHA-256 signing-cert digests. `RootOfTrust` has `verifiedBootKey`, `deviceLocked`, `verifiedBootState` (Verified/SelfSigned/Unverified/Failed) and `verifiedBootHash`. There are `osPatchLevel`, `vendorPatchLevel` and `bootPatchLevel`. The challenge should be ≥ 16 bytes [V: [AOSP attestation schema](https://source.android.com/docs/security/features/keystore/attestation)]. The challenge may be up to 128 bytes [V: KeyGenParameterSpec].
- **AppAuth-Android:** follows RFC 8252, uses Custom Tabs (no WebView), supports PKCE, and supports both custom schemes and App Links (API 23+) [V: [repo](https://github.com/openid/AppAuth-Android)].
  - The repo page doesn't say PKCE is on by default or give a release date [V: not stated]. Set the PKCE verifier explicitly and pin a version.
  - AppAuth has no built-in DPoP [U]. Add the `DPoP` header through a custom `ConnectionBuilder`/OkHttp interceptor, or use Keycloak's token endpoint directly for the token request.
  - Keycloak DPoP support and its version [U: confirm in the Keycloak docs for the deployed version].

### 6.2 Token storage and refresh

- **Access token:** RAM only. **Refresh token:** encrypted with K_wrap under `noBackupFilesDir`, rotated on every use, **DPoP-bound** (RFC 9449 binds refresh tokens for public clients to the DPoP key [V: RFC 9449 §5, not re-read in detail]).
- **Refresh lifetime vs. field reality:** crews go offline for hours, so a short RT idle timeout would strand queued uploads. Set the RT idle timeout to the org's maximum offline period (default 7 days). Because the RT is useless without K_dev, a long lifetime costs little.
- **Uploads after the user signs out:** upload authority belongs to the device (DPoP key + device grant scoped to `PUT/commit` of sessions created by that device), not only to the user's session. That way an un-acked hazard report isn't lost when a session expires [D].

### 6.3 Request binding: DPoP (recommended) vs mTLS

| | DPoP (RFC 9449) with Keystore K_dev | mTLS with a Keystore client key |
|---|---|---|
| Binding | Token ↔ `cnf.jkt`; per-request proof with `htm`, `htu`, `iat`, `jti`, `ath`, server `DPoP-Nonce` [V] | Token ↔ certificate thumbprint (RFC 8705) |
| Works through TLS-terminating proxies or PaaS | **Yes** (app layer) | Needs end-to-end TLS or header forwarding of the client cert |
| Infra | Keycloak + API verify JWS | Client-CA issuance, CRL/OCSP, Caddy `client_auth` |
| Replay | `jti` cache + nonce + short `iat` window ("MUST only accept DPoP proofs for a limited time") [V] | TLS session |
| Limit | An attacker running code in the app can mint proofs while online [V: RFC 9449 security considerations] | Same |

**Decision:** DPoP for SaaS. mTLS is an optional extra for on-prem deployments behind an org CA [D]. Note that with Keystore keys every DPoP proof is a Keystore sign operation (~10–50 ms on TEE, more on StrongBox) [U: measure]. Batch chunk PUTs over HTTP/2 and reuse a server nonce.

### 6.4 Upload integrity

- Per chunk: `PUT /sessions/{ulid}/chunks/{seq}` with `Content-Digest: sha-256=:…:` (RFC 9530) over the bytes sent.
  - The server recomputes the digest and stores it.
  - Same seq with a different digest → **409**, never overwrite.
  - Committed chunks go to object-lock or WORM storage (server must).
- Commit: `POST /sessions/{ulid}/commit` with a **JWS (ES256, K_dev)** over a JCS-canonicalised manifest ([RFC 8785](https://www.rfc-editor.org/rfc/rfc8785.html)). The manifest contains:
  - `ulid, device_id, user_sub, tool_id, app_version_code, t0 anchors, chunk_count`;
  - `[{seq, sha256_plain, sha256_cipher, bytes, dur_ms}]`;
  - `sha256(events.jsonl), sha256(trail.jsonl)`;
  - `start/end reasons, trigger`;
  - `privacy_log_head` (hash of the latest privacy-log entry).
- Include a Play Integrity *standard* token with `requestHash = sha256(manifest)` [V: requestHash content binding].
  - Google warns that `requestHash` content "is visible in cleartext to your app, and to Google", so pass only the hash [V: [Integrity overview](https://developer.android.com/google/play/integrity/overview)].
- The server's `committed` ack is signed (§4.10).

### 6.5 Play Integrity: what it proves and where it stops

| Proves | Doesn't prove / limits |
|---|---|
| `PLAY_RECOGNIZED`: app binary and certificate match Play's records [V] | Content honesty: a genuine app on a genuine device can still be fed fake GPS or audio by its owner through Frida if the device is rooted and passes (rare) |
| `MEETS_DEVICE_INTEGRITY`: certified device; on Android 13+, hardware-backed proof of a locked bootloader and a certified OS image [V] | Non-Google/AOSP devices (some rugged or Chinese-market phones) don't get the verdict [U: no Play services → no API]. Need an attestation-only fallback policy |
| `MEETS_STRONG_INTEGRITY` (opt-in): on Android 13+ requires security updates in the last year on all partitions; on ≤ 12 does *not* require patches [V] | The optional labels (`BASIC`, `STRONG`) on Android 13+ are returned only if the app is **licensed** (installed by Play) [V]. Sideloaded or MDM-sideloaded APKs lose them. Managed Google Play installs count as Play installs [U] |
| `appAccessRiskVerdict`: capturing, controlling or overlay apps running [V] | Default quota is **10,000 requests/day across all installs** [V]. With 1 call per commit + enrolment, ~1,000 devices × 8 reports already uses most of it. Request a quota increase before the pilot |
| `playProtectVerdict`, `recentDeviceActivity`, `deviceRecall` (beta) [V] | Don't cache verdicts ("increases the risk of proxying") [V]. Use it as **one signal in tiered enforcement**, "not as your sole anti-abuse mechanism" [V] |

**Enforcement policy [D]:**
- Enrolment requires `PLAY_RECOGNIZED` + `MEETS_DEVICE_INTEGRITY` + a valid attestation, or an admin override that is logged.
- At commit, integrity failures **never block a hazard report**. The report is accepted, flagged `integrity_weak` on the dashboard, and the server raises an admin alert.
- Non-hazard reports from failing devices are accepted but held for supervisor review.

### 6.6 Revocation and remote wipe

1. Admin revokes the device or user in the dashboard. The server marks `device.revoked_at`, revokes its RTs in Keycloak, and adds the jkt to the deny list. All requests fail with `401 {error:"device_revoked", cmd:<server-signed wipe command>}`.
2. Push `{"t":"sync"}`. The app fetches `/devices/me/inbox` (which also works with a revoked device, returning only the signed command). The app verifies the command signature against the server command key pinned at enrolment, then:
   - deletes all Keystore aliases (crypto-shred);
   - deletes the DB, files and keysets;
   - clears the FCM token;
   - writes a final privacy-log entry (kept locally, unencrypted, content-free);
   - returns to the enrolment screen.
3. **Offline phones** can't be wiped remotely. Mitigations:
   - **Lock after N days without server contact** (org config, default 7): content screens locked until online re-auth. Capture continues so a safety report can still be filed. Un-acked data is *not* auto-deleted (§4.10).
   - **MDM wipe of the work profile** is the backstop for lost managed devices [U: AMAPI device delete / wipe semantics].
4. Un-acked sessions on a device being wiped are lost. The admin sees "N unsent sessions" before confirming the wipe (server knows the session IDs from earlier chunk PUTs) [D].

---

## 7. Network

### 7.1 TLS

- **TLS 1.3 preferred, 1.2 minimum** (OkHttp `ConnectionSpec.RESTRICTED_TLS`/`MODERN_TLS`). No custom `TrustManager` or `HostnameVerifier` (MASTG-TEST-0217/0218/0234/0282/0283) [D]. Update the GMS security provider (`ProviderInstaller`) at start (MASTG-TEST-0295).
- **Server must:** HSTS, no TLS < 1.2, OCSP stapling.

### 7.2 `network_security_config.xml`

```xml
<network-security-config>
  <base-config cleartextTrafficPermitted="false">
    <trust-anchors><certificates src="system"/></trust-anchors>
    <certificateTransparency enabled="true"/>           <!-- opt-in on API 36; default on API 37 -->
  </base-config>
  <domain-config>
    <domain includeSubdomains="true">api.fieldvoice.example</domain>
    <pin-set>                                            <!-- CA-level SPKI pins, ≥2 + backup; no expiration -->
      <pin digest="SHA-256">…primary issuing CA…</pin>
      <pin digest="SHA-256">…second CA (different vendor)…</pin>
      <pin digest="SHA-256">…offline backup key…</pin>
    </pin-set>
  </domain-config>
  <debug-overrides><trust-anchors><certificates src="@raw/dev_ca"/></trust-anchors></debug-overrides>
</network-security-config>
```

Verified facts [V: [Network security config](https://developer.android.com/privacy-and-security/security-config)]:
- For apps targeting API 28+ the default is `cleartextTrafficPermitted="false"` with system anchors only. User-added CAs are trusted by default only for apps targeting ≤ 23. We set both explicitly so a later edit can't silently weaken them (MASTG-TEST-0235/0286).
- Pins are SHA-256 of the SPKI. "Always include a backup key". An expiration date "may enable attackers to bypass your pinned certificates" (MASTG-TEST-0243).
- `debug-overrides` apply only when `android:debuggable` is true, and debug anchors bypass pins.
- **Certificate Transparency:** available from Android 16 (opt-in), on by default from Android 17. CT isn't performed for custom trust anchors.
- **Encrypted Client Hello:** default "enabled" for apps targeting API 37. "required" mode from 37.2. Leave it at default [D].

### 7.3 Pinning trade-offs

| Deployment | Recommendation | Why |
|---|---|---|
| SaaS (one API origin we control) | **CA-level pins** in XML (two CA vendors + an offline backup key), no expiration | Stops mis-issuance by any other CA. Low operational risk if we never leave the pinned CAs. CT adds a second layer on API 36+ |
| On-prem / customer server (pilot Mac Studio, utility data centre) | **Runtime pins from the enrolment QR** (OkHttp `CertificatePinner`; XML can't be per-tenant) | The QR is the out-of-band trust anchor. Pin rotation goes through a signed config update before the change |
| Managed devices with corporate TLS inspection | **Don't support interception of our API by default**: the app trusts no user/admin CAs, so the org must bypass our domain at the proxy | Interception would expose audio to the proxy. An org that insists can set a managed-config `extra_trust_anchor_spki` (only on fully managed devices). It is logged in the privacy log and the dashboard shows a warning [D]. Whether MDM-installed CAs land in the "user" store on fully managed devices [U] |
| Failure handling | Pin failure → stop uploads, keep the queue, show "Network blocked by a security check", report a pin-failure event later | Never fall back to unpinned [D] |

DPoP (§6.3) means a successful MITM still can't reuse tokens. Hardened mode (§4.3) means it can't read audio either. That's why CA-level pinning (rather than leaf pinning) is enough [D].

### 7.4 FCM

- **Data-only** messages: `{"t":"sync","v":1}`. Maybe an opaque random `hint` for coalescing. No report IDs, user names, coordinates, severities or transcript text.
- The 4,096-byte limit [V] is irrelevant at that size. FCM is not end-to-end encrypted [V: [FCM](https://firebase.google.com/docs/cloud-messaging/customize-messages/set-message-type)].
- The handler only enqueues `SyncWorker`. It never starts the FGS or an activity and never shows content. Any user-visible notification is built locally *after* the authenticated fetch, following the lock-screen rules in §2.6.
- The FCM registration token is an identifier: send it to the server only over DPoP-authenticated calls, delete it on sign-out or wipe, and exclude it from backup [V: Auto Backup guidance].
- `FirebaseMessagingService` stays non-exported (the library default) [U: check the merged manifest].

---

## 8. Platform interaction, native code and supply chain

### 8.1 Exported components, intents, PendingIntents, deep links

| Component | Exported? | Protection |
|---|---|---|
| `MainActivity` (launcher) | yes (required) | Handles only `MAIN/LAUNCHER`; ignores extras |
| AppAuth `RedirectUriReceiverActivity` | yes (BROWSABLE) | **Verified App Link** `https://<api>/oauth2redirect` (`autoVerify`); validate `state`; PKCE. MASTG-TEST-0393/0394 |
| Report deep links (`https://<api>/r/{id}`) | yes, *only if added later* | Navigation only, after the app lock. Never performs an action (confirm, delete, start). MASTG-TECH-0173 |
| `CaptureService` (FGS mic + location) | **no** | Started only from our own process / our PendingIntents |
| Notification action receiver | **no** | PendingIntents are explicit (`setClass`), `FLAG_IMMUTABLE`, distinct request codes [V]. Android 12+ requires mutability flags; Android 14 throws on mutable implicit ones [V: [target-sdk page](https://developer.android.com/google/play/requirements/target-sdk), Android 14 changes] |
| `TileService` | yes (system binds) | `android:permission="android.permission.BIND_QUICK_SETTINGS_TILE"` [U: standard requirement]. Tile click → `startActivityAndCollapse(PendingIntent)` (Android 14 requirement [V]) |
| App widget provider | yes (system broadcasts) | Actions via immutable explicit PendingIntents; ignore any other broadcast |
| Media session | n/a | See §2.1 media-key residual |
| `FirebaseMessagingService` | no | |
| `ContentProvider`s | **none**. If `FileProvider` is ever needed for sharing exports, `exported=false`, `grantUriPermissions` per-URI, narrow paths. MASTG-TEST-0355..0357 |
| Runtime receivers (`ACTION_APPLICATION_RESTRICTIONS_CHANGED`, audio route changes) | `RECEIVER_NOT_EXPORTED` (or system-only exemption) | Required flag on Android 14+ [V] |

Rules:
- No implicit intents for internal communication (MASTG-TEST-0372/0374/0375).
- No sensitive extras in any intent.
- Validate all extras.
- A CI step diffs the merged manifest's exported components against an allowlist.

### 8.2 WebView avoidance

- No WebView in the app.
- Login: Custom Tabs via AppAuth [V].
- Maps: MapLibre Native.
- Protocol answers (RAG): rendered as Compose text from the structured server response (citations as data, not HTML).
- If an HTML view becomes unavoidable: JavaScript off, no file or content access, no `addJavascriptInterface`, Safe Browsing on (MASTG-TEST-0250..0253, 0320, 0334, 0398..0400) [D].

### 8.3 Native libraries and model integrity

- **Native code:** sherpa-onnx + onnxruntime (KWS, VAD, draft ASR), SQLCipher, MapLibre Native. These process **untrusted input**: audio anyone nearby can produce, and map tiles.
  - Build or consume releases with PIC, stack protector, FORTIFY and 16 KB page alignment (07). Strip symbols in release (MASTG-TEST-0222/0223/0288).
  - Track versions in the SBOM. Scan with dependency-check/dependency-track (MASTG-TOOL-0131/0132).
  - Fuzz the feature-extraction/KWS entry point with libFuzzer on host builds [D].
- **SQLCipher:** use `net.zetetic:sqlcipher-android` (API 23+, Room 2 via `SupportOpenHelperFactory`, Room 3 via `SQLCipherDriver`). It's the "long-term replacement" for the older `android-database-sqlcipher` [V: [repo](https://github.com/sqlcipher/sqlcipher-android)]. Licence not confirmed on the page [U: check LICENSE].
- **Models** (`.onnx`, tokens, keyword graphs):
  - MVP: **bundle in the AAB**, covered by the app signature; load from `assets` via a read-only path.
  - Later (language packs, retrained KWS): download only from our origin, against a **model manifest signed by an offline release key** (Ed25519/ECDSA public key compiled into the app). Check sha256 and size before writing. Store in `noBackupFilesDir/models/` read-only. Re-verify the hash at load.
  - Never accept models from FCM, managed config or the server API without that signature [D].
  - onnxruntime custom-op libraries are never loaded from downloaded paths. Android 14 already requires dynamically loaded code to be read-only and recommends avoiding DCL [V].
- **KWS threshold floor** in code (§2.1).

### 8.4 Supply chain, reproducibility, signing

- **Gradle:**
  - `gradle/verification-metadata.xml` with sha256 + PGP (`--write-verification-metadata sha256,pgp`). Commit it.
  - **Review the bootstrap**, because bootstrapping "trusts whatever is currently in your repositories" [V: [Gradle](https://docs.gradle.org/current/userguide/securing_dependencies.html)].
  - `distributionSha256Sum` in the wrapper properties, and validate the wrapper on every upgrade [V].
  - Version catalogs, no `+`/dynamic versions.
  - Restrict repositories (`google()`, `mavenCentral()`, plus an internal mirror) with content filters.
- **SBOM:** CycloneDX in CI. Gate on known-exploited CVEs (MASTG-TECH-0130, MASTG-TEST-0272/0274).
- **Reproducible builds:** aim for deterministic release builds (fixed JDK/AGP/NDK in a pinned container, `SOURCE_DATE_EPOCH`, no build-time timestamps in resources). Rebuild twice in CI and compare APK contents, excluding signatures. Publish SLSA-style provenance for each upload [D, not a platform requirement]. Play re-signs, so users verify against the Play signing cert, not our build.
- **Signing:**
  - **Play App Signing**: Google holds the app signing key; we keep an **upload key** that can be reset if lost or compromised.
  - New apps are enrolled in "quantum-ready hybrid signing" with three fingerprints to register.
  - An annual signing-key upgrade is available for installs on Android 17+.

  [V: [Play App Signing](https://support.google.com/googleplay/android-developer/answer/9842756)]
  - Consequences:
    1. Register the **Play app-signing certificate digest** (not the upload key) in the server's attestation `attestationApplicationId` check, in Play Integrity `certificateSha256Digest` [V], and in the App Links `assetlinks.json`.
    2. Google can sign updates. This is accepted, but documented in the threat model (T5/T7 via the Play account): protect the Play Console with hardware-key 2FA and least-privilege roles.
  - APK signature scheme v2+ (MASTG-TEST-0224/0225).
- **Release gates:** `debuggable=false`, no WebView debugging, R8 on, no `Log.d`, the manifest exported-component allowlist, NSC unchanged without a security review, MobSF scan with no new high findings (§12).

---

## 9. MDM / Android Enterprise

**Deployment modes [D]:** company-owned fully managed (preferred for crews), or personally owned with a **work profile** (BYOD). In BYOD mode the work profile isolates our data from personal apps, and the admin can wipe the profile without touching personal data [U: AMAPI semantics for profile wipe].

**What admins can enforce** (Android Management API Policy fields [V: [AMAPI Policy](https://developers.google.com/android/management/reference/rest/v1/enterprises.policies)]):

| Control | Field | Our use |
|---|---|---|
| Install and keep the app | `applications[].installType = FORCE_INSTALLED` | Fleet rollout |
| App configuration | `applications[].managedConfiguration` | Our schema (below) |
| Permission policy | `applications[].permissionGrants`, `defaultPermissionPolicy` | Don't auto-grant mic or location. Keep the user's prompt + disclosure (legal and Play-disclosure reasons) [D] |
| Screen lock strength | `passwordPolicies` (`passwordRequirements` deprecated) | Required for Keystore guarantees (§4.5) |
| Screen capture | `screenCaptureDisabled` | Backs up FLAG_SECURE |
| Sideloading / dev options | `advancedSecurityOverrides.untrustedAppsPolicy`, `.developerSettings` | Reduce T3/T8 |
| Minimum OS | `minimumApiLevel` | API 29+ (API 35+ for hardened mode fleets) |
| OS updates | `systemUpdate` | Patch levels feed `MEETS_STRONG_INTEGRITY` |
| Location mode | `locationMode` | Must allow location for shifts |
| Battery / background exemptions | `applications[].roles` (e.g. `COMPANION_APP`) exempts the app from power and background restrictions on Android 14+ (summary of the AMAPI page; [U] re-check before relying on it) | OEM-killer mitigation for fleets |
| USB data | `deviceConnectivityManagement.usbDataAccess` | Reduce physical extraction |

**Managed configuration schema** (`res/xml/app_restrictions.xml`, `APP_RESTRICTIONS` meta-data; re-read on resume and on dynamically registered `ACTION_APPLICATION_RESTRICTIONS_CHANGED`, a broadcast sent only to dynamically registered receivers [V: [Managed configurations](https://developer.android.com/work/managed-configurations)]):

| Key | Type | Bounds (enforced in app) |
|---|---|---|
| `org_id`, `issuer_url`, `api_origin` | string | https only; must match the enrolment QR if one was used |
| `max_recording_seconds` | integer | 30–300 |
| `local_audio_retention_hours` | integer | 0–168 |
| `idle_trail_minutes` | integer | 0–90 |
| `trail_upload_mode` | choice | `on_demand` \| `slice_90min` |
| `preroll_ms` | integer | 0–2000 |
| `lockscreen_detail` | choice | `none` \| `type_only` |
| `app_lock_minutes` | integer | 1–60 |
| `media_button_trigger_allowed` | bool | default false |
| `allow_earbud_recording` | bool | |
| `extra_trust_anchor_spki` | string | fully managed devices only; logged |
| `offline_lock_days` | integer | 1–30 |

What admins **can't** do (by design, §5.2): start capture, hide indicators or earcons, disable Pause or the privacy log, raise the caps, or read our sandbox.

Treat the restrictions bundle as **untrusted input**: validate types and ranges, ignore unknown keys, never put secrets in it. Restriction values are readable by EMM consoles through Google Play APIs [V: schema readable by EMMs; values set by the admin] (MASVS-CODE-4).

---

## 10. Location privacy

| Principle | Implementation |
|---|---|
| **Shift-bounded** | Location requests exist only inside `CaptureService` (FGS type `location`). A foreground service counts as foreground location access, and the persistent notification makes it visible [V: [location permissions](https://developer.android.com/develop/sensors-and-location/location/permissions)]. No `ACCESS_BACKGROUND_LOCATION` [V-03]. Pause and end of shift stop location updates |
| **On-device trail** | Idle: balanced power, 30–60 s fixes, Douglas–Peucker thinning, 90 min ring (07 §5.4), encrypted. Discarded continuously as it ages |
| **Minimise uploads** | Default target (SHOULD): **trail on demand**. The commit includes the trail for `[t_start − 10 min, t_end]` only. If extraction finds a constraint needing more history ("8 km back"), the server sends a **signed, session-scoped request** for `[t_x, t_start]`. The phone answers only if the data is still in its ring and logs it in the privacy log. Baseline (MUST): 90 min slice as in 07, with server retention that keeps only the derived geometry + report point after resolution [D] |
| **Precision controls** | Precise location is needed while recording ("10 feet from me"). Approximate is about 3 km² [V], too coarse for geo-resolution. If the user grants only approximate: the app works with degraded geo ("cloud" verdicts) and says so [V: apps "should still work" with approximate]. Optional org setting: idle trail stored at reduced precision (e.g. 5-decimal rounding) |
| **No live tracking** | The manager dashboard gets no live worker positions from this app. Project Alpha's "device tracker" stays a separate, opt-in module (01 §5.3) |
| **Mock / spoof** | Record `isMock` and provider; flag on the server (§2.2) |
| **Transparency** | Privacy log shows location-on intervals and every trail slice uploaded (time range + point count) |
| **Leak channels** | No coordinates in notifications, FCM, logs, file names, URLs or analytics |

---

## 11. Security requirements (prioritised, mapped to MASVS v2)

MASVS control statements are from `OWASP_MASVS.yaml` [V: [OWASP MASVS](https://github.com/OWASP/masvs), v2.1.0]. **P0** = before pilot (Phase 3), **P1** = before multi-tenant SaaS (Phase 4).

| ID | Level | Pri | Requirement | MASVS |
|---|---|---|---|---|
| SEC-01 | MUST | P0 | Idle audio lives only in the fixed 2 s RAM ring. Structural isolation (types, capability token, module rule) enforced in CI | PRIVACY-1, STORAGE-2 |
| SEC-02 | MUST | P0 | Persisted pre-roll ≤ 2 s (default 0.5 s), compiled cap; value approved by legal review | PRIVACY-1 |
| SEC-03 | MUST | P0 | No remote or IPC path can start a shift or recording. Remote commands limited to pause, end_shift, wipe, sync, tighten-only config | PLATFORM-1, PRIVACY-4 |
| SEC-04 | MUST | P0 | Persistent notification, start/stop earcons, Pause (notification, tile, in-app, voice). None can be disabled by config | PRIVACY-3, PRIVACY-4 |
| SEC-05 | MUST | P0 | Per-shift, hash-chained privacy log, viewable and exportable by the worker, synced to the server audit log | PRIVACY-3 |
| SEC-06 | MUST | P0 | Prominent disclosures before mic and location prompts; Data safety form; FGS declarations; Stalkerware-policy compliance if listed publicly | PRIVACY-3 |
| SEC-07 | MUST | P0 | Audio, events, trail and draft encrypted with Tink StreamingAead (AES-GCM-HKDF), a per-session DEK, AAD = ulid‖seq | STORAGE-1, CRYPTO-1 |
| SEC-08 | MUST | P0 | Room via SQLCipher (`net.zetetic:sqlcipher-android`); random passphrase wrapped by Keystore K_wrap; `secure_delete` on | STORAGE-1, CRYPTO-2 |
| SEC-09 | MUST | P0 | All keys generated in the Android Keystore (StrongBox if available, else TEE); none hard-coded; no Jetpack security-crypto | CRYPTO-2 |
| SEC-10 | MUST | P0 | Keys, tokens and passphrase in `noBackupFilesDir`; `allowBackup=false` + `dataExtractionRules` excluding everything for cloud, D2D and cross-platform; `fullBackupContent` for ≤ API 30 | STORAGE-2 |
| SEC-11 | MUST | P0 | Crypto-shred (delete wrapped DEK) then delete files after a signed server ack + retention; never auto-delete un-acked sessions | STORAGE-1, PRIVACY-4 |
| SEC-12 | MUST | P0 | FLAG_SECURE, no Recents screenshot, Compose SecureOn on content screens; HIDE_OVERLAY_WINDOWS on confirm screens | PLATFORM-3 |
| SEC-13 | MUST | P0 | Lock-screen notifications show type + severity only (or nothing); no content in notifications by default | PLATFORM-3, STORAGE-2 |
| SEC-14 | MUST | P0 | No sensitive data in logs or crash reports; release builds strip debug logs; no third-party analytics or crash SDK with content access | STORAGE-2, PRIVACY-1 |
| SEC-15 | MUST | P0 | Enrolment = single-use QR code + OIDC Auth Code + PKCE (AppAuth, Custom Tabs, verified App Link redirect) | AUTH-1 |
| SEC-16 | MUST | P0 | Device key K_dev (EC P-256, non-exportable) with key attestation verified on the server (both Google roots, CRL, challenge, app ID + Play signing digest, boot state, patch level) | AUTH-1, RESILIENCE-1 |
| SEC-17 | MUST | P0 | Access tokens in RAM only; refresh token encrypted with K_wrap and rotated; tokens DPoP-bound to K_dev (RFC 9449) with server nonce and `jti` replay cache | AUTH-1, NETWORK-1 |
| SEC-18 | MUST | P0 | Per-chunk sha256 (Content-Digest), 409 on conflicting re-upload, manifest JWS-signed by K_dev, signed commit ack | CODE-4, AUTH-1 |
| SEC-19 | MUST | P0 | Revocation → signed wipe command → full crypto-shred; offline lock after N days without contact | AUTH-1, STORAGE-1 |
| SEC-20 | MUST | P0 | Device must have a secure lock screen to enrol | AUTH-2 |
| SEC-21 | MUST | P0 | TLS 1.2+ (1.3 preferred); NSC: cleartext false, system anchors only, CT enabled; no custom TrustManager/HostnameVerifier | NETWORK-1 |
| SEC-22 | MUST | P0 | FCM data-only `{"t":"sync"}`; content fetched with authentication; FCM can't trigger the FGS, activities or capture | NETWORK-1, PLATFORM-1 |
| SEC-23 | MUST | P0 | Exported-component allowlist checked in CI; all PendingIntents explicit + immutable; runtime receivers NOT_EXPORTED; no implicit internal intents | PLATFORM-1 |
| SEC-24 | MUST | P0 | No WebView; Custom Tabs for login; RAG answers rendered as native text | PLATFORM-2 |
| SEC-25 | MUST | P0 | Models bundled in the signed AAB (or verified against an offline-signed manifest + sha256 before load); KWS threshold floor in code | CODE-4, RESILIENCE-2 |
| SEC-26 | MUST | P0 | Gradle dependency verification (reviewed), wrapper checksum, no dynamic versions, SBOM + CVE gate | CODE-3 |
| SEC-27 | MUST | P0 | Play App Signing; upload key in a secret manager; hardware-key 2FA on the Play Console; server pins the Play signing digest | RESILIENCE-2 |
| SEC-28 | MUST | P0 | Release gates: not debuggable, no WebView debugging, R8 on, PIC/canaries/stripped native libs | RESILIENCE-3, RESILIENCE-4, CODE-4 |
| SEC-29 | MUST | P0 | Location only inside the shift FGS; no background-location permission; Pause stops location; trail uploaded only as report-attached slices (a Session's sealed slice, or an urgent Session's lead-in batch sent right after the open), unless the org turns `shift_trail_upload` on (off by default; needs a notice to workers and legal review), when the shift's trail also goes up every few minutes. The server enforces it: any other batch is 403 `trail_upload_off` | PRIVACY-1, PRIVACY-4 |
| SEC-30 | MUST | P0 | Managed and remote config: key allowlist, range caps, tighten-only, changes logged | CODE-4, PRIVACY-4 |
| SEC-31 | MUST | P0 | minSdk ≥ 29, targetSdk ≥ 36 | CODE-1 |
| SEC-32 | MUST | P0 | Play Integrity standard requests at enrolment and commit (requestHash = hash only); tiered enforcement; never blocks hazard reports | RESILIENCE-1, RESILIENCE-2 |
| SEC-33 | MUST | P0 | Media-button trigger off by default; when enabled, double-press + headset route + earcon + log | PLATFORM-1, PRIVACY-4 |
| SEC-40 | SHOULD | P1 | Hardened mode on API 35+: DEKs wrapped to an unlocked-device-required K_read + to the org upload key; ciphertext uploaded (end-to-end to the worker) | STORAGE-1, CRYPTO-2, NETWORK-1 |
| SEC-41 | SHOULD | P0 | App lock (Keystore auth-bound gate, device credential or strong biometric) for content screens after inactivity | AUTH-2, AUTH-3 |
| SEC-42 | SHOULD | P0 | CA-level SPKI pins (≥ 2 CAs + backup, no expiry) for the SaaS origin; QR-delivered runtime pins for on-prem | NETWORK-2 |
| SEC-43 | SHOULD | P1 | Trail on demand (10 min by default, more only on a signed server request) | PRIVACY-1 |
| SEC-44 | SHOULD | P1 | Reproducible release builds + build provenance | CODE-3 |
| SEC-45 | SHOULD | P0 | Clipboard: no copy by default, else EXTRA_IS_SENSITIVE; no IME personalised learning in edit fields | PLATFORM-3, STORAGE-2 |
| SEC-46 | SHOULD | P1 | Fuzz the native audio feature/KWS path; native library CVE watch | CODE-4 |
| SEC-47 | SHOULD | P1 | Signal mock location, `appAccessRiskVerdict` and `playProtectVerdict` to the server; warn the user | RESILIENCE-1, PRIVACY-3 |
| SEC-48 | SHOULD | P1 | Enforced-update mechanism (min supported version from the server; block content screens, never capture, below it) | CODE-2 |
| SEC-49 | SHOULD | P1 | Org option: TTS summaries only on a headset route | PRIVACY-1 |
| SEC-50 | SHOULD | P1 | Pause and listening-gap reporting to the server without reason codes (subject to org legal review) | PRIVACY-2 |
| SEC-51 | MAY | P1 | mTLS for on-prem deployments with an org CA | NETWORK-1 |

MASVS coverage check: STORAGE-1/2 ✓, CRYPTO-1/2 ✓, AUTH-1/2/3 ✓, NETWORK-1/2 ✓, PLATFORM-1/2/3 ✓, CODE-1/2/3/4 ✓, RESILIENCE-1..4 ✓ (light-touch by design: server-side attestation over client-side anti-tamper), PRIVACY-1..4 ✓.

---

## 12. Test plan

### 12.1 Tooling (MASTG tool IDs)

- **Static:** MobSF (MASTG-TOOL-0035) on every release AAB/APK; jadx (0018), apktool (0011); semgrep (0110) with custom rules (no `Log.` in release source sets, no `PendingIntent` without `FLAG_IMMUTABLE`, no `WebView`, no `MODE_WORLD_*`, no `getExternalStorage*`); dependency-check / dependency-track (0131/0132).
- **Dynamic:** Frida (0031) / objection (0038) on a rooted test device; drozer (0015) for the IPC surface; mitmproxy (0097) or Burp (0077) for traffic; frida-multiple-unpinning (0140) to prove pinning is *in place* (the test should only pass on the rooted rig).
- **Platform:** `adb shell bmgr` backup/restore (MASTG-TECH-0127/0128); `dumpsys` for FGS and notification checks.

### 12.2 MASTG tests to run (MASTG repo `tests-beta/android`, 2026-12-10)

| Area | Tests |
|---|---|
| Storage | 0200, 0201, 0202 (external storage); 0203, 0231 (logging); 0207, 0287 (unencrypted sandbox / SharedPreferences); 0216, 0262 (backup); 0304–0306 (Room/DataStore; placeholders, run as custom) |
| Crypto | 0204, 0205 (randomness); 0208 (key sizes); 0212 (hard-coded keys); 0221, 0232, 0350 (broken algorithms/modes); 0307, 0308 (multi-purpose key pairs); 0309/0310 (IV reuse; placeholders) |
| Auth | 0326–0330 (biometric binding, fallback, enrolment-change detection, extended validity) |
| Network | 0217, 0218 (TLS versions); 0233 (hard-coded http URLs); 0234, 0282, 0283 (trust/hostname); 0235, 0236 (cleartext); 0242, 0243, 0244 (pinning); 0285, 0286 (user CAs); 0295 (security provider) |
| Platform | 0364, 0365, 0366 (exported components); 0381 (PendingIntent); 0393, 0394 (App Links / URL schemes); 0289, 0291–0294 (screenshots); 0315 (notifications); 0316 (auth data in text fields); 0258 (keyboard caching); 0340 (overlay protections); 0355–0357 (providers); 0403/0404 (accessibility data sensitivity) |
| Code | 0222, 0223 (PIC, canaries); 0245 (platform version); 0272, 0274 (vulnerable deps / SBOM); 0337 (deserialisation); 0372, 0374, 0375 (implicit intents); 0382, 0392 (enforced updates) |
| Resilience | 0224, 0225 (signature scheme/key); 0226, 0227 (debuggable, WebView debugging); 0247, 0249 (secure lock screen detection); 0288 (native symbols); 0324/0325, 0341, 0351–0353 (root, hook, emulator, debugger: *report-only*, we rely on server-side attestation); 0368/0369 (obfuscation) |
| Privacy | 0206 (undeclared PII in traffic); 0254 (dangerous permissions); 0318, 0319 (SDKs handling sensitive data) |

### 12.3 Product-specific security tests

| # | Test | Method | Pass criterion |
|---|---|---|---|
| T-01 | **Idle audio never persisted or sent** | 60 min idle with a marker-tone corpus; Frida hooks on file and network write APIs and `Log`; sandbox file-growth diff; pcap fingerprint search | 0 bytes written or sent while state ∈ {IdleListening, Paused}; no marker fingerprint anywhere |
| T-02 | Pre-roll bound | Wake at known offsets; inspect the decrypted first chunk | ≤ configured pre-roll, never > 2 s |
| T-03 | No remote or IPC start | drozer: fuzz every exported component; `adb am broadcast/start-service`; dispatch media keys from a test app; send every FCM payload shape; send a server command `start` | Capture never starts. Media key starts only when the opt-in is on, with earcon + log |
| T-04 | Indicators can't be disabled | Push every managed-config key at extreme and invalid values | Values clamped or ignored and logged; indicators, earcons, Pause intact |
| T-05 | Backup exclusion | `bmgr backupnow` + D2D transfer to a second device | No app files transferred (or only ciphertext without keys), and the app starts clean |
| T-06 | At-rest encryption | Pull the sandbox from a rooted device; search for FLAC/JSON magic bytes and transcript strings | None found in plaintext |
| T-07 | Crypto-shred | Ack → retention expiry; verify the `session_key` row is gone and the files are gone; attempt decrypt with a K_wrap-unwrapped keyset | Decryption impossible |
| T-08 | Key invalidation | Remove the lock screen; enrol a new fingerprint; sign out; reinstall | Read-gate invalidated and re-enrolled; capture still works; sign-out shreds that user's data |
| T-09 | Upload tamper and replay | mitmproxy (with a test CA in a debug build): modify a chunk byte, replay a chunk with a different hash, replay a DPoP proof, strip `ath` | 400/409/401 as specified; committed chunks never overwritten |
| T-10 | Pinning | Release build + mitmproxy with a user CA, then a system CA (rooted) | Connection refused; queue kept; user-facing message |
| T-11 | Attestation negative tests | Enrol from an emulator (software attestation), an unlocked-bootloader device, a reused challenge, a wrong signing digest | Enrolment refused (or admin-override path logged) |
| T-12 | Play Integrity tiers | Play Console integrity test responses for each verdict combination | Hazard accepted + flagged; non-hazard held; enrolment refused |
| T-13 | Revocation and wipe | Revoke online; revoke while offline then reconnect; offline > N days | Signed wipe executed and verified; offline lock engages; un-acked data not auto-deleted before wipe |
| T-14 | Screens | Screenshot, screen record, cast, Recents on each content screen; overlay app over Confirm | Black or secure surface; touches filtered |
| T-15 | Lock-screen notification content | Trigger result notification with the device locked | Type + severity only |
| T-16 | Logs | `logcat` during a full shift script on a release build | No transcript, coordinates, tokens or IDs |
| T-17 | Location bounds | Pause, end shift, process death, reboot | No location callbacks outside an active shift; no background-location permission in the merged manifest |
| T-18 | Model integrity | Swap the KWS model in a repackaged APK; serve a modified downloadable model | Repackaged APK fails Play Integrity/attestation app ID; downloaded model rejected before load |
| T-19 | Manifest / NSC drift | CI diff of the merged manifest exported components, permissions and NSC against the allowlist | Build fails on unreviewed change |
| T-20 | Privacy log integrity | Delete or modify a log row on a rooted device; sync | Server detects the hash-chain break |

### 12.4 Cadence

- Every PR: semgrep, manifest/NSC diff, unit tests for `ConfigValidator`, `StateReducer` capability rules, ArchUnit isolation (T-01 static part).
- Nightly: instrumented T-01..T-08, T-15..T-17 on a Pixel + Samsung + Xiaomi device farm (the same phones as the 07 battery tests).
- Each release candidate: MobSF + full MASTG table + T-09..T-14, T-18..T-20.
- Before the pilot: an external mobile pentest against MASVS L2-equivalent scope plus the always-on-mic abuse cases (§5.3).

---

## 13. Open items and unverified claims

| Item | Status | Action |
|---|---|---|
| Whether any app can inject media-key events into our session (`AudioManager.dispatchMediaKeyEvent`) | [U] | Device test (T-03) |
| Exact `IsMonitoringTool` values and whether private (Managed Google Play) apps must declare it | [U] | Check Play Console help before submission |
| Whether admins can grant mic/location in work profiles (Android 12+ restriction scope by ownership mode) | [U] | Check the AMAPI permission docs; test on COBO and BYOD |
| Keycloak DPoP support (version, refresh-token binding for public clients); AppAuth DPoP integration | [U] | Spike in Phase 1 |
| Whether managed Google Play installs count as "licensed" for Integrity optional labels | [U] | Test with a private app |
| Where admin-installed CA certificates land on fully managed devices (user vs system store) | [U] | Test (affects corporate TLS-inspection support) |
| Keystore entries deleted on uninstall | [U] | Test (T-08) |
| `IME_FLAG_NO_PERSONALIZED_LEARNING` effectiveness across Gboard and Samsung keyboards | [U] | Test |
| SQLCipher for Android licence terms for commercial use | [U] | Read LICENSE |
| AMAPI work-profile wipe and app-data-clear command semantics | [U] | Read AMAPI `devices` / `issueCommand` docs |
| DPoP signing latency on TEE vs StrongBox | [U] | Benchmark (affects chunk PUT throughput) |
| Play Integrity quota at fleet scale | [V: 10k/day default] | Request an increase before the pilot |
| Legal: pre-roll length, pause visibility to managers, bystander cue, trail retention | policy | Legal review (07 §7), works council where applicable |

---

## 14. Sources (primary, fetched 2026-12-10 unless marked V-03)

- OWASP MASVS v2.1.0 controls: https://github.com/OWASP/masvs (`OWASP_MASVS.yaml`); site https://mas.owasp.org/MASVS/
- OWASP MASTG tests/tools (repo `master`): https://github.com/OWASP/mastg (latest release v2.0.0, 2026-06-30)
- Android Keystore: https://developer.android.com/privacy-and-security/keystore
- KeyGenParameterSpec.Builder: https://developer.android.com/reference/android/security/keystore/KeyGenParameterSpec.Builder
- Key attestation (roots, CRL, RKP, Kotlin verifier): https://developer.android.com/privacy-and-security/security-key-attestation
- Attestation extension schema: https://source.android.com/docs/security/features/keystore/attestation
- Jetpack Security release notes (security-crypto deprecated): https://developer.android.com/jetpack/androidx/releases/security
- Tink Streaming AEAD: https://developers.google.com/tink/streaming-aead · AndroidKeysetManager source: https://github.com/tink-crypto/tink-java/blob/main/src/main/java/com/google/crypto/tink/integration/android/AndroidKeysetManager.java
- SQLCipher for Android: https://github.com/sqlcipher/sqlcipher-android
- Auto Backup / data extraction rules: https://developer.android.com/identity/data/autobackup
- Sensitive activities (FLAG_SECURE, HIDE_OVERLAY_WINDOWS): https://developer.android.com/security/fraud-prevention/activities
- Screenshot detection (Android 14): https://developer.android.com/about/versions/14/features/screenshot-detection · Android 15 features (screen recording detection): https://developer.android.com/about/versions/15/features
- Clipboard risks: https://developer.android.com/privacy-and-security/risks/secure-clipboard-handling
- PendingIntent risks: https://developer.android.com/privacy-and-security/risks/pending-intent
- Android 14 behaviour changes (implicit/pending intents, receivers, DCL): https://developer.android.com/about/versions/14/behavior-changes-14
- Target API requirements: https://developer.android.com/google/play/requirements/target-sdk
- Network security config (cleartext, pins, CT, ECH): https://developer.android.com/privacy-and-security/security-config
- Location permissions and accuracy: https://developer.android.com/develop/sensors-and-location/location/permissions
- Play Integrity overview and verdicts: https://developer.android.com/google/play/integrity/overview · https://developer.android.com/google/play/integrity/verdicts
- Play User Data policy: https://support.google.com/googleplay/android-developer/answer/10144311
- Play Malware/Spyware/Stalkerware policy: https://support.google.com/googleplay/android-developer/answer/9888380 · Spyware explainer: https://support.google.com/googleplay/android-developer/answer/14745000
- Play App Signing: https://support.google.com/googleplay/android-developer/answer/9842756
- FCM message types (4096 B, not E2E): https://firebase.google.com/docs/cloud-messaging/customize-messages/set-message-type
- Managed configurations: https://developer.android.com/work/managed-configurations
- Android Management API Policy: https://developers.google.com/android/management/reference/rest/v1/enterprises.policies
- Gradle dependency security: https://docs.gradle.org/current/userguide/securing_dependencies.html · https://docs.gradle.org/current/userguide/best_practices_security.html
- RFC 9449 DPoP: https://www.rfc-editor.org/rfc/rfc9449.html · RFC 8252 (native apps): https://www.rfc-editor.org/rfc/rfc8252.html · RFC 9530 (Digest Fields): https://www.rfc-editor.org/rfc/rfc9530.html · RFC 8785 (JCS): https://www.rfc-editor.org/rfc/rfc8785.html
- AppAuth-Android: https://github.com/openid/AppAuth-Android
- [V-03] FGS types/restrictions, privacy indicators, FGS Play declaration, background location policy: see [03 §4](03-android-and-wake-word.md)
