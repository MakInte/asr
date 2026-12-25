# Rscribe security pack

For a utility's security, compliance and procurement reviewers (Rscribe T8.17, OPS-SEC-1, SRV-SEC-8). It
describes the product as built on branch `android-app`, as of 2026-12-23. Every claim points at code, a
test or a measured result in this repository. Anything not built yet is marked as such.

| Document | What it answers |
|---|---|
| [control-mapping.md](control-mapping.md) | How Rscribe meets NIST SP 800-53 Rev. 5 (moderate baseline, the controls a product can carry), IEC 62443-4-2 component requirements and NERC CIP-011-3, and what stays with the utility |
| [threat-model.md](threat-model.md) | What is protected, from whom, the trust boundaries, and the main threats with the controls and the risks left |
| [assessment-summary.md](assessment-summary.md) | The security testing done so far (internal adversarial reviews and automated checks), what they found and fixed, what is open, and the scope proposed for an independent penetration test |
| [egress.md](egress.md) | Proof that the appliance makes no outbound connections: the static check on every commit and the egress lab runs |

## The product in one paragraph

Rscribe has two parts. An Android app lets field workers ("scouters") report hazards by voice, with photos
and their track. An appliance runs at the utility: one server running Docker Compose, with Postgres and
PostGIS, an S3-compatible object store (SeaweedFS), Keycloak, the API and workers, Caddy for TLS, local AI
models (llama.cpp and Parakeet speech-to-text), monitoring, and backups to a second disk. Utilities in the
pilot accept only local hosting. The appliance makes no outbound connections by default. The two optional
public-data pulls (National Weather Service alerts, Census and EIA files) are off unless an admin turns them
on, send no customer data, and the features keep working from imported files when they are off.

## Evidence the reviewer can rerun

| Evidence | How | Where the last result is |
|---|---|---|
| No new outbound dependency in the code | `python3 tools/check-egress.py` (CI, every push) | CI; baseline `tools/egress-baseline.txt` |
| Nothing leaves the running appliance | `cd packages/birdseye && uv run birdseye-egress-lab [--ai-gguf F --ai-stt D]` | `evals/egress-lab/` |
| Tenant isolation in the database | `services/api/tests/test_rls.py` (catalog-driven: every tenant table has forced RLS) | CI |
| Audit chain integrity | `fieldvoice-admin audit-verify`; offline `tools/birdseye-verify.py audit` | `services/api/tests/test_audit.py`, `test_anchoring.py` |
| Backup and restore | `uv run birdseye-restore-drill` | `evals/backup-drill/` (RPO 45.6 s, RTO 27.4 s on synthetic data) |
| Release integrity | `birdseye preflight` (bundle still matches its signed manifest) | `packages/birdseye/tests/test_release.py` |
| SBOM per release | `birdseye-release build` writes CycloneDX 1.6 (`packages/birdseye/src/birdseye/sbom.py`) | in each release bundle |

## SBOM

Each appliance release bundle carries a CycloneDX 1.6 JSON SBOM made offline at build time (`sbom.py`):

- every Python package in the API image's runtime closure from `services/api/uv.lock`, with its locked
  SHA-256 and a `pkg:pypi` purl;
- every container image in the bundle by image id (`pkg:oci` purl with the digest);
- for a model artefact, each model directory with its SHA-256.

The bundle and its manifest are signed (ECDSA P-256, cosign `sign-blob` format, `sig.py`). The appliance
checks them against the release keys installed with it, with no transparency log, because Rekor is an
outside service. The Android app's dependencies are pinned by checksum in
`apps/android/gradle/verification-metadata.xml`. An APK SBOM and reproducible-build gate are T8.19 and not
built yet.

## Limits of this pack

- **No independent penetration test has been done.** [assessment-summary.md](assessment-summary.md) lists
  the internal reviews, which are not a substitute, and proposes the scope for one.
- No SOC 2 report. The plan is a Type II after the first paid pilot (SRV-SEC-8).
- The role table is provisional until the pilot utility confirms who may do what (`access.py`, D6).
- All test data is synthetic. No utility data has been on an appliance.
