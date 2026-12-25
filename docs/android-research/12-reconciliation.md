# 12 — Reconciling the phone model, server model and security designs

2026-12-10. Docs 08 (phone model), 09 (server model), 10 (phone security) and 11 (server security) were written in parallel. This page records where they disagreed and which version wins. When an item here changes another document, **this page takes precedence** until the other document is edited to match.

## Agreed decisions

| # | Topic | Conflict | Decision |
|---|---|---|---|
| R1 | Idle audio buffer | 07 and 10 say "2 s RAM ring buffer only". 08 uses an **8.19 s** RAM ring so the keyword spotter and VAD can catch up after the wake word | Keep the 8.19 s ring **in RAM only**. The security guarantee is about what gets **saved to disk**: at most **2 s of pre-roll** (compiled cap), 0.5 s by default (10 SEC-02). The ring buffer is never serialised, swapped to a file or logged. Test T-02 in 10 also covers this. Correct the wording in 07 §7 |
| R2 | Maximum recording length | 10 hard-codes ≤ 5 min. 08 has 5 min by default and **15 min for a construction daily log** | Compiled cap **15 min**. Each `ToolConfig` defaults to 5 min, and the daily log uses 15 min. Organisations can lower it, never raise it |
| R3 | Upload encryption | 10 §4.3 "hardened mode" uploads **ciphertext** plus a session key wrapped for the server. 09 and 11 check the `Repr-Digest` and the FLAC header on upload, which assumes **plaintext** behind TLS | **Baseline (MVP):** plaintext FLAC over TLS, checked as in 09/11. **Hardened mode (API 35+, Phase 3):** `Repr-Digest` is computed over the ciphertext. The FLAC header check and the plaintext hash from the **signed manifest** move into the decode sandbox, after an HPKE decrypt in the `assemble` job. The server's unwrap key lives in KMS, not in the API process. 09 needs a `ChunkReceipt.encrypted: bool` field and a manifest `enc` block |
| R4 | Server acknowledgement before the phone deletes audio | 10 SEC-11 requires a **signed** server ack before crypto-shred. 09's `ChunkReceipt` and finalize response aren't signed | Add a `receipt` to the finalize response: a JWS over `{session_id, chunk digests, manifest digest, stored_at}` signed by an org-scoped server key the phone pinned at enrolment. The phone deletes local data only after verifying that receipt **and** the retention window passing. Chunk-level receipts stay unsigned, for resume only |
| R5 | Phone credentials | 11 has DPoP-bound access tokens **plus** a separate 90-day upload-only credential. 10 has DPoP plus attestation, but doesn't mention the upload-only credential | Adopt 11's split. The upload-only credential is also DPoP-bound to the same Keystore key, works only on `PUT/HEAD chunks`, `finalize` and `trail`, and cannot read anything. 08 `sync/` holds two token slots. DPoP support in Keycloak and AppAuth is **unverified** (10 §13, 11). The fallback is mTLS with a Keystore-attested client certificate |
| R6 | Where uploads run | 08: during a shift, uploads run inside `CaptureService` (Android 16 job quota), with WorkManager as fallback | Accepted. Security consequence: the uploader runs in the same process as the mic code, so it gets the **upload-only** credential, never the read token |
| R7 | Urgent hazards | 09 creates a placeholder hazard at session create, before ASR. What tells it the session is urgent? | The phone sets `urgent_hint` only from a **local** signal: a hazard keyword from the spotter or an explicit "urgent" command. The server treats it as a hint: the placeholder appears as *unconfirmed, unverified*, and can't be used to spam supervisors (per-device rate limit; 11 API4) |
| R8 | Postgres version | 07 says 16. 09 picks **18.7** | 18.7 with PostGIS 3.7 and pgvector 0.8.7, as 09 verified. Correct 07 |
| R9 | Session IDs | 07 and 08 use a ULID made on the phone. 11 warns that phone-chosen IDs create a cross-tenant unique-key side channel | Keep the ULID with an **`(org_id, id)` composite primary key**, and return 404 for another organisation's IDs (09 §2, 11). Already compatible; noted here so neither side drifts |
| R10 | Who can start recording | 10: nothing remote (server, FCM, MDM, other apps) can start listening or recording | Binding on 09 as well: there is **no** API endpoint or FCM message type that starts capture. Add a contract test that the OpenAPI document has no such operation |
| R11 | Distribution | 10: a public Play listing likely falls under the employee-monitoring rules in Play's Stalkerware policy | Plan for **private distribution via Managed Google Play** for pilot fleets. Only reconsider a public listing after legal review |

## Doc edits still needed (not done yet)

- 07 §2 and §7: R1 wording, R8 version, R3 baseline vs hardened mode, and the link to this page.
- 08 `sync/`: two credential slots (R5), verifying the signed finalize receipt (R4), the `urgent_hint` source (R7), the 15 min cap (R2).
- 09 OpenAPI: `receipt` on finalize (R4), `encrypted` and manifest `enc` (R3), upload-only scope (R5), `urgent_hint` semantics and rate limit (R7), a no-remote-start contract test (R10).

## Open security questions that block building

1. Do DPoP-bound tokens work end to end with Keycloak and AppAuth? If not, use mTLS (R5). **Answered 2026-12-14 (T5.1): yes at the token endpoint.** Keycloak 26.8.2 binds a public client's refresh and access tokens to the proof key and keeps the binding across rotation (`deploy/dpop-spike.py`). AppAuth isn't involved: it only drives the Custom Tab, and token requests go through OkHttp. No mTLS fallback is needed.
2. Can another app cause our recording through headset-button events? Until tested, this trigger is off by default (10 §13).
3. Is `SET LOCAL app.org_id` safe through PgBouncer transaction pooling? There is a test in 11.
4. Does the S3 store support Object Lock (Garage or SeaweedFS)? If not, the audit-log copies need a cloud bucket.
5. Sarvam's DPA and training-use terms, if hosted Kannada ASR is chosen.
6. Legal: the pre-roll length, consent cues, retention of location trails, whether a manager can see when a worker paused, BIPA and India's DPDP Act.
