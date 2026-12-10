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
