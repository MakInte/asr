# Development server (plan 13 T2.4, P9)

Docker Compose on the Mac, reached by the phone through an HTTPS tunnel. Services: Postgres 18 + PostGIS 3.7 (`db`), SeaweedFS 4.56 S3 (`s3`), Keycloak 26.8 with the dev realm (`idp`), the api (`api`, plus a one-shot `migrate`), and Caddy on `127.0.0.1:8088` routing `/api/*` and only the `fieldvoice` realm of `/auth/*` (`/auth/realms/fieldvoice/*`, `/auth/resources/*`): the Keycloak admin console and the master realm are not reachable through Caddy or the tunnel; use `kcadm.sh` inside the `idp` container (below).

```sh
deploy/gen-env.sh                 # once: deploy/.env with random secrets (gitignored)
# edit FV_PUBLIC_URL in deploy/.env to the tunnel's https origin (see below)
deploy/up.sh                      # compose up --build (migrate makes the buckets), waits for /healthz and Keycloak
deploy/tunnel.sh cloudflare       # or: deploy/tunnel.sh tailscale
docker compose -f deploy/docker-compose.yml down       # add -v to wipe the database and objects
```

The phone then uses `${FV_PUBLIC_URL}/api/v1` and the issuer `${FV_PUBLIC_URL}/auth/realms/fieldvoice`. Dev users `worker` and `supervisor` (password `FV_DEV_PASSWORD`) are members of the Keycloak organization `dev-org`, which `migrate` seeds as the api's org. Behind the tunnel set `FV_PUBLIC_SCHEME=https` (the scheme of `FV_PUBLIC_URL`): Caddy passes it to Keycloak as `X-Forwarded-Proto`, so Keycloak marks its cookies Secure and enforces `sslRequired`, and it keeps the client address the tunnel reports.

A token for curl comes from the password-grant client `fieldvoice-dev-cli`, which the realm imports **off**: a password grant skips PKCE, DPoP and the login form. Turn it on only while the stack is local (`dev-cli.sh` refuses when `FV_PUBLIC_URL` is https), and off again after:

```sh
deploy/dev-cli.sh on
curl -s -X POST "$FV_PUBLIC_URL/auth/realms/fieldvoice/protocol/openid-connect/token" \
  -d grant_type=password -d client_id=fieldvoice-dev-cli -d username=worker \
  --data-urlencode "password=$FV_DEV_PASSWORD" -d 'scope=openid read organization'   # or: scope=upload organization
deploy/dev-cli.sh off
```

That token is a plain bearer token, which the api refuses while the dev org requires DPoP (below); run `fieldvoice-admin require-dpop dev-org off` in the `api` container to use it with curl.

