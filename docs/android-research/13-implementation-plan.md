# 13 — Android app implementation plan

Status: agreed 2026-12-10. This plan turns 07 (architecture), 08 (phone model), 10 (phone security) and 12 (reconciliation) into milestones and tickets. **It takes precedence over 01–12 wherever they conflict.** The research documents are kept as historical record and are not being rewritten. Terms follow [/GLOSSARY.md](../../GLOSSARY.md).

## 1. Decisions that shape this plan

| # | Decision | Effect on the research | Record |
|---|---|---|---|
| P1 | **US only, US English only** | Drops Kannada-English, the DPDP Act, Xiaomi phones and the on-site Mac. Adds BIPA, CUBI and all-party consent to the scope | [ADR-0001](../adr/0001-us-only-english-pilot.md) |
| P2 | **No speaker identification** of any kind, wearer verification included | Removes wearer verification from 07 §2 | ADR-0001 |
| P3 | Scope is **Android plus the minimum server slice** it needs (`/schemas`, session, chunk, events, finalize, result, plus a stub report endpoint). ASR, extraction, geo and the dashboard get a separate server plan | — | — |
| P4 | **Two-tier security.** A structural baseline from the start; DPoP or mTLS, attestation, signed receipts and hardened mode come in the pilot milestone | Changes 10 §0 items 3 and 5 and 12 R4/R5 timing | [ADR-0002](../adr/0002-two-tier-phone-security.md) |
| P5 | The **first milestone is a measurement build**. Phase 0 data comes from production capture code | Replaces 07 §8's script-based Phase 0 on the phone side | — |
| P6 | **minSdk 29**, targetSdk and compileSdk 36 | Drops 08 §8.4's API 26–28 fallbacks | — |
| P7 | The review flow is built against a **stub report endpoint** that returns canned `ReportDraft` fixtures | Review doesn't wait for the AI pipeline | — |
| P8 | The legacy code moves to **`legacy/`** (`voice-recorder/`, `project-alpha/`, `testset/`) | As in 07 §6.1 | — |
| P9 | Development server: **Docker Compose on the Mac behind a TLS tunnel** (Cloudflare Tunnel or Tailscale Funnel). Pilot: a small cloud VM | Required by 08 F15 (no LAN IPs) | — |
| P10 | Builder: one developer with Claude agents. Tickets are about 1–2 days each, have an acceptance test, and are JVM-testable where possible | — | — |
| P11 | **Legal sign-off gate.** Only the consenting in-house team uses the app until legal review signs off on the consent notice, location notice and retention | — | — |

