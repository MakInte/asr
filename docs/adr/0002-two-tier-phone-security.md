# Two-tier phone security: structural baseline now, hardening before pilot

`docs/android-research/10-android-security.md` designs a full MASVS-level phone. Several parts of it rest on unverified integrations (DPoP in Keycloak and AppAuth) or need server work that doesn't exist yet (signed finalize receipts, attestation checks). We split it into two tiers.

**Baseline, built from the first commit** because it is structural and expensive to retrofit:
- idle audio can never reach disk or network (a RAM-only ring buffer with no serialiser, enforced by a build test);
- nothing remote can start capture;
- Tink StreamingAead for audio;
- SQLCipher for Room;
- backups and device transfer excluded, and `FLAG_SECURE` on content screens;
- cleartext traffic off;
- no content in logs;
- OIDC (Keycloak + AppAuth) with bearer tokens;
- separate upload-only and read credentials.

**Pilot hardening**, deferred until before any crew outside the team uses the app: DPoP or mTLS token binding, Keystore key attestation, Play Integrity signals, the signed finalize receipt, and the API 35+ hardened mode.

## Consequences

Until the signed receipt exists, the phone does **not** crypto-shred a Session when the server acknowledges it. It keeps encrypted audio until local retention expires (7 days by default). The upload-only credential is a plain bearer token in the MVP, so a stolen one can upload but cannot read anything.

**Update, 2026-12-14 (T5.4, T5.5):** the signed receipt exists, and the 7-day rule above is gone. A Session is acked only by a finalize receipt whose signature verifies against the org key pinned at enrolment. Retention then deletes its data key, then its files and draft transcript, once the report is settled or 24 h after the receipt, whichever comes first (10 §4.10; the 24 h default is a G5.0 legal item, capped at 7 days). A Session without a verified receipt is never deleted automatically, however old; only the user's own trash still purges un-acked Sessions after its 24 h undo window. The upload token is DPoP-bound since T5.2.