The phone (T2.5) signs in with the public PKCE client `fieldvoice-android` (redirect `fieldvoice://oauth2redirect`) and holds two grants: `openid read organization` (online session: idle 7 d, max 30 d) and `upload organization offline_access` (offline session: idle 30 d, max 90 d). For an emulator against a local stack, set `FV_PUBLIC_URL=http://localhost:8088` and run `adb reverse tcp:8088 tcp:8088` (the debug build's default `fv_public_url`).

`fieldvoice-android` requires DPoP-bound tokens (T5.1): every token request carries a proof signed by the phone's device key, and Keycloak binds both grants to that key (`cnf.jkt`). `uv run python ../../deploy/dpop-spike.py` (from `services/api`, with `deploy/dev-cli.sh on`) checks Keycloak's binding rules with the dev CLI client. The realm is imported only when Keycloak first starts, so a stack created before T5.1 needs the setting applied by hand:

```sh
KC=/opt/keycloak/bin/kcadm.sh; docker exec fieldvoice-idp-1 $KC config credentials --server http://localhost:8080/auth --realm master --user admin --password "$KC_ADMIN_PASSWORD"
ID=$(docker exec fieldvoice-idp-1 $KC get clients -r fieldvoice -q clientId=fieldvoice-android --fields id --format csv --noquotes)
docker exec fieldvoice-idp-1 $KC update clients/$ID -r fieldvoice -s 'attributes."dpop.bound.access.tokens"=true'
```

Fingerprint sign-in (T6.8) is a Keycloak passkey, not a credential kept on the phone. The realm turns on passkeys in the WebAuthn passwordless policy (resident key and user verification required, relying party name `Rscribe`, RP id = the host the phone reaches). After a sign-in the app offers to set one up: it opens the browser once more with `kc_action=webauthn-register-passwordless` on the session it just made, and Keycloak's own page registers the passkey. From then on, when the read grant runs out (idle 7 d, max 30 d), Keycloak's sign-in page offers "Sign in with passkey" and Android asks for the fingerprint or screen lock instead of the password. WebAuthn needs a secure origin: the HTTPS name the phone uses, with a certificate Android trusts (for an appliance on an internal CA, the CA must be installed on the phones, e.g. through MDM; a pinned self-signed certificate is not enough for the browser), or `http://localhost` for the emulator. The passkey itself is held by the phone's credential provider (Google Password Manager, Samsung Pass, or another the device allows), which may sync it to that vendor's cloud; a managed phone with no such provider can't create one, and the person keeps using the password. A stack created before T6.8 needs the policy applied by hand (after `config credentials` as above):

```sh
docker exec fieldvoice-idp-1 $KC update realms/fieldvoice -s webAuthnPolicyPasswordlessRpEntityName=Rscribe \
  -s webAuthnPolicyPasswordlessResidentKey=required -s webAuthnPolicyPasswordlessUserVerificationRequirement=required \
  -s webAuthnPolicyPasswordlessPasskeysEnabled=true
```

A passkey is only an extra on top of the password, never the only way in (T8.8). Nothing in the realm requires one, and the password form stays on the sign-in page. Phones with no Google account still work. Such a phone can hold a passkey only if another passkey manager is set up: Samsung Pass, or on Android 14 and later any manager the device allows (MDM can set one up). Without one, the person keeps the password and unlocks the app with the fingerprint (the app lock).

Passwords and lockout (T8.17): the realm sets a password policy of at least 12 characters (at most 128), not the user name or e-mail, and not one of the last three, and makes brute-force lockout explicit: after 10 failures within 12 hours, sign-in waits 60 s, then longer with each failure, up to 15 minutes; never a permanent lockout, which would let anyone lock a crew out in a storm. Existing passwords keep working until they are changed. A stack created before T8.17 needs it applied by hand:

```sh
docker exec fieldvoice-idp-1 $KC update realms/fieldvoice \
  -s 'passwordPolicy=length(12) and maxLength(128) and notUsername and notEmail and passwordHistory(3)' \
  -s bruteForceProtected=true -s permanentLockout=false -s failureFactor=10 -s waitIncrementSeconds=60 \
  -s maxFailureWaitSeconds=900 -s maxDeltaTimeSeconds=43200
```

Sign-in events (T8.17): the realm keeps Keycloak's own record of sign-ins, failed sign-ins, sign-outs, password and passkey changes and lockouts, and of admin changes (without their request bodies), for one year (`eventsExpiration`), in Keycloak's database; an admin reads them in the Keycloak console under Events, or with `kcadm.sh get events -r fieldvoice`. They are not in the api's hash-chained audit log. For an older realm: `docker exec fieldvoice-idp-1 $KC update events/config -r fieldvoice -s eventsEnabled=true -s eventsExpiration=31536000 -s adminEventsEnabled=true` (then the event types as in the realm file).
- The app doesn't offer fingerprint sign-in on a phone that has neither Google Play services nor Android 14.
- When a setup comes back without a passkey, the app says why and offers "Keep using my password", which stops the asking on that phone.
- A FIDO2 security key also works as the passkey wherever the browser supports one, with no account at all.

Device-bound keys through policy (resident key not required) were not chosen. On Android they still go through Google Play services, and whether Play services keeps one with no Google account signed in is unconfirmed. It needs a test on a phone without a Google account.

The console (Rscribe plan T7.35 B1) signs in from a browser with the public PKCE client `fieldvoice-web` (redirect `/console/*` on whatever site the browser reached, scopes `openid read organization`, no upload and no offline access). Its tokens are DPoP-bound to a non-extractable WebCrypto P-256 key. A browser can't enrol as a device, so right after a fresh sign-in the console registers that key with `POST /api/v1/web-keys`. The API then accepts it like a device key, but only while the user is a supervisor, admin or auditor. Registering and revoking keys are audited. A stack created before T7.35 needs the client added by hand (after `config credentials` as above):

```sh
docker exec fieldvoice-idp-1 $KC create clients -r fieldvoice -s clientId=fieldvoice-web -s publicClient=true \
  -s standardFlowEnabled=true -s directAccessGrantsEnabled=false -s 'redirectUris=["/console/*"]' -s 'webOrigins=["+"]' \
  -s 'attributes={"pkce.code.challenge.method":"S256","post.logout.redirect.uris":"/console/*","dpop.bound.access.tokens":"true"}' \
  -s 'defaultClientScopes=["basic","fieldvoice-api-audience"]' -s 'optionalClientScopes=["read","organization"]'
```

The API checks those tokens' proofs too (T5.2): calls come as `Authorization: DPoP <at>` with a proof naming `FV_PUBLIC_URL` plus the path, the key must be the one the device enrolled, and every response carries the `DPoP-Nonce` for the next proof. `migrate` turns DPoP on for the dev org, so bearer tokens are refused there; `FV_DEV_ORG_DPOP=off` (or `fieldvoice-admin require-dpop dev-org off`) turns it off. Each proof's `jti` is recorded in Postgres (`app.dpop_jti`), so a replay is refused by any worker; `FV_DPOP_NONCE_SECRET` signs the nonces and must be the same for every api worker and replica. An `.env` from before T5.2 lacks it: `echo "FV_DPOP_NONCE_SECRET=$(openssl rand -hex 32)" >> deploy/.env`.

Enrolment checks the device key's attestation (T5.3). The phone fetches a challenge (`GET /api/v1/devices/attestation-challenge`, keyed from `FV_DPOP_NONCE_SECRET`) before it makes its key, and `POST /devices` verifies the chain: Google's roots (bundled in the api), Google's revocation list (from a copy an admin imports, see below), the challenge, the key, the security level, the boot state and `FV_ATTESTATION_APPS`. The dev stack's `.env` sets `FV_ATTESTATION_ALLOW_SOFTWARE=true` so the emulator's software attestation passes; never set it in production. Compose defaults it (and `FV_STUB_REPORTS`) to false, so an `.env` without them, including one from before this change, runs without either: add `FV_ATTESTATION_ALLOW_SOFTWARE=true` and `FV_STUB_REPORTS=true` to a dev `.env` that needs them. A refused enrolment answers 403 `attestation_failed` with the reason and the install id; `fieldvoice-admin allow-unattested dev-org <install_id> <reason>` (in the `api` container) lets that install enrol once, and the api logs it. An `.env` from before T5.3 lacks `FV_ATTESTATION_APPS`: add `fieldvoice.app.fieldcrew:<digest>,fieldvoice.capture.sdk.test:<digest>`, where the digest is the lower-case hex SHA-256 of the debug keystore Gradle signs with (`keytool -list -v -keystore ~/.config/.android/debug.keystore -storepass android`, or `~/.android/debug.keystore`). A `wrong_app` refusal names the package and digest the phone attested.

**Revocation list, offline.** The appliance makes no outbound connections, so the api never fetches Google's attestation status list itself. Download `https://android.googleapis.com/attestation/status` on a machine that may reach the internet (no account needed; `curl -R` keeps the download time), or take it from the utility's own mirror. Copy the JSON onto the appliance and run `birdseye attestation import FILE [--date YYYY-MM-DD]` (T8.12).
- **The import:** it checks the file is Google's list (hex serials, REVOKED or SUSPENDED, never empty) and installs it as `/etc/birdseye/attestation-status.json` with a record of when it was listed. It refuses a list older than the installed one.
- **Pickup:** the api picks the new list up at its next enrolment, with no restart.
- **Age:** the list's age is its download date, not when the api last read it. `birdseye preflight` warns past 30 days.
- **An old list:** the api still uses it, since revocations are rarely withdrawn, and each enrolment verdict records the list's age and marks it `stale`.
- **No import yet:** revocation checking is off, the api logs it, and each verdict says `"source": "off"`.
- **The dev stack:** `FV_ATTESTATION_STATUS_FILE` can still point anywhere. `FV_ATTESTATION_STATUS_URL` makes the api fetch the list itself, for a deployment that is allowed to reach Google. `tools/check-egress.py` (CI) fails on any new outbound host in the deploy config or server code.

Finalize is signed both ways (T5.4). The phone sends `manifest_jws`, its device key's signature over the manifest's RFC 8785 (JCS) bytes, and the api refuses a manifest the session's device didn't sign (422 `manifest_signature_invalid`). The api signs each finalize receipt with the org's receipt key, derived from `FV_RECEIPT_KEY_SECRET`; the phone pins that key at enrolment and accepts no receipt signed by another. Never change the secret: every pinned phone would reject the receipts (the api refuses to sign with a key that no longer matches the stored kid). To rotate, run `fieldvoice-admin rotate-receipt-key dev-org` in the `api` container: the new key is endorsed by the old one, and phones follow the endorsement. An `.env` from before T5.4 lacks the secret: add `FV_RECEIPT_KEY_SECRET=$(openssl rand -hex 32)`.

Hardened mode (T5.7, T5.8) is off until the org has an upload key. Make one in the unwrap service, the KMS stand-in that alone holds upload private keys (volume `unwrap-keys`, mode 0600), and register its public half:

```sh
made=$(docker compose exec -T unwrap fieldvoice-unwrap keygen)
docker compose exec -T api fieldvoice-admin add-upload-key dev-org "$made"
```

Each later enrolment or check-in returns the newest key signed by the org's receipt key, and an API 35+ phone then seals each new Session's data key to its own `K_read` and to that key (the manifest's `enc`). Its chunks upload as FVE1 ciphertext; at completion the API sends the wrapped key to the unwrap service (`FV_UNWRAP_URL`, bearer `FV_UNWRAP_TOKEN`), decrypts every chunk, checks it against the manifest's plaintext digests, and only then signs the receipt. If the unwrap service is down, finalize answers 503 and the phone retries. `fieldvoice-admin create-upload-key SLUG PEM_OUT` still exists for tests and one-off keys; its PEM is of no use to the API unless it is placed in the unwrap volume as `<kid>.pem`. An existing `deploy/.env` needs `FV_UNWRAP_TOKEN=$(openssl rand -hex 32)` appended.

`db` is `fieldvoice/db`, built from `db.Dockerfile`: `postgis/postgis:18-3.7` (pinned by digest) plus pgvector (Rscribe T7.25, for embeddings). `docker compose build db` makes it. `postgis/postgis` publishes amd64 images only, so on Apple silicon `db` runs emulated (`platform: linux/amd64`). An existing dev database also needs `CREATE EXTENSION IF NOT EXISTS vector` run once as `postgres` (`sql/bootstrap.sql` does it on a new volume); until then `migrate` stops at 0045 and says so.

Metrics (T5.18): the `otel` service is an OpenTelemetry collector (contrib 0.166.0, `otel-collector.yaml`). The api sends it its own histograms over OTLP (`FV_OTEL_ENDPOINT`): `fv_speech_end_to_report_seconds` (the phone's end of speech, computed from the manifest exactly as the phone does, to the report committed) and `fv_session_e2e_seconds` (finalize to report). Phones post their own metrics to the api (`POST /api/v1/telemetry/metrics`), which refuses anything outside `schemas/phone-metrics.schema.json` and passes the rest on: `fv_phone_speech_end_to_report_milliseconds`, `fv_phone_upload_queue_lag_milliseconds`, `fv_phone_shift_battery_used_percent`, `fv_phone_shift_duration_minutes`. The phone sends delta histograms; the collector's `deltatocumulative` turns them into running totals. Read them on loopback: `curl -s http://127.0.0.1:8889/metrics | grep '^fv_'` (`FV_METRICS_PORT`). The totals live in the collector's memory and start again at zero when it restarts.

Audit and integrity: the api keeps a hash-chained audit log per org (`app.audit_event`: enrolments, role changes, finalizes, cancels and discards, dropped chunks, seal conflicts and clock flags, report confirmations and revisions, admin commands), which nobody can update or delete through the database roles. In the `api` container: `fieldvoice-admin audit-verify dev-org` recomputes the chain and checks it against the anchors (exit 1 on a break); `fieldvoice-admin audit-anchor dev-org` copies the chain head to the evidence bucket `fv-evidence` (`audit-anchors/`), under S3 Object Lock in compliance mode for `FV_AUDIT_LOCK_DAYS` days when set: nobody, the S3 admin included, can then delete that anchor or shorten its lock until the date passes. Run the anchor on a schedule. `fieldvoice-admin integrity dev-org` prints, per device, the seal numbers of Sessions the phone sealed that never arrived, the ones the worker discarded, and Sessions whose clock looked wrong (`seal` in the manifest).

Object store (plan phase 0.1): SeaweedFS runs master, volume, filer and S3 API in one container on the internal network (volume `seaweed-data`), with its telemetry turned off (`-master.telemetry=false`; it reports to telemetry.seaweedfs.com by default). `migrate` runs `fieldvoice-admin init-store`, which creates `fv-audio` (uploads, unversioned, so a discarded recording is really deleted) and `fv-evidence` (versioning and Object Lock, for audit anchors) if they are missing. A stack created before this change has its objects in Garage's volumes, which nothing reads any more: `docker compose down` then `docker volume rm fieldvoice_garage-meta fieldvoice_garage-data` once nothing there is needed, and remove `GARAGE_*` from `.env`.

Job queue (plan phase 0.2): Procrastinate's tables live in schema `jobs`, with its NOTIFY triggers dropped (migration 0017); the `worker` service runs one polling worker per queue class (`safety`, `notify`, `ingest`, `geo`, `stt`, `extract`, `export`, `import`, `maint`). A database bootstrapped before this change lacks the schema, and `migrate` stops with the fix; as the superuser: `docker compose exec db psql -U postgres -d fieldvoice -c "CREATE SCHEMA jobs AUTHORIZATION fv_owner; ALTER ROLE fv_app SET search_path = app, public, jobs;"`.

Connection pooling (plan phase 0.3): the api and the workers reach Postgres through `pgbouncer` in transaction mode; `migrate` and `fieldvoice-admin` connect to `db` directly. Every tenant table forces row-level security for `fv_app`, and the tenant context is set with `SET LOCAL`, so it ends with each transaction and never follows a pooled server connection to another client (`tests/test_pgbouncer.py`).

## Environment (`deploy/.env`)

| Variable | Used by | Meaning |
|---|---|---|
| `FV_PUBLIC_URL` | idp, api | Public https origin, no trailing slash. **Must be stable**: Keycloak puts it in every token's `iss`, and the api checks `iss` = `$FV_PUBLIC_URL/auth/realms/fieldvoice`. `http://localhost:8088` for local-only use |
| `FV_PUBLIC_SCHEME` | caddy | The scheme of `FV_PUBLIC_URL`, told to Keycloak as `X-Forwarded-Proto`: `https` behind the tunnel, `http` (default) for local-only use |
| `FV_HTTP_PORT` | caddy | Loopback port Caddy listens on (default 8088) |
| `FV_METRICS_PORT` | otel | Loopback port of the collector's Prometheus page (default 8889) |
| `FV_SITE_ADDRESS` | caddy | Only on a VM where Caddy terminates TLS: its hostname. Default `:80` (TLS ends at the tunnel) |
| `FV_DB_SUPERUSER_PASSWORD` | db | Postgres superuser; used only by the init script |
| `FV_DB_MIGRATE_PASSWORD` | db, migrate | `fv_migrate`, which runs Alembic as `fv_owner` |
| `FV_DB_APP_PASSWORD` | db, api | `fv_app`: the api's runtime role. Not an owner, `NOBYPASSRLS`; the api refuses to start otherwise |
| `KC_DB_PASSWORD`, `KC_ADMIN_PASSWORD` | db, idp | Keycloak's own database role, and the bootstrap admin (`admin`) |
| `FV_DEV_PASSWORD` | idp | Password of the dev realm users (substituted into the realm import) |
| `FV_DEV_ORG_ALIAS` | migrate | Keycloak organization alias seeded as the api's org (default `dev-org`) |
| `FV_S3_ACCESS_KEY_ID`, `FV_S3_SECRET_ACCESS_KEY` | s3, api | The api's SeaweedFS S3 key (hex), written into SeaweedFS's S3 config each time `s3` starts |
| `FV_PGBOUNCER_POOL_SIZE` | pgbouncer | Server connections PgBouncer keeps to Postgres for `fv_app` (default 20); the api and workers may open many more client connections |
| `FV_S3_MEMORY_LIMIT` | s3 | SeaweedFS's Go heap limit (`GOMEMLIMIT`, default `512MiB`) |
| `CLOUDFLARE_TUNNEL_TOKEN` | tunnel | Named Cloudflare Tunnel token; its public hostname routes to `http://caddy:80` |

The api reads `FV_*` settings (`services/api/src/fieldvoice_api/settings.py`); Compose sets them from the table above. Others with defaults: `FV_URGENT_HINTS_PER_DEVICE_PER_HOUR` (10, 12 R7), `FV_MAX_CHUNK_BYTES` (8 MiB), `FV_MAX_NDJSON_BYTES` (5 MiB), `FV_STORE` (`s3` or `file` with `FV_FILE_STORE_ROOT`).

## Speech pipeline (profile `ai`)

On by default in the appliance (T7.5): finished sessions are queued for speech to text and wait there until a
worker with the models runs (stub results are for development only). With the models
copied from the install media into `FV_MODELS_DIR` (default `/srv/birdseye/models`):

    models/stt/sherpa-onnx-nemo-parakeet-tdt-0.6b-v2-int8/   encoder, decoder, joiner .onnx + tokens.txt
    models/llm/Qwen3-VL-30B-A3B-Instruct-Q4_K_M/Qwen3VL-30B-A3B-Instruct-Q4_K_M.gguf
    models/llm/Qwen3-VL-30B-A3B-Instruct-Q4_K_M/mmproj-Qwen3VL-30B-A3B-Instruct-F16.gguf   (vision, T7.28)
                                                              Qwen/Qwen3-VL-30B-A3B-Instruct-GGUF (Apache-2.0, ungated)
    models/embed/Qwen3-Embedding-0.6B-Q8_0/Qwen3-Embedding-0.6B-Q8_0.gguf
                                                              Qwen/Qwen3-Embedding-0.6B-GGUF (Apache-2.0, ungated)

The extraction model was chosen by the T7.4 bake-off (`evals/models/README.md`): 18.6 GB of weights and
about 21 GB resident with its context, so a GPU needs at least 32 GB (an L4's 24 GB is too small next to
Parakeet). On a smaller card set `FV_LLM_GGUF=Qwen3-8B-Q4_K_M/Qwen3-8B-Q4_K_M.gguf` and
`FV_LLM_MODEL=qwen3-8b-q4_k_m` (the earlier default; 8 points lower on all-fields-exact).

set `FV_GPU_METRICS=true` and start with `--profile ai` (`FV_PIPELINE` is on by default in the appliance). `stt-worker` runs the `stt` and `extract` queues
(sherpa-onnx in process); `ai` serves the GGUF file with llama.cpp's `llama-server` (CUDA image, pinned by
digest) on an internal-only network, with `--offline` and no web UI. Nothing is downloaded at runtime. Another
file: `FV_LLM_GGUF` (path under `models/llm/`) and `FV_LLM_MODEL` (the name it answers to). The same server
reads photos for the optional captions (Rscribe T7.28, the org setting `photo_captions`, off by default) through
the vision projector `FV_LLM_MMPROJ` (default: the `mmproj-…F16.gguf` above, about 1.1 GB more memory; set it
empty for a text-only model such as Qwen3-8B, and photos stay uncaptioned). `--image-max-tokens 1024` caps what
one photo costs. Without `ai`,
extraction uses the rules alone (`FV_LLM_URL` unset). Accuracy: `evals/extract/README.md` (CI gates on it)
and `evals/stt/README.md`.

`embed` (T7.25) is a second `llama-server` on the same image with `--embedding --pooling last`: it turns each
report's title and summary into a 1024-number vector (`app.text_embedding`, pgvector), which linking uses as a
small bonus for similar descriptions. About 0.7 GB of GPU memory. `FV_EMBED_URL` unset: reports get no vectors
and nothing else changes. After switching `FV_EMBED_MODEL`, run `fieldvoice-admin reembed` (one job per org;
`--prune` drops the old model's vectors). Measurements: `evals/embed/result.json` (`fieldvoice-embed-eval`).

On a Mac, give Docker Desktop's VM at least 8 GB and 4 CPUs (Settings → Resources). In a 4 GB VM the speech worker is
killed for memory under load and reports arrive minutes late (`evals/gpu-sizing/README.md`).

On a Mac, Docker has no GPU: `birdseye ai install` runs Homebrew's `llama-server` natively under launchd,
listening on 127.0.0.1 only (containers reach it as `host.docker.internal`; Caddy never routes to it), and
sets `COMPOSE_PROFILES=ai-mac` (the worker without the `ai` container) and `FV_LLM_URL`. When the models
artefact has `embed/…` it also runs the embedding model the same way (`com.birdseye.llama-embed`, port 18095,
`FV_EMBED_URL`). `birdseye preflight` then checks both answer and that each GGUF file matches the models
artefact's manifest.

## Photos, guides and storm guests (plan 3.4–3.7)

Photos and guide files are encrypted by the api before they reach SeaweedFS, with per-org keys derived from `FV_CONTENT_KEY_SECRET`. Never change it: stored files would no longer open. An `.env` from before plan 3.4 lacks it: add `FV_CONTENT_KEY_SECRET=$(openssl rand -hex 32)`.

Storm guest accounts (mutual aid, plan 3.7) are made in the local Keycloak by the confidential client `fieldvoice-guests`, whose secret is `FV_KC_GUESTS_SECRET` (the realm import reads it, and so does the api). Its service account has the realm-management roles `manage-users`, `view-users`, `query-users`, `view-realm` and `manage-realm`; Keycloak 26 needs `manage-realm` to add a user to an organization. Only the api holds the secret. Check on the first install that a test enrolment adds the guest to the org (Admin console → Organizations → Members). Without the secret, codes can be made but redeeming one answers 503. Accounts end after the code's `guest_hours`, capped by the org's `guest_access_hours`; the hourly `guest_expiry` job turns ended accounts off.

## Road routing (Rscribe T7.18)

`routing` is OSRM serving a road graph built from an OpenStreetMap extract. The api and worker reach it as
`http://routing:5000` on an internal network; it never reaches out, and nothing calls the public OSRM server.
Without a graph it waits, and drive times are straight-line distance × 1.4 at 40 km/h, marked approximate.

```sh
# a Geofabrik state extract: free, no account (fetch it yourself; the stack downloads nothing)
curl -fL -A curl -o ~/Downloads/delaware-latest.osm.pbf https://download.geofabrik.de/north-america/us/delaware-latest.osm.pbf
(cd packages/birdseye && uv run birdseye routing import ~/Downloads/delaware-latest.osm.pbf --data-dir ../../deploy/routing-data)
docker compose up -d --force-recreate routing
```

On the appliance it is `birdseye routing import FILE.osm.pbf` (data under /srv/birdseye/routing, routing
restarted for you) and `birdseye routing status`; preflight warns when the graph is missing, over 180 days
old, or not answering. Memory: osrm-extract peaks at about 9× the extract (Colorado's 373 MB took 3.2 GB
and 130 s on 2 vCPUs); Docker Desktop's default 4 GB VM can't build a state that size with the stack running.

## Phone app updates (Rscribe T8.11)

The api serves one phone build from `FV_APP_RELEASE_DIR` (`./app-data` here, read-only). The app asks for it at
most every 12 h, downloads it with resume and checks its size and sha256. It installs only after the shift ends,
and only with Android's own prompt. Android refuses a build signed by a key other than the installed app's.

```sh
# sign CI's unsigned release with the utility's key first (apps/android/README.md), then:
(cd packages/birdseye && uv run birdseye app import ~/Downloads/app-fieldcrew-release.apk --data-dir ../../deploy/app-data)
(cd packages/birdseye && uv run birdseye app status --data-dir ../../deploy/app-data)
```

`app import` refuses an unsigned APK. On the appliance it is `sudo birdseye app import FILE.apk`, with
`app status` and `app remove`.

## Tunnel

Quick tunnels (`trycloudflare.com`) change hostname every run, which breaks the token issuer, so `tunnel.sh` supports only a **named Cloudflare Tunnel** (runs `cloudflared` as the Compose `tunnel` profile) or **Tailscale Funnel** (`https://<machine>.<tailnet>.ts.net`, runs on the Mac). Set `FV_PUBLIC_URL` first, then `up.sh`, then `tunnel.sh`.

## Tests

`cd services/api && uv run pytest -q`. DB tests use `FV_TEST_PG_URL` (a superuser URL, as in CI) or build `db.Dockerfile` (once per change to it) and start a throwaway container of it with the Docker CLI; without either they skip with the reason.