Small corrections to the research, adopted here:
- The commit call is **`POST /sessions/{sid}/finalize`** (09). 08 §3.5 calls it `commit`. Session create is **`PUT /sessions/{sid}`** (09), not `POST /sessions`.
- compileSdk is **37.1** (Compose 1.13 requires it); targetSdk stays 36.
- The `chunk` event body uses `chunk_seq` (08's `seq` collided with the envelope). The review payload is 09's `ReviewBundle` extended with 08's review fields. See [schemas/README.md](../../schemas/README.md).
- The 08 §9.5 screenshot matrix drops `kn` and keeps `en` at 1× and 2× font scale.
- Battery and fault-matrix devices are **Pixel and Samsung**.
- Until the signed receipt exists (P4), the phone keeps encrypted audio until local retention expires (7 days) instead of crypto-shredding on acknowledgement.

### Hardware status

There's no physical phone yet, only the emulator: SDK 37 images, and Android Studio's bundled JDK 25 (the system `java` isn't installed). Tickets tagged **[HW]** need a real Pixel or Samsung and/or Bluetooth earbuds. They can be written and unit-tested on the emulator, but they aren't **done** until they've run on hardware.

## 2. Milestones

| M | Name | Research phase | Exit criterion |
|---|---|---|---|
| M0 | Foundations | — | `./gradlew check` and `uv run pytest` are green in CI. A schema round-trip runs Kotlin → Python → Kotlin. The legacy code is moved |
| M1 | Measurement build | Phase 0 (phone side) | The team can run a shift, capture button-triggered Sessions on the phone mic and on the earbud mic, log KWS detections, and export a battery report. **[HW]** for the numbers themselves |
| M2 | Skeleton | Phase 1 | A button-triggered Session appears on the server with an aligned GPS trail, and survives airplane mode, process death and reboot |
| M3 | Hands-free capture | Phase 2a | A Session is started by the wake phrase and stopped by the end phrase, by silence, by the length cap or by a button. Every fixture-replay case passes |
| M4 | Review | Phase 2b | Against the stub, a Report can be confirmed, changed or cancelled by voice alone, and edited on screen. Hazards upload on the fast path |
| M5 | Pilot hardening | Phase 3 | Legal sign-off (G5.0) is recorded. A Session uploads with DPoP-bound tokens from an attested key, and the phone deletes it only after verifying a signed receipt. A private Managed Google Play build is on a staged rollout. Battery use per shift is within budget on a Pixel and a Samsung. **[HW] [EXT]**. Tickets in §3; order and blockers in §4 |

The order is strict for M0 → M2. Within M3 and M4, tickets run in parallel wherever the dependency list allows.

## 3. Tickets

Each ticket lists: **deps**, **does**, **done when** and **test**. Section references (08 §x) point to where the detail already lives, so tickets don't repeat it.

### M0 — Foundations

**T0.1 Move legacy code.** deps: none.
- Does: `git mv` `voice-recorder/`, `project-alpha/` and `testset/` into `legacy/`. Fix the root `pyproject.toml` and uv workspace paths. Add a `legacy/README.md` saying it's frozen.
- Done when: `uv sync` works and nothing outside `legacy/` imports it.

**T0.2 Repo skeleton.** deps: T0.1.
- Does: create `apps/android/`, `schemas/`, `services/api/`, `packages/fieldvoice-core/` and `evals/`. Add a note in the research README that 13 takes precedence.
- Done when: the tree matches 07 §6.1, minus the parts not yet needed.

**T0.3 Android Gradle skeleton.** deps: T0.2.
- Does: a version catalog; convention plugins (`fieldvoice.android.library`, `fieldvoice.jvm.library`); empty modules matching the 08 §1.1 graph (`core-model`, `wakeword-api`, `core-audio`, `context-sensors`, `storage`, `sync`, `capture-sdk`, `ui-components`, `app-fieldcrew`; `wakeword-sherpa` added in M3, `security-impl` in M2); minSdk 29, target 36; Kotlin 2.x, Hilt, Compose M3.
- Pin the JDK to Android Studio's JBR through `org.gradle.java.home` or a toolchain.
- Done when: `./gradlew assembleDebug` and `check` pass, and the empty app launches on the emulator.
- Test: a dependency-rule check (08 §1.1 rules 1–3) that fails if `ui-components` depends on `storage` or `sync`, or if `core-model` pulls in Android.

**T0.4 CI.** deps: T0.3.
- Does: GitHub Actions running `./gradlew check` (JVM tests plus lint), a 16 KB `.so` alignment check (08 §1.1 rule 5), Gradle dependency verification with a pinned wrapper checksum (10 §0.12), and `uv run pytest`.
- Done when: a PR shows all four checks.

**T0.5 Schemas v1.** deps: T0.2.
- Does: JSON Schema 2020-12 for `manifest`, `session-event` and `field-report` (`ReportDraft`), taken from 08 §5.5, §5.6 and §1.2. Drop Kannada fields and any speaker-ID fields. Add golden examples to `schemas/examples/`.
- Done when: the examples validate.

**T0.6 Models both ways.** deps: T0.5, T0.3.
- Does: Kotlin kotlinx.serialization classes in `core-model` and pydantic models in `fieldvoice-core`. **Hand-written, not generated** (generators can't model the flat envelope with `if/then` bodies and open types); held to the schemas by conformance tests on both sides.
- Done when: both sides round-trip the shared corpus losslessly, validate their output, and agree with the schema's event-type list (which makes Kotlin → Python → Kotlin lossless).

**T0.7 OpenAPI v1 (minimum slice).** deps: T0.5.
- Does: extract from 09 §2.6 only the operations below, and add the 12 R10 contract test (no operation can start capture):
  - `PUT /sessions/{sid}`, `PUT chunks/{seq}`, `PUT events/{part}`, `POST finalize`, `GET result`;
  - `POST /devices`, `PUT /devices/{id}/trail/{batch}`, `PUT push-token`;
  - `POST /reports/{rid}/confirmations`, `POST /reports/{rid}/revisions`.
- Done when: the OpenAPI document lints, and a Kotlin client exists in `sync`. (Done as a hand-written OkHttp client over the core-model types, with a test that it covers every `operationId`; a generator would have duplicated the core-model types. See 13-progress.)

### M1 — Measurement build

**T1.1 Clocks and IDs.** deps: T0.6.
- Does: `MonoNanos`, `FramePos`, `AudioEpoch`, `MonoClock`, ULID `IdGenerator`, and clock-anchor events (08 §1.2, §4.6).
- Test: JVM tests with a virtual clock.

**T1.2 PCM ring buffer.** deps: T1.1.
- Does: a preallocated `PcmRing` of 8.19 s, RAM only, with no serialiser (12 R1).
- Test: a **build-failing test** that no type reachable from `PcmRing` is serialisable and that `storage` and `sync` can't see it (10 §0.1, ADR-0002 baseline).
- Also: the pre-roll cap is a compile-time 2 s, 0.5 s by default.

**T1.3 AudioRecord capture.** deps: T1.2.
- Does: one `AudioRecord` per audio epoch (`VOICE_RECOGNITION`, 16 kHz mono), a reader thread, `getTimestamp` anchors, a route-change and silencing detector, and the zero-run detector (08 §4.1–4.2, F1–F3).
- Test: a `FixtureAudioCapture` JVM test (08 §9.2), plus an emulator smoke test.

**T1.4 FLAC chunk writer.** deps: T1.3.
- Does: write PCM parts → native FLAC stream in 30 s chunks (08 §4.5, F14). Choose MediaCodec or bundled libFLAC after an encoder self-test. Encryption is a no-op `FileCipher` until T2.2.
- Test: bit-exact decode on the host.

**T1.5 Location trail.** deps: T1.1.
- Does: fused location, balanced every 30–60 s while idle and 1 Hz while recording. Douglas–Peucker thinning that keeps the cumulative distance; retention of max(90 min, 50 km); boot-boundary slicing (08 §5.1–5.2).
- Test: JVM trail-math tests (08 §9.1).

**T1.6 Session package writer.** deps: T1.4, T1.5.
- Does: `sessions/<ulid>/` holding the manifest, audio chunks, `events.jsonl` and a `trail.jsonl` slice (07 §5.3).
- Test: every emitted event validates against the schema.

**T1.7 Minimal CaptureService.** deps: T1.6.
- Does: an FGS with type `microphone|location`, Start shift from the visible screen, record by app button and notification action, an ongoing notification, and Stop. Only the Off / Idle / Recording states, with a simple local reducer; the full reducer comes in T2.1.
- Done when: a Session is captured with the screen locked on the emulator.

**T1.8 Mic route A/B.** deps: T1.7. **[HW]**
- Does: a "record via earbud" setting that opens SCO on trigger, measures SCO setup time, and tags the route in the manifest (03 §3, 07 §2).
- Done when: there are paired phone and earbud Sessions for the same speech.

**T1.9 KWS detection logger.** deps: T1.3.
- Does: `wakeword-api` plus a first `wakeword-sherpa` that runs on the idle stream and logs **only** detection timestamps, keyword and score, never audio. Also a JVM `jvmTest` that runs the same model on host WAV fixtures and writes `evals/wakeword/report.json`.
- Done when: the false accepts per hour per keyword can be computed from a shift log. **[HW]** for field shifts.

**T1.10 Bench sampler and export.** deps: T1.7.
- Does: a `bench` build flag; a 5-min sampler (charge counter, current, CPU time per thread, KWS decode count; 08 §9.4); `tools/battery/run.sh`; and an export of Sessions and logs as a zip through the share sheet (debug and bench builds only).
- Done when: a battery report is produced from the emulator. **[HW]** for real numbers.
- Decided in T1.10 (see 13-progress): `bench` is an app **build type** (release + R8, debug-signed, id suffix `.bench`), not a flavor. The sampler lives in capture-sdk (`fieldvoice.capture.sdk.bench`), runs for the capture service's life (`CaptureSdkConfig.bench`, null = off) and logs `bench_sample` through Telemetry; "reads continued with the screen off" is measured as `audio_read_permille` (ring frames per wall-clock frame), not anchor cadence. KWS decode count = `KwsDecodeCounter`, fed by the `CountingKwsBackend` wrapper (`SherpaAndroidBackend.engine()` applies it). Dev tools (export zip, shell shift control) live in `app-fieldcrew/src/devtools` (debug + bench); release gets a no-op `DevTools`. 08 §9.4's "intent to the trampoline" became a DUMP-protected activity-alias `devtools.ShellCommands` (only the adb shell can start it). The export is **decrypted**.

**M1 data review (not a ticket).** Decide from the data:
- Is the battery ≤ 15 % per 9 h? If not, apply 07 §5.5's mitigations in order.
- Is sherpa-onnx KWS good enough, or should we buy Porcupine?
- Is the phone mic or the earbud the default for recording?
- MediaCodec FLAC or libFLAC?
- The answers to 08 §11 items 1–10.

Write the decisions back into this plan.

### M2 — Skeleton (Phase 1)

**T2.1 Capture reducer, full.** deps: T1.7.
- Does: the pure `(State, Event) → (State, Effects)` reducer with the Off / IdleListening / Recording / Finalizing / Paused states, 08 §2.1–2.4 kept as data in `transitions.csv`, and the timers from 08 §2.2. Cap recording at 15 min (compiled), 5 min by default (12 R2).
- Test: table-driven tests and property-test invariants 1–7 (08 §9.1).
- Then: replace T1.7's simple reducer.
- Decided in T2.1: the reducer lives in `capture-sdk` (`fieldvoice.capture.sdk.state`), not core-model as 08 §2.1 says, because it needs `wakeword-api` and core-audio's `PreRoll` cap. It keeps all eight 08 states (Starting, Closing and Stopping are the transient ones). Button pre-roll is 0.5 s (T1.2), not 08's 1 s. Silence warn and stop (08 rows 25–26) only run when a VAD is configured (`CaptureParams.vad`, off until M3). `CloseSession` writes the `end` event. Invariant 5 (never confirm silence) belongs to the review dialog reducer (T4.x).

**T2.2 Encryption at rest.** deps: T1.6.
- Does: `security-impl` with a `KeyProvider` (Keystore wrapping key → Tink keyset → a data key per Session), a `FileCipher` (StreamingAead, appendable, with torn-segment recovery), and a `DatabaseKeyProvider` (SQLCipher) (10 §4.1–4.2, 08 §10).
- Test: an instrumented round-trip test, plus a truncated-file recovery test.
- Decided in T2.2 (see 13-progress): the data key is per **scope** read from the AAD (`fv1|<sid>|…` → Session, `fv1|shift|<id>|…` → shift log), wrapped by the install keyset and stored as `noBackupFilesDir/fieldvoice-keys/keysets/<user>.dek/<scope>.pb`, not a Room `session_key` row (T2.3 may index it, but the key stays a file so deleting it shreds the Session). `KeyProvider` lives in `security-impl` (Tink types); core-model's `DatabaseKeyProvider` returns the raw key and `security-impl` builds the SQLCipher factory. Encrypted file = `FVE1` + records, each a whole Tink stream (AAD = file AAD ‖ record index), so `sync()` seals a record.

**T2.3 Room storage.** deps: T2.2.
- Does: entities and DAOs from 08 §3.2–3.3; the session lifecycle from 08 §3.1 with compare-and-set `transition()`; the migration test harness from v1.
- Test: concurrent compare-and-set and lease tests (08 §9.3).
- Decided in T2.3 (see 13-progress): `SessionStatus` and the legal-edge table `SessionLifecycle` live in core-model (`fieldvoice.core.model.session`, next to the future `SessionSummary` port); `transition()` refuses any `from → to` not in that table without touching the row. Edges beyond the 08 §3.1 diagram: CLOSING→RECORDING (continue), CLOSING→FAILED (unrecoverable seal), UPLOADING→SEALED (give back), REVIEWING→RESULT_READY (later), TRASHED→SEALED (restore), FAILED→SEALED/TRASHED/PURGED; RECORDING never goes to FAILED. `transition(..., leaseOwner)` also requires the caller's unexpired lease. storage takes a `SupportSQLiteOpenHelper.Factory` (SQLCipher's from security-impl, wired in capture-sdk), so storage doesn't depend on security-impl. DB at `noBackupFilesDir/fieldvoice.db`.

**T2.4 Minimum server slice.** deps: T0.7.
- Does:
  - FastAPI with the T0.7 operations;
  - Postgres 18 + PostGIS tables only for `org`, `user`, `device`, `session`, `audio_chunk`, `context_event`, with an `(org_id, id)` primary key and RLS (09 §3, 12 R9);
  - an S3 store (Garage) for chunks, with sha256 checks and the 409 on hash mismatch;
  - `finalize` returning the unsigned receipt;
  - Docker Compose including Keycloak with a dev realm;
  - Caddy and a tunnel script.
- Test: pytest API tests that include the idempotency and 409 cases, and a test that tenant isolation returns 404 for another organisation's IDs.
- Contract change (done in T2.4, see 13-progress): `PUT /sessions/{sid}` takes the start-time **open body** (`schemas/session-open.schema.json`) when the Session begins, so chunks upload while it records; the sealed manifest moves into `POST finalize`.

**T2.5 Auth and enrolment.** deps: T2.4, T2.3.
- Does: AppAuth sign-in against Keycloak; device registration; **two token slots** (read and upload-only, 12 R5) in `SecretStore`; and the 401 → refresh → "Sign in again" notice.
- Done when: the upload-only token is rejected on every read endpoint (server test).
- Decided in T2.5 (see 13-progress): the two slots are **two separate grants of the same public client** `fieldvoice-android`, each with its own rotating refresh token: read = `openid read organization` (online session), upload = `upload organization offline_access` (offline session, realm offline max lifespan 90 d). Sign-in runs the read slot interactively, then the upload slot with `prompt=none` on the same browser session (falls back to interactive on `login_required`). One grant down-scoped by refresh does **not** work: Keycloak 26.8.2 narrows the access token but keeps the refresh token's full scope, and with `revokeRefreshToken` the two slots would share one rotation chain. Keycloak silently drops scopes a refresh asks for beyond the grant, so the upload refresh token can never yield `read`; the phone also refuses to store an upload grant whose scope includes `read`. AppAuth only drives the Custom Tab (PKCE S256, `state`); code exchange, refresh and revocation go through `TokenEndpoint` on OkHttp, and every token presentation goes through `SenderConstraint`, so DPoP (M5) is one new implementation signing with the enrolment key `K_dev` (EC P-256, `DeviceKey.signEs256`), whose SPKI is already sent at registration. Redirect stays the custom scheme `fieldvoice://oauth2redirect` (declared by `:sync`, host-restricted) until the App Link of 10 §6.1 is hosted. A 401 after one refresh is `ApiFailure.AuthRequired` and the "Sign in again" notice; it keeps the grant (the refusal may be the server's).

**T2.6 Uploader.** deps: T2.3, T2.5.
- Does: `SessionUploader.syncOnce` with a Room lease; the in-service uploader during a shift; `SessionSyncWorker` as the fallback; chunk upload while recording; the retry table; and the trail slice upload (08 §3.5, F4).
- Test: WorkManager `work-testing` plus MockWebServer cases (08 §9.3); an Android 16 quota override test.
- Decided in T2.6 (see 13-progress): `SessionUploader`, `InServiceUploader`, `WorkUploadScheduler` and `SessionSyncWorker` live in `sync` (`fieldvoice.sync.upload`); capture writes Room rows through the `SessionIndex` port (capture-sdk). Events go up only after the seal, as line-aligned parts (≤ 1 MiB) of the sealed `events.jsonl`; the Session's trail slice is one trail batch whose `batch_id` is the Session id. Sessions recorded before registration (`unenrolled`) wait for enrolment and are then adopted: `open.json` and the manifest are rewritten to the enrolled user and device before the first `PUT`. The retry table is `RetryTable` (a 404 after open re-opens once; a 2xx with an undecodable body retries in 15 min instead of FAILED). PCM parts are not released until the sealer stops depending on them (T2.9).

**T2.7 Triggers.** deps: T2.1.
- Does: the app button, notification actions, a Glance widget, the Quick Settings tile through a visible trampoline activity (F11), and a boot receiver that only posts "Start shift" (F12). The media-button trigger is **off by default** (12, open question 2).
- Test: a UiAutomator test per entry point.
- Decided in T2.7: `TriggerPolicy` (capture-sdk, `fieldvoice.capture.sdk.trigger`) is 08 §8.3 as data; entry points carry out its route. **Start shift from the tile, the widget and the "Start shift" notification all go through `StartShiftTrampolineActivity`** (the widget and notification could start the FGS directly under F11, but the trampoline also shows the permission screen when preflight fails); the shift starts in its `onResume`, with `fromVisibleUi = true` passed by intent extra and the entry point's own trigger. With a shift running, presses go straight to the service (reducer) via `CaptureSdk.handle`; with none, Record/Stop are dropped, so nothing starts the service to deliver one. The tile toggles the shift (on → Stop shift). The boot receiver posts the prompt only if a shift was running in the boot that ended (or, for `MY_PACKAGE_REPLACED`, this boot), using a `SharedPreferences` boot-count marker until T2.9's snapshot. The media button (`CaptureSdkConfig.mediaButtonTrigger`, default false): double press within 500 ms, headset route only, toggles recording, never starts or stops a shift. The widget lives in ui-components (Glance needs Compose).

**T2.8 Onboarding and permissions.** deps: T2.7.
- Does: the permission order from 08 §8.2, with notifications required before Start shift (F7); an OEM battery-exemption checklist (Pixel and Samsung); a consent and location notice screen that records its version (`ConsentRecorder`); manifest hardening (backups excluded, cleartext off, only the necessary components exported, 08 §10).
- Done when: the merged-manifest lint passes and `FOREGROUND_SERVICE_DATA_SYNC` is absent (F13).
- As built: the consent notice is step 0, before 08 §8.2's list (Play wants the disclosure before the prompts). `ConsentRecorder.record` is blocking, not `suspend`. The app owns the notice text and `CaptureSdkConfig.consentNoticeVersion`; a new version blocks Start shift again until accepted. Activity recognition, Bluetooth and Live Updates are modelled but not offered until a feature uses them. The kill-and-resume self-test waits for T2.9's resume alert (T2.9 built the alert; the self-test itself is still not done).

**T2.9 Process death and recovery.** deps: T2.6, T2.7.
- Does: the 08 §2.6 behaviour for each state; the `ApplicationExitInfo` user-stop path (F8); the "Tap to resume" alert; a dismissed-notification re-post (F6); `SweepWorker` and `RetentionWorker` (7-day local audio, 12 h trail).
- Test: the fault matrix (08 §9.3) on the emulator. **[HW]** for the Samsung OEM-kill row.
- Decided in T2.9 (see 13-progress): the recovery snapshot is **SharedPreferences** (`PrefsSnapshotStore`, `commit()`), not DataStore, and the runner writes it **ahead of** the transition's other effects, so a death while closing or sealing is recovered as the state being entered. It replaces T2.7's boot-count marker (reboot = new boot count or a monotonic clock that went back). `StartupRecovery` runs at every process start (boot/update broadcasts included: the receiver only waits for it) and from `SweepWorker` when the snapshot is active, no service is attached and the heartbeat (60 s, snapshot + shift row) is > 3 min old; a semaphore keeps it from sealing a package a new shift writes. `onStartCommand` stays `START_NOT_STICKY` (08 §2.6 step 5's sticky restart is replaced by process start + sweep). 08 §2.6's table is `RecoveryRules`: user stop (`USER_REQUESTED` or `USER_STOPPED`) and Stopping → shift ENDED, no alert; a revoked mic → PERMISSION_LOST; Recording → RECORDING_INTERRUPTED (with saved duration) even after a reboot; reboot/update → the restart prompt; a manual pause → nothing; else TAP_TO_RESUME. Recovery alert taps open the trampoline; in-shift `Alert` effects open the app. F6: first swipe re-posts a compact notification, the second is respected (no more updates) and the home screen shows a banner. PCM parts are released once the `chunk` event is fsynced; the sealer rebuilds released chunks from FLAC + logged event (sha256 checked). Retention purges only DONE audio (receipts are unsigned), deletes shift logs (they carry the location events) 12 h after the shift ended, and crypto-shreds purged scopes.

**T2.10 Logging hygiene and screen policy.** deps: T0.3.
- Does: `Telemetry` and `Redactor` in place of `Log.*`; R8 stripping of `Log.v/d`; `FLAG_SECURE` on content screens; lock-screen notifications that show only the report type.
- Test: a lint rule banning `android.util.Log` outside the `Telemetry` implementation.
- Built (decisions that change 08 §10): `Telemetry` is `event(name, attrs)`, `error(name, t?, attrs)` and `debug(name, attrs)` (no free-text message; 08's `error(t, attrs)` gained a name). `Telemetry`, `Redactor`/`DefaultRedactor`, `TelemetryFormat`, `ScreenPolicy` and `LockScreenText` live in `core-model`; `LogcatTelemetry` in `security-impl` is the only file allowed to use `Log`. The "lint rule" is the root task `checkNoAndroidLog` (plugin `fieldvoice.log.policy` in build-logic, in `check`), which also requires the R8 `Log.v/d` rule in `app-fieldcrew/proguard-rules.pro`. The ongoing shift notification stays `VISIBILITY_PUBLIC` (fixed status text; a public version would drop its lock-screen Stop actions); every other notification is `VISIBILITY_PRIVATE` with a generic public version. Review notifications (M4) use `LockScreenText.reviewTitle(type, lockscreen_detail)`.

**M2 exit test.** Script it: start a shift → press the button → speak → stop → turn on airplane mode → kill the process → reboot → turn off airplane mode. The Session then appears on the server with its chunks, events and trail, and the trail is aligned on one clock.

### M3 — Hands-free capture (Phase 2a)

**T3.1 Keyword sets and engine.** deps: T1.9, M1 data review.
- Does: start, end, confirm, cancel, continue, urgent and change-location phrases in English (08 §4.4); the `WakeWordEngine` with sherpa-onnx (or the Porcupine adapter, if M1 chose it); Silero VAD; tuning from the M1 thresholds.
- Done (T3.1, provisional until M1): en-US phrases picked from the host replay (evals/wakeword/report.json), not field data: `okay field voice`; `stop recording`, `finish report`; `cancel recording` (#0.35); `this is urgent`, `urgent report`; `continue`; `yes confirm`, `that's correct`; `change location`, `wrong location`; `repeat that`; `ask me later`; `more details`. KWS is **VAD-gated** (08 §4.3) with `GatedSpotter` (hangover 1 s < sherpa's ~1.5 s self-reset, backfill 300 ms), Silero v4 via `Vad.compute()`. Thresholds, VAD and gate are config (`ListenTuning` JSON). M1 still re-picks from false accepts per hour on field noise.

**T3.2 Wake → Recording with pre-roll.** deps: T3.1, T2.1.
- Does: on wake, copy at most the pre-roll from the ring into the Session; run a latency test (08 §4.7).
- Test: fixture replay "clean wake + report", with the start time within ±150 ms.
- Done (see 13-progress): the listener runs on the capture state thread at the 250 ms heartbeat, not on its own thread (08 §4.1 T2); a keyword's start is the VAD's speech start less a 120 ms guard (`GateConfig.startGuardMs`) when that is inside the engine's window; models are not in the APK and reach debug builds via `tools/push-models.sh` (how they ship to the pilot is an M5 item); with models present `CaptureParams.vad` turns on, so button recordings also get the silence knock and stop.

**T3.3 Layered stop.** deps: T3.2.
- Does: stop on whichever comes first: the end phrase plus 0.7 s of silence; the 8 s silence knock then the 20 s auto-stop; the length cap; or a button. "Continue" within 3 s re-opens recording.
- Test: fixture cases for "end phrase mid-sentence must not stop", "missed end word" and "continue".
- Done (see 13-progress): "end phrase plus 0.7 s of silence" also needs the speech to end with the phrase: a VAD speech end more than 700 ms past the phrase's end (`CaptureParams.endRunOnMs`) rejects it. "Continue within 3 s" is judged by where the phrase started, and the seal waits 1.5 s past the window (`continueGraceMs`) for the spotter to report it; the reopened Session keeps the audio from its old end, so it has no hole (the server trims the end phrase and "continue" from the logged spans).

**T3.4 Earcons and feedback.** deps: T3.2.
- Does: the earcon set from 04 §1.2; audio focus only while the FGS runs (F5); a Live Update notification only while Recording (F10); no earcons during a call.
- Test: reducer invariant 4.
- Done (see 13-progress): earcons are synthesised in code (`feedback/Earcons`), not shipped as audio files, so their contours are tested; haptic twins come from the reducer; speech covers every `Speak` key and never says a keyword. No wake-word threshold boost during cues (it rebuilds the spotter's streams and would cut a "continue" said just after the stop earcon); T4.4's read-back is where it belongs. Not done: the 04 §1.2 volume floor and E3(d)'s loudspeaker mute.

**T3.5 Interruptions.** deps: T3.3.
- Does: Paused during a phone call, on the mic toggle, or on the user's pause, with a spoken notice and auto-resume; Bluetooth drop mid-Session starts a new epoch.
- Test: fixture cases for the call, the mic block and the Bluetooth drop. **[HW]** for the real Bluetooth drop.
- Done (see 13-progress): calls come from the capture layer's audio-mode listener (no READ_PHONE_STATE); a report a call cuts is sealed `phone_call` and its outcome is said when the call ends, since nothing can be said during it. On Android 17 the system mic toggle silences our client instead of handing us zeros, so "silenced while no other app records" is told as blocked. Losing an external mic starts a new epoch (`route`), the Session goes on. User pause: notification (15 min), app and SDK. Not done: geofence pause (04 §2.5), "ignore mode changes we caused" (no earbud mode yet, T1.8), pause/resume on the tile and widget.

**T3.6 Urgent hint and hazard fast path.** deps: T3.1, T2.6.
- Does: the urgent hint is set only from a local signal (the urgent keyword, the Hazard button or a report-type preset; 12 R7); while recording, chunks and partial events upload immediately; Wi-Fi-only is ignored for urgent Sessions.
- Server: a per-device rate limit on the urgent hint (in T2.4's slice).
- Done (see 13-progress): the hint comes from the urgent keyword, the Hazard button (`CaptureSdk.hazard()`, home screen, the recording notification's Mark urgent) or `CaptureSdkConfig.reportType.urgentByDefault`; nothing remote sets it. A hint after the start marks the Room row and the next upload run repeats the open with `urgent_hint`, which the server now accepts once while `receiving` (same limit, same placeholder). While an urgent Session records, its events so far go to the new `PUT /sessions/{sid}/partial-events` after each chunk (from an in-memory copy: the encrypted log can't be read until closed). Wi-Fi-only is a user setting (`CaptureSdk.wifiOnlyUploads`); on a metered network the in-service uploader hands non-urgent Sessions to WorkManager (UNMETERED). Not done: server-urgent (`urgentServer`) handling, which comes with the result fetch (T4.2).

**T3.7 Fixture replay suite.** deps: T3.3, T3.5.
- Does: every case in 08 §9.2 except the Kannada one, both on the JVM and through Hilt-injected on-device replay; run on the 16 KB-page emulator image.
- Done when: every case is green in CI.
- Done (see 13-progress): the cases live in `evals/android-replay/<case>/` (`script.yaml` + `expect.yaml`, audio composed from `say` clips over a seeded floor, or a field `audio.wav`); one runner (`capture-sdk/src/replay`) plays them through the real ring, controller, reducer, chunk writer and sealer with the **real** sherpa-onnx KWS and Silero VAD: host natives on the JVM (`FixtureReplayTest`), the AAR via `Listening.create` on the device (`FixtureReplayOnDeviceTest`, Pixel_7a API 37, 16 KB pages). 9 cases × 2–3 voices green on both; TTS barge-in is defined and skipped until T4.4. **Deviations:** the device replay drives the capture controller with an injected `FixtureAudioCapture`, not through Hilt (the capture path has no Hilt graph: `CaptureSdk` builds the service's dependencies itself); each case runs with the voices the engine hears (TTS recall is ~73 %, measured in `evals/wakeword/report.json`). CI: a new macOS `replay` job (fetches models, makes the clips, fails on any skip); not yet run on GitHub.

### M4 — Review (Phase 2b)

**T4.1 Stub report endpoint.** deps: T2.4, T0.5.
- Does: `GET /sessions/{sid}/result` returns a `ReportDraft` fixture chosen by a dev header or by round robin. Add fixtures in `schemas/fixtures/` for PIN, CLOUD, CORRIDOR, CANDIDATES, UNRESOLVED, a hazard (urgent, unconfirmed), screen-only and a Q&A answer. Also handle `confirmations` and `revisions`, bumping the version and returning 409 on a stale base.
- Test: the fixtures validate, and the same fixtures feed the JVM tests.

**T4.2 Result fetch and FCM.** deps: T4.1, T2.6.
- Does: `FetchResultWorker`; FCM `{"t":"sync"}` only (10 §0.8); expedited fetch on high priority (F9); a server-side push sender stub; and SSE while a screen is open (optional, after polling works).
- Test: MockWebServer plus an FCM test message on the emulator.
- Done (see 13-progress): `FetchResultWorker` (unique `fetch-<sid>`, first fetch 20 s after the commit, appended polls with the server's `poll_after_s` doubling to 15 min, `Retry-After`, backoff, give-up after 8) stores the report, transcript and answer in Room and moves the Session to RESULT_READY (DONE when there is no report), setting `urgentServer` when the server judged a Session urgent that the phone did not mark. The push contract is now exactly `{"t":"sync","v":"1"}`; a high-priority one fetches every Session a result can still change as expedited work. The server sends it through a push sender stub (log only) when a stub result is ready and when a supervisor revises a report. The FCM token goes to `PUT /devices/{id}/push-token` with the read client. A content-free "Report ready" notification shows only outside a shift. Not done: SSE (optional); a real FCM sender and Firebase project (FCM stays off until the app gets its `google-services` resources), so the emulator test calls the push handler directly instead of receiving an FCM message; deleting the token on sign-out.

**T4.3 Voice review dialog.** deps: T4.2, T3.1.
- Does: the pure dialog state machine from 08 §6.2 in `core-model`; the review policies Implicit (with an undo window), Explicit, AskSlot, ScreenOnly and Answer; "confirm", "change location" and "cancel"; and **never confirm silence** (invariant 5).
- Test: table-driven tests plus property tests.
- Done (see 13-progress): `ReviewDialog` in `core-model` (`fieldvoice.core.model.review`) implements every 08 §6.2 row as a pure reducer with typed prompts and `Revision` effects; timeouts and the undo window start when TTS finishes. The read-back is the server's `spokenSummary` plus a short command hint. Table tests cover each of the 21 rows (the coverage test reads the table from 08), and property tests check that no confirm comes without a CONFIRM command or an expired undo window, and no discard without CANCEL. Not done: the `ReviewCoordinator` that decides when to voice a report and runs the effects (with T4.4).

**T4.4 TTS read-back.** deps: T4.3.
- Does: en-US TTS of `spokenSummary`; barge-in; only while the FGS is running.
- Test: the fixture case for TTS audio mixed into the mic.
- Done (see 13-progress): `ReviewCoordinator` (08 §6.1 channel rules, the dialog's runner) and the read-back on Android TTS, only while the capture FGS runs. Barge-in uses the review keyword set boosted by +0.10 while a line plays, AEC on the recorder, and an echo guard that ignores a phrase only while the phone itself is saying it (word timings from `onRangeStart`). Outcomes go to Room's revision outbox for T4.5. Three replay cases mix the read-back into the mic: barge-in, echo that must not count, and a wake over the read-back. **Deviations:** the hint names the real phrases ("yes confirm", "change location", "cancel recording"); "change" goes to the screen (no slot-answer recording yet); escalation is its own outbox kind until the API has a field for it. Without AEC, recall over the read-back is poor (measured); on-device AEC is unverified.

**T4.5 Revision outbox.** deps: T4.3.
- Does: `ReviewRepository.submit` writes to the outbox; `RevisionOutboxWorker` sends in order; a 409 rebases automatically or shows the conflict UI (08 §6.5).
- Done (see 13-progress): `RevisionSender` + `RevisionOutboxWorker` send the outbox FIFO per report with `If-Match` and the revision id as `Idempotency-Key`; a stale version (the API's **412** `version_conflict`, not 08's 409) rebases when the server's change misses the revision's keys, else becomes a CONFLICT the worker settles on the home screen (keep mine / use the updated report). **Deviations:** `escalate` goes as a confirm (expedited); the outbox is written by the T4.4 voice review host, not a `ReviewRepository` (T4.6 adds the screen's writes); tested against a fake of `reports.py`, not the running API.

**T4.6 Screen review.** deps: T4.5.
- Does: a Compose review screen (04 §2.3) with slot chips, evidence playback using word timestamps (`PlaybackController`), and a MapLibre Native map drawing pin, 68/95 % clouds, a corridor, candidates and unresolved, following 04 §3.3. Drag the pin to change the location. Also the queue screen and batch review (04 §2.4).
- Test: screenshot tests for every geometry fixture at 1× and 2× font scale, light, dark and high contrast; 72 dp targets.
- Done (see 13-progress): the review screen (slot chips, word-timed playback, edits to the outbox shown over the stored copy), the map, the queue with batch confirm and "Review all", and 30 Roborazzi screenshots plus 72 dp target checks. **Deviations:** geometry is drawn in Compose over a MapLibre basemap, not as MapLibre layers; no tile style is configured yet (`-Pfieldvoice.mapStyleUrl`); "re-speak only that field" and changing the type aren't offered; no in-vehicle mode; "Send over mobile data" turns Wi-Fi-only off.

**T4.7 Hands-free end-to-end against the stub.** deps: T4.4, T4.6, T3.6.
- Done when: a scripted run (speaker → emulator mic, or a fixture injection) shows a wake → hazard report → urgent chunk upload → stub result → spoken summary → "confirm" → `DONE`, with no touch input.
- Done (see 13-progress): `tools/e2e-hands-free.sh` runs capture-sdk's `HandsFreeEndToEndTest` on the emulator against the dev stack (stub pinned to `hazard-urgent` with the new `FV_STUB_ROTATION`): wake → "this is urgent" → a chunk uploaded while recording → stub result → Android TTS read-back → "yes confirm" → escalate acked → `DONE`, with no touch input; passed twice. **Deviations:** fixture injection (a real-time fixture mic through a `CaptureSdk.micForTests` seam), not speaker → mic; the Keycloak login pages are filled in over HTTP instead of a Custom Tab; the result comes from the 20 s fetch timer, not FCM (no Firebase project); not in CI.

**M4 → server handoff.** When the separate server plan delivers real ASR, extraction and geo, the stub moves behind a dev flag. The phone changes nothing, because the contract is the same `ReportDraft` schema.

### M5 — Pilot hardening (Phase 3)

Broken into tickets 2026-12-14, after M4 landed and before the M1 hardware data exists. Tickets that need that data say so. Two more tags join **[HW]**: **[EXT]** needs an outside account, decision or asset (a Play Console or Firebase project, the production domain and its CA), and **[LEGAL]** needs the legal review. Code for an [EXT] ticket can be written against a fake, but the ticket isn't done until the real thing exists.

**G5.0 Legal sign-off gate.** deps: none. **[LEGAL]**
- Does: legal review of the consent notice, earcons, pre-roll length, location notice, retention (audio, trail, local after ack), all-party-consent states, BIPA and CUBI, and whether a manager can see a pause (12, open question 6). Each answer becomes a compiled default or an org setting, and is written into 13-progress.
- Done when: the sign-off is recorded. Nobody outside the team uses the app before this (P11). Not a code ticket, but T5.13's staged rollout waits on it.

**T5.1 DPoP at the token endpoint.** deps: T2.5.
- Does: a spike first. Turn DPoP on for `fieldvoice-android` in Keycloak 26.8.2 and check that both slots' refresh tokens bind to `cnf.jkt` for a public client and that rotation keeps the binding (12, open question 1; 10 §13). If it works, `SenderConstraint.Dpop` signs proofs (`htm`, `htu`, `iat`, `jti`, server `DPoP-Nonce` retry) with `K_dev` through `DeviceKey.signEs256`, for code exchange, refresh and revocation. If it doesn't, write down the mTLS fallback (12 R5) as its own ticket and stop.
- Test: JVM tests for the proof's claims and the nonce retry against MockWebServer; an emulator test against the dev stack in which the token's `cnf.jkt` matches the enrolment key's thumbprint; the proof-signing time on the emulator is logged (10 §13 asks for TEE vs StrongBox numbers, so the real number is **[HW]**).

**T5.2 DPoP at the API.** deps: T5.1.
- Does: `Authorization: DPoP <at>` plus a proof with `ath` on every API call from both clients; the API checks the proof against the token's `cnf.jkt` and the jkt registered at enrolment, with a `jti` cache, an `iat` window and a nonce; a bearer token is refused once an org turns DPoP on. One proof per chunk PUT, reusing the server nonce (10 §6.3).
- Test: server tests for a replayed `jti`, a wrong `htu`, a stale `iat`, a missing `ath` and a bearer token; `tools/e2e-hands-free.sh` passes with DPoP on.

**T5.3 Key attestation at enrolment.** deps: T2.5.
- Does: the server verifies the attestation chain the phone already sends (`attestation_chain`) against Google's roots and the revocation list, checks the challenge, that the key is the SPKI being registered, that it is hardware-backed, and the `attestationApplicationId` (package and the app-signing digest, set per environment until T5.13 gives the Play digest). The verdict is stored on the device row. Policy per 10 §6.5: no valid attestation means enrolment is refused unless an admin override is logged. The dev stack accepts the emulator's software attestation behind a dev flag.
- Test: server tests with recorded chains (a valid one, a software one, a revoked one, a wrong package, a wrong challenge); the emulator's chain passes only with the dev flag. **[HW]** for a hardware-backed chain from a Pixel and a Samsung.

**T5.4 Signed manifest and signed receipt.** deps: T5.3.
- Does: the phone signs the sealed manifest as a JWS (ES256, `K_dev`) over its JCS form (10 §6.4), and the API checks it against the device's key at finalize. The API signs the finalize `receipt` (today `jws: null`) with an org-scoped key whose public half the phone pins at enrolment (12 R4). Rotating that key is a signed update, never a silent change.
- Test: JVM tests for the JCS canonical form against the RFC 8785 vectors; server tests for a bad signature, a manifest from another device and a tampered receipt; the phone rejects a receipt signed by any other key.

**T5.5 Crypto-shred on a verified receipt.** deps: T5.4.
- Does: the 10 §4.10 rules. A verified receipt marks the Session acked; when local retention expires (setting from G5.0), delete the wrapped DEK, then the files, with `secure_delete` and a WAL checkpoint. Never delete an un-acked Session. This replaces the "keep until 7-day retention" rule of ADR-0002.
- Test: JVM tests that nothing is deleted without a verified receipt, that a forged receipt deletes nothing, and that the file is unreadable once the key row is gone; an emulator test for the full path.

**T5.6 App lock for content screens.** deps: T4.6.
- Does: 10 §4.4. A Keystore key with `setUserAuthenticationParameters(timeout, BIOMETRIC_STRONG | DEVICE_CREDENTIAL)` wraps a UI session token; the report list, transcript, playback and map need it after N idle minutes (org setting, default 5). Voice confirm and cancel stay available while locked. Handles `KeyPermanentlyInvalidatedException` (new biometric, lock screen removed) by re-enrolling the gate (10 §4.5). Also the lock after N days without server contact (10 §6.6): content screens lock, capture goes on.
- Test: emulator tests with a set PIN: locked after the timeout, unlocked by the PIN, a new fingerprint invalidates the key, hands-free review still works while locked.

**T5.7 Hardened mode, phone side.** deps: T5.4.
- Does: 10 §4.3 on API 35+. `K_read` (EC P-256 agree key, `setUnlockedDeviceRequired(true)`); each Session's DEK is wrapped with Tink `HybridEncrypt` to `K_read.pub` and to the org's upload key (pinned at enrolment, signed by the server). Playback needs the device unlocked. Below API 35 nothing changes. The manifest gets the `enc` block (12 R3).
- Test: emulator tests on API 35+ that capture and upload run while locked, and that playback fails while locked and works after unlock; a JVM test that the manifest's `enc` block validates against the schema.

**T5.8 Hardened mode, upload and server.** deps: T5.7.
- Does: chunks go up as ciphertext with `ChunkReceipt.encrypted: true` and `Repr-Digest` over the ciphertext; the server keeps the unwrap key out of the API process (a KMS, or a stand-in on the dev stack), and the FLAC header and plaintext-hash checks move after the HPKE decrypt (12 R3). The receipt is issued only after a test decrypt (10 §4.10).
- Test: server tests for a wrong wrapped key, a ciphertext that doesn't match the plaintext hash, and a mixed encrypted and plaintext Session; `tools/e2e-hands-free.sh` passes on an API 35+ emulator in hardened mode.

**T5.9 Network hardening.** deps: none. **[EXT]** (production domain and CA)
- Does: 10 §7. TLS 1.2 minimum on every OkHttp client, `ProviderInstaller` at start, Certificate Transparency on, and CA-level SPKI pins for the production API origin (two CA vendors and an offline backup key, no expiry). Runtime pins from the enrolment QR for an on-prem server. A pin failure stops uploads, keeps the queue, shows "Network blocked by a security check" and logs an event; it never falls back to unpinned.
- Test: a JVM test that a server with an unpinned certificate is refused and the queue is kept; a test that the merged `network_security_config` matches a reviewed copy, so a later edit can't weaken it silently.

**T5.10 Samsung battery-killer flow.** deps: T2.8, T2.9. **[HW]**
- Does: on Samsung, detect "Sleeping apps" and "Deep sleeping apps" and the adaptive battery state, and walk the worker through exempting the app (08's OEM rows; dontkillmyapp's Samsung steps). Builds T2.8's missing kill-and-resume battery self-test. Fills the Samsung OEM-kill row of the fault matrix.
- Test: JVM tests for the flow's states; on a Samsung, a 2 h screen-off shift with no killed listener.

**T5.11 Battery mitigations.** deps: M1 battery data. **[HW]**
- Does: only if M1 measured over 15 % per 9 h shift (07 §5.5): gate keyword spotting behind an energy or VAD check; pause listening when the phone is face-down or outside shift hours. If M1 measured 15 % or less, this ticket closes with the numbers and no code.
- Test: the replay suite still passes with the gate on (no lost wake phrases); a battery harness run (08 §9.4) on the Pixel and the Samsung shows the drop.

**T5.12 Media-button trigger.** deps: T3.2, T3.7. **[HW]**
- Does: first the security test T-03 (10 §13; 12, open question 2): can another app inject media-key events into our session? If it can't, add a headset-button trigger, off by default and turned on per org. If it can, close the ticket with the result.
- Test: T-03 on a Pixel and a Samsung with earbuds; then a replay case for the trigger.

**T5.13 Distribution.** deps: G5.0. **[EXT]** (Play Console)
- Does: a private app on Managed Google Play (12 R11) with Play App Signing; register the Play signing digest in T5.3's attestation check, in Play Integrity and in `assetlinks.json`; the Play Console declarations of 08 §8.5 (the FGS-type video, data safety) and `IsMonitoringTool` if Play requires it for private apps (10 §13); staged rollout tracks. Models ship in the signed app (10 §8.3: an install-time asset pack), which closes the M3 "how models reach the pilot" item.
- Test: an internal-track build installs on a managed test device and finds its models with no `push-models.sh`.

**T5.14 Play Integrity as a signal.** deps: T5.4, T5.13. **[EXT]**
- Does: 10 §6.5. A standard Integrity token at enrolment and at finalize, with `requestHash = sha256(manifest)`; the server decodes it through Google's API. Enrolment follows the T5.3 policy. At finalize a failed verdict **never blocks a hazard report**: the report is accepted and flagged `integrity_weak`. Request a quota increase before the pilot.
- Test: server tests with recorded verdicts (pass, a device-integrity failure, a request-hash mismatch) and a check that a hazard report with a failed verdict still lands.

**T5.15 Firebase and real FCM.** deps: T4.2. **[EXT]** (Firebase project)
- Does: the app's `google-services` resources turn FCM on; the server's push sender stub becomes a real sender with credentials from the deploy secrets; delete the FCM token on sign-out and wipe (10 §7.4). Left over from T4.2.
- Test: an emulator with Play services gets a real `{"t":"sync"}` push from the dev stack and fetches the result without the 20 s timer.

**T5.16 On-device draft STT engine.** deps: T3.1.
- Does: sherpa-onnx with an English streaming model, run on the finished Session's audio (never on the idle stream) while offline or as a preview; model size, real-time factor and word error rate measured on the replay clips. Ships with the T5.13 model pack.
- Test: a host test over the replay clips writes `evals/draft-stt/report.json` with WER and RTF; an emulator test transcribes one clip.

**T5.17 Draft transcript upload and preview.** deps: T5.16.
- Does: `draft.json` (words with timings) uploaded with the Session and listed in the manifest; the review screen shows the draft until the server's transcript arrives. The server stores it and doesn't trust it for extraction.
- Test: schema round-trip for `draft.json`; JVM tests that the server transcript replaces the draft; a screenshot of the preview.

**T5.18 Observability.** deps: T4.2.
- Does: OpenTelemetry metrics (no content, through the existing `Redactor`) for end of speech → draft latency, queue lag and battery % per shift (07 §7), exported when online to a collector on the dev stack. The API exports its side of the same latency.
- Test: JVM tests that no metric carries content; the dev stack's collector shows one Session's latency after `tools/e2e-hands-free.sh`.

Not in M5 and left for later: T1.8 (earbud route, **[HW]**); remote wipe and `device_revoked` (10 §6.6); reproducible builds and SBOM gates (10 §8.4); slot-answer recording and in-vehicle mode (T4.4, T4.6); a self-hosted tile style (T4.6).

## 4. M5 — Order and blockers

The M5 tickets are in §3. They fall into three groups.

| Group | Tickets | Can start now? |
|---|---|---|
| Code and emulator only | T5.1 → T5.2; T5.3 → T5.4 → T5.5; T5.7 → T5.8; T5.6; T5.16 → T5.17; T5.18 | Yes. T5.1 starts with the DPoP spike, because its answer (DPoP or mTLS) changes T5.2 |
| Need an outside account or decision **[EXT]** | T5.9 (production domain and CA), T5.13 (Play Console), T5.14 (after T5.13), T5.15 (Firebase) | Code against fakes; done only with the real thing |
| Need hardware or M1 data **[HW]** | T5.10, T5.11, T5.12 | No. T5.11 may close with no code |

Suggested order for one developer: T5.1, T5.2, T5.3, T5.4, T5.5 (the security path ADR-0002 deferred), then T5.6, T5.7, T5.8, then T5.16, T5.17, T5.18. The [EXT] tickets start as soon as their account or decision exists. G5.0 runs alongside and must finish before T5.13's rollout reaches anyone outside the team.

## 5. What this plan doesn't cover

- The server pipeline beyond the minimum slice and the stub: ASR engine selection, extraction, the geo engine, RAG, the dashboard, overlays and exporters. That's the separate server plan.
- The Claude skills in `skills-draft/`. They depend on `fieldvoice-geo`.
- A second vertical (`app-sitelog`).
- Spanish or any other locale.

## 6. Risks specific to this plan

- **No hardware yet.** M1's purpose is measurement, so its exit depends on getting a Pixel, a Samsung and earbuds. Every [HW] ticket is coded and emulator-tested ahead of that, but M1 can't finish without them.
- **sherpa-onnx JVM bindings on the host** are [K] in 08 §9.2. If they don't work on macOS arm64, fixture replay is on-device only, and CI needs an emulator job.
- ~~**DPoP is unverified** with Keycloak and AppAuth.~~ Resolved by T5.1: Keycloak 26.8.2 binds both slots' grants with DPoP, and AppAuth never sees a token request.
- **English wake-phrase choice** is provisional: T3.1 picked `okay field voice` from synthetic-voice recall (no field data yet); M1 re-picks from false accepts per hour on field noise, not by taste.
