# 26. Tamper-evident audit log

Desk research for feature idea 26 (`docs/feature-list.md`). It answers open security question 4 in `docs/android-research/12-reconciliation.md`. Checked 2026-12-14.

Markers: **[V]** means confirmed in the linked primary source. **[U]** means unverified, inferred, or only from a secondary source.

## Answer

**No. Garage cannot hold the audit anchors. They need a cloud bucket with Object Lock in compliance mode.**

- We run `dxflrs/garage:v2.6.0` (`deploy/docker-compose.yml`). Garage v2.6.0 has no Object Lock. Retention, legal hold and lock configuration are all "Missing" **[V]** ([s3-compatibility.md at v2.6.0](https://github.com/deuxfleurs-org/garage/blob/v2.6.0/doc/book/reference-manual/s3-compatibility.md)).
- Garage has no bucket versioning either. `GetBucketVersioning` is a stub that always says "not enabled" **[V]** (same page). S3 Object Lock requires versioning **[V]** ([AWS docs](https://docs.aws.amazon.com/AmazonS3/latest/userguide/object-lock.html)). So Garage can't add Object Lock without first adding versioning.
- The newest tag, `v3.0.0-beta1` (2026-11-25), still lists all of these as "Missing" **[V]** ([s3-compatibility.md at v3.0.0-beta1](https://github.com/deuxfleurs-org/garage/blob/v3.0.0-beta1/doc/book/reference-manual/s3-compatibility.md)). The only roadmap item is versioning issue [#166](https://git.deuxfleurs.fr/Deuxfleurs/garage/issues/166), which the docs link to. I couldn't read it because the forge blocks bots. No Object Lock issue was found **[U]**.
- Garage has no bucket policies (`PutBucketPolicy` is "Missing") **[V]**. Its key permissions are only read, write and owner, and write includes delete **[V]** ([permission.rs at v2.6.0](https://github.com/deuxfleurs-org/garage/blob/v2.6.0/src/model/permission.rs)). So there's no way to make an append-only key.
- SeaweedFS does have Object Lock, including compliance mode, since July 2025 **[V]**. But switching stores wouldn't fix the real problem. Any self-hosted WORM store is run by the same operators as Postgres. Someone with host access can delete the volumes underneath it. Threat model 11 lists the platform operator as a threat actor (11, §2). The anchor has to sit in a **different trust domain**: a separate cloud account, plus copies held by customers.
- **Recommendation:** keep Garage for audio and documents. Write hourly anchors to a small **AWS S3 bucket with Object Lock in compliance mode, in a separate AWS account**. That costs well under $1 a year. Also timestamp each anchor with a free **RFC 3161 TSA**. Put the latest anchor in every evidence pack (idea 25), so customers hold copies too.

## What the repo already plans

- 09 §3.5 has a per-org hash chain in `app.audit_event`. A trigger fills `prev_hash` and `row_hash`, and other triggers block UPDATE, DELETE and TRUNCATE. It says anchoring is "nightly … to WORM storage with S3 Object Lock" (SEC H9).
- 11 §7.6 and SR-26 say **hourly** anchors, signed with a KMS key, in compliance mode, with a nightly verifier.
- The two documents disagree on two points. 09 says nightly and 11 says hourly. 09 appends with a trigger, while 11 appends through a SECURITY DEFINER function. Settle both when building this; this note picks hourly.
- No audit code exists yet. A grep of the repo found `audit_event` only in the docs.
- `deploy/` has no KMS. The stack is Postgres 18 (`postgis/postgis:18-3.7`), Garage v2.6.0, Keycloak 26.8.2 and Caddy.

## Object stores compared

| Store | Object Lock | Compliance mode (no one can shorten or delete) | Who can still escape it | Cost for our anchor log (≈35 MB/year, 8,760 PUTs/year) | Fit |
|---|---|---|---|---|---|
| **Garage v2.6.0 / v3.0.0-beta1** (what we run) | No, and no versioning **[V]** | No | Anyone with a write key, or anyone with host access | $0 (already running) | ❌ Can't be the anchor store |
| **SeaweedFS 4.x** | Yes: retention, legal hold and versioning. Added in [#6969](https://github.com/seaweedfs/seaweedfs/commits/master/weed/s3api/s3api_object_retention.go) (2025-07-13) **[V]** | Yes in the API. The code rejects changing or shortening compliance retention **[V]** ([s3api_object_retention.go](https://github.com/seaweedfs/seaweedfs/blob/master/weed/s3api/s3api_object_retention.go)) | Our own operators, through the filer or volume servers and disks **[U, inferred: self-hosted]** | $0 plus ops work | ⚠ Real API, wrong trust domain |
| **MinIO community edition** | Yes in the code | Yes | Same as SeaweedFS | $0 | ❌ The repository is archived and read-only (pushed 2026-04-24) **[V]** ([GitHub API: `archived: true`](https://github.com/minio/minio)). Binaries stopped and it went into maintenance mode in late 2025 **[U, secondary]** ([InfoQ](https://www.infoq.com/news/2025/12/minio-s3-api-alternatives)) |
| **Ceph RGW** | Yes | Yes **[V]** ([Red Hat Ceph 9 Object Gateway guide](https://docs.redhat.com/en/documentation/red_hat_ceph_storage/9/html/object_gateway_guide/the-ceph-object-gateway)) | Our own operators. There were past bugs that let COMPLIANCE be changed to GOVERNANCE ([RHBZ 1989752](https://bugzilla.redhat.com/show_bug.cgi?id=1989752), closed) **[V]** | High ops cost | ❌ Too heavy for one small log |
| **AWS S3** | Yes | Yes. "Can't be overwritten or deleted by any user, including the root user." The only escape is "to delete the associated AWS account" **[V]** ([AWS docs](https://docs.aws.amazon.com/AmazonS3/latest/userguide/object-lock.html)) | Closing the whole AWS account | $0.023/GB-month and $0.005 per 1,000 PUTs (us-east-1) **[V]** ([AWS price list API](https://pricing.us-east-1.amazonaws.com/offers/v1.0/aws/AmazonS3/current/us-east-1/index.json), published 2026-12-14). That's about **$0.05 a year** | ✅ **Pick.** It's also assessed by Cohasset for SEC 17a-4 **[V]** (same AWS page) |
| **Backblaze B2** | Yes | Yes. Compliance settings "cannot be removed by any user", but can be extended **[V]** ([B2 Object Lock](https://www.backblaze.com/docs/cloud-storage-object-lock)) | Closing the B2 account. The docs give this as the fix for a mistaken lock **[V]** | $6.95/TB-month, first 10 GB free, Class A calls free **[V]** ([pricing](https://www.backblaze.com/cloud-storage/pricing)). That's **$0** | ✅ Good fallback |
| **Wasabi** | Yes | It has a bucket-level "Compliance" setting and object-level Object Lock | Wasabi Support: "cannot be unlocked without the intervention of Wasabi Customer Support" **[V]** ([Wasabi docs](https://docs.wasabi.com/docs/immutability-compliance-and-object-locking)) | $7.99/TB-month, but you're billed for at least 1 TB, and objects are charged for at least 90 days **[V]** ([pricing](https://wasabi.com/pricing)). That's about **$96 a year** | ⚠ Vendor can unlock, and the minimum charge is high |
| **Cloudflare R2 bucket locks** | Its own API, not S3 `PutObjectLockConfiguration` **[V]** | The docs say nothing about compliance-style protection | Lock rules can be removed through the dashboard, Wrangler or the API **[V]** ([R2 bucket locks](https://developers.cloudflare.com/r2/buckets/bucket-locks/)) | $0.015/GB-month, or $0.0185 for new subscriptions from 2027-01-01. The 10 GB free tier covers us **[V]** ([pricing](https://developers.cloudflare.com/r2/pricing/)) | ❌ Not WORM against the account owner |

## Alternatives to Object Lock for anchoring the chain head

| Method | What it proves | Cost and limits | Retention for 7 years | Fit |
|---|---|---|---|---|
| **RFC 3161 TSA** (freeTSA, DigiCert, Sectigo, IdenTrust) | That a hash existed at time T, signed by a third party. It does **not** stop deletion: if we lose the token, the proof is gone. | freeTSA is free, with no stated limits and no SLA. Its new P-384 certificate is valid to 2040 **[V]** ([freeTSA](https://www.freetsa.org/index_en.php)). DigiCert publishes `http://timestamp.digicert.com` **[V]** ([DigiCert KB](https://knowledge.digicert.com/general-information/rfc3161-compliant-time-stamp-authority-server)), but its terms of use weren't found **[U]**. Sectigo runs `timestamp.sectigo.com` **[V]** ([Sectigo](https://sectigo.com/resource-library/time-stamping-server)). The "15 s between requests" limit comes only from a third-party gist **[U]**. | The token is a small blob we keep ourselves | ✅ Add it to every anchor and evidence pack. Use two TSAs. |
| **Sigstore Rekor v2** | Public, append-only inclusion of an entry | Free public instance with a 99.5% SLO **[V]**. Accepts only `hashedrekord` and `dsse` entries, so each entry must be signed **[V]**. The instance is replaced yearly, and the docs warn against hardcoding the URL **[V]** ([rekor-tiles README](https://github.com/sigstore/rekor-tiles)) | Yearly shard turn-down makes 7-year verification uncertain **[U]** | ⚠ Built for supply-chain metadata. Skip for the pilot. |
| **OpenTimestamps** | The hash is committed to Bitcoin. Anyone can verify it, with no trusted third party. | Free calendars, with no API key **[V]** ([opentimestamps.org](https://opentimestamps.org/)). "It takes a few hours" to confirm, and you then run `ots upgrade` **[V]** ([client README](https://github.com/opentimestamps/opentimestamps-client)) | Permanent, as long as Bitcoin lasts | ⚠ Optional daily extra. The proof is strong but harder to explain to a judge. |
| **AWS QLDB** | A managed ledger with digests | **Ended 2025-07-31** **[V]** ([AWS QLDB release history](https://docs.aws.amazon.com/qldb/latest/developerguide/document-history.html)). AWS points users to Aurora PostgreSQL. | n/a | ❌ Retired |
| **Postgres only** (pgaudit plus a hash chain) | pgaudit logs statements to the server log. It's "best-effort and not transactional", and superusers "cannot be reliably audited" **[V]** ([pgaudit README](https://github.com/pgaudit/pgaudit)). A hash chain alone only catches careless edits, because whoever can write the table can rewrite the whole chain (11 §7.6 says the same). | Supports PG 18 (v18.x) **[V]** | n/a | ⚠ Useful for ops forensics, but not tamper evidence |

## Legal relevance

- **SEC 17a-4** applies to broker-dealers, not to us. It's still the best-known bar for record integrity. Since 2023 it accepts either WORM storage or an "audit-trail alternative" that can recreate originals after changes **[V]** ([SEC FAQ](https://www.sec.gov/tm/faq-rule-amendments-broker-dealer-security-based-swap), [Release 34-96034](https://www.sec.gov/rules/final/2022/34-96034.pdf)). Our design matches it in spirit: the hash chain is the audit trail and the Object Lock anchor is the WORM part. AWS Object Lock's Cohasset assessment is a useful line in sales material **[V]**.
- **Federal Rules of Evidence 902(13) and 902(14)** let electronic records and copies self-authenticate if a qualified person certifies them. The committee note says copies are "ordinarily authenticated by 'hash value'" **[V]** ([FRE 902, Cornell LII](https://www.law.cornell.edu/rules/fre/rule_902)). The evidence pack's hash manifest plus an external timestamp is what that certification would rely on. Whether a court needs more than that is a question for counsel **[U]**.

## Recommendation for the pilot

This is the smallest design that makes the log tamper-evident with FastAPI, Postgres 18 and Garage.

### 1. Chain (Postgres, as in 09 §3.5, with one change)

- Keep the per-org chain, the advisory lock, and the triggers that block UPDATE, DELETE and TRUNCATE.
- **Change:** hash the content first, then chain the digest.
  - `content_sha256 = sha256(canonical row bytes)`
  - `row_hash = sha256(prev_hash || content_sha256)`
  - Store `content_sha256` as its own column.
  - Why: an evidence pack can then prove its events link to an anchored head while showing only the digests of other reports' rows. Under 09's current formula, you'd need every other row's full JSON to recheck the links.
- Store the exact canonical bytes that were hashed, or use [RFC 8785 JCS](https://www.rfc-editor.org/rfc/rfc8785) in the app. That way an outside verifier doesn't have to reproduce Postgres's `jsonb::text` output **[U: jsonb text form is stable within PG, but it isn't a published canonical format]**.

### 2. Anchor job (`audit_anchor`, maint worker, **hourly**)

- Hourly limits an undetected rewrite to one hour, and matches 11 SR-26. Nightly (09) leaves a 24-hour window for almost no saving.
- Write one statement for all orgs:
  ```json
  {"v":1,"at":"2026-12-14T21:00:00Z","prev_anchor_sha256":"…",
   "heads":[{"org":"<uuid>","seq":1234,"row_hash":"<hex>"}]}
  ```
  It holds no personal data, only UUIDs and hashes. That keeps a 7-year compliance lock compatible with deletion requests (idea 29).
- Sign it with an Ed25519 key that the API can't read. KMS isn't in `deploy/`. For the pilot, use a key file mounted only into the maint worker **[decide]**.
- Get an RFC 3161 token for `sha256(statement)` from **two** TSAs, freeTSA and DigiCert. Store both tokens.
- PUT `anchors/YYYY/MM/DD/HH.json` (statement, signature and tokens) to the **AWS S3 bucket in a separate account**:
  - Object Lock in compliance mode, with default retention of `audit_years + 1` = 8 years.
  - The IAM user can only `s3:PutObject`, with no delete and no retention changes.
  - The root account has MFA and sits with a different person from the Postgres admin.
- Fallback: Backblaze B2 in compliance mode costs $0 at this size.
- Also insert the anchor into a Postgres table `app.audit_anchor` with the statement, its sha256, the S3 version id and the tokens, so it's quick to read.
- Optional: once a day, run `ots stamp` on the daily root.

### 3. Verifier (nightly, as in 11 §7.6)

- Recompute every org's chain.
- Compare it with anchors read **from the bucket**, not from `app.audit_anchor`.
- Check that `prev_anchor_sha256` links each anchor to the previous one, and that the TSA tokens are valid.
- Any mismatch is a SEV-1.
- Monthly test T19 tampers with a restored copy and tries to delete an anchor; both must fail.

### 4. What it costs

- AWS: about 8,760 PUTs and 35 MB a year, which is **about $0.05 a year** at the verified prices. Plus one extra AWS account to run.
- TSAs: $0.
- Engineering: about one ticket for the job and the verifier.

### 5. Tie-in with idea 25 (evidence pack)

The signed zip for a Report adds:

1. `manifest.json`: the sha256 of every file (audio, transcript, Revisions, trail, photos), plus the signed receipt.
2. `audit/`:
   - the Report's audit rows, with their canonical bytes;
   - the `(seq, content_sha256, prev_hash, row_hash)` of every row between them and the anchored head, so the links can be checked without exposing other reports;
   - the anchor object and its S3 version id.
3. At export time:
   - take the current head;
   - get an RFC 3161 token for `sha256(manifest.json)` and the head right away;
   - sign the manifest.

   The next hourly anchor then covers this head in WORM.
4. A small `verify.py` that runs offline: it rehashes the files, checks the chain segment and the signatures, and checks the TSA tokens. A US court or insurer gets FRE 902(14)-style hash evidence plus third-party time evidence.

Every pack and every signed receipt also gives the customer a copy of an anchored head. Rewriting history would then contradict files we no longer control. That's a second line of defence that costs nothing.

### Not covered by this design

- Events that are never written, because code is bypassed. That needs code review and tests.
- Loss of the whole database. That's handled by backups (11 §7.5).
- An attacker who controls both the Postgres host and the separate AWS root account.
