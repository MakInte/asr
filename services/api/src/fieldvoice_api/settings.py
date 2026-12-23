"""Process settings (09 §7.4): `FV_` environment variables; secrets may come from /run/secrets files."""

from __future__ import annotations

from pathlib import Path
from typing import Literal

from pydantic_settings import BaseSettings, SettingsConfigDict

_SECRETS = "/run/secrets"


class Settings(BaseSettings):
    model_config = SettingsConfigDict(
        env_prefix="FV_", secrets_dir=_SECRETS if Path(_SECRETS).is_dir() else None, extra="ignore"
    )

    # Postgres as the runtime role fv_app (never an owner, never BYPASSRLS).
    database_url: str = "postgresql://fv_app@localhost:5432/fieldvoice"
    db_pool_max: int = 10
    # Refuse to start as a superuser, BYPASSRLS role or table owner (09 §7.4). Only tests turn it off.
    check_db_role: bool = True

    # OIDC (Keycloak). JWKS defaults to the issuer's Keycloak certs endpoint.
    oidc_issuer: str = "http://localhost:8080/auth/realms/fieldvoice"
    oidc_audience: str = "fieldvoice-api"
    oidc_jwks_url: str | None = None
    oidc_algorithms: list[str] = ["RS256", "ES256"]

    # DPoP at the API (RFC 9449, T5.2). `public_url` is the origin clients call (the DPoP `htu`); unset = the
    # URL this process sees. The nonce secret must be shared by every replica; unset = random per process.
    public_url: str | None = None
    dpop_iat_window_s: int = 60
    dpop_nonce_ttl_s: int = 300
    # Step-up (plan 5.5): approving break-glass, legal holds and retention rules need a sign-in this recent
    # (the token's auth_time); otherwise 401 insufficient_user_authentication (RFC 9470) asks for a new one.
    step_up_max_age_s: int = 300
    dpop_require_nonce: bool = True
    dpop_nonce_secret: str | None = None

    # Key attestation at enrolment (T5.3). Required: an enrolment without a valid attestation is refused
    # unless an admin override exists (`fieldvoice-admin allow-unattested`). `attestation_apps` is
    # `package:sha256-of-signing-cert[,…]`, set per environment. `allow_software` is for development only:
    # it accepts the emulator's software attestation. Challenges are keyed from `dpop_nonce_secret`.
    attestation_required: bool = True
    attestation_allow_software: bool = False
    attestation_apps: str = ""
    attestation_challenge_ttl_s: int = 86400
    # No outbound calls by default (plan §1 C): an imported copy of Google's status list, or none (off).
    attestation_status_file: str | None = None
    attestation_status_url: str | None = None   # opt-in fetch, for a deployment allowed to reach Google

    # Signed receipts (T5.4). Each org's receipt keys are derived from this secret (signing.py): it must be
    # shared by every replica and never change, or receipts stop verifying on the phones that pinned the keys.
    receipt_key_secret: str | None = None

    # Content encryption at rest (plan 3.4, sealed.py): each org's photo key is derived from this secret. It
    # must be shared by every replica and never change, or stored photos stop opening. Unset: photo uploads
    # are refused (503), so the phone keeps them and retries.
    content_key_secret: str | None = None
    max_photo_bytes: int = 15 * 1024 * 1024

    # Storm guests (plan 3.7): the local Keycloak's base URL (with /auth) and the confidential client whose
    # service account makes guest accounts. Unset: enrolment codes can be made but not redeemed (503).
    kc_admin_url: str | None = None
    kc_realm: str = "fieldvoice"
    kc_guest_client_id: str = "fieldvoice-guests"
    kc_guest_client_secret: str | None = None

    # Hardened mode (T5.8): the unwrap service (a KMS stand-in) that opens Session keys wrapped to the orgs'
    # upload keys. Unset: encrypted chunks are refused (503), so the phone keeps them and retries.
    unwrap_url: str | None = None
    unwrap_token: str | None = None

    # OpenTelemetry (T5.18, 09 §8): the collector's OTLP/HTTP root, e.g. http://otel:4318. Unset: the API's
    # instruments are no-ops and the phone's metric batches are accepted and dropped.
    otel_endpoint: str | None = None
    otel_export_interval_ms: int = 10_000

    # Audit anchors (audit.py, `fieldvoice-admin audit-anchor`): with a number of days, each anchor is written
    # to the evidence bucket with S3 Object Lock in compliance mode for that long.
    audit_lock_days: int | None = None
    # The local time-stamp authority (plan 5.4, tsa.py): a P-256 key and its TSA certificate, made with
    # `fieldvoice-admin tsa-init DIR`. Unset: audit checkpoints are made without a time-stamp token.
    tsa_key_file: str | None = None
    tsa_cert_file: str | None = None
    # Daily anchor files by mail (anchoring.py): the utility's own SMTP relay, never an outside service.
    # Unset: the files are kept in the evidence bucket and downloaded from GET /audit/anchors/{day}.
    smtp_host: str | None = None
    smtp_port: int = 25
    smtp_from: str = "birdseye@localhost"
    anchor_mail_to: str | None = None           # the records officer; comma-separated for several
    # SIEM push: `tcp://host:port` or `udp://host:port` of a syslog collector on the utility's network, sent
    # RFC 5424 every minute. Unset: SIEMs pull GET /audit/events instead.
    siem_syslog: str | None = None
    siem_hostname: str | None = None            # HOSTNAME in the syslog header; default this machine's name

    # Object store. `s3` is SeaweedFS in Compose; `file` is a local directory for development. Uploads go to
    # `s3_bucket`; audit anchors and evidence to `s3_evidence_bucket` (versioning + Object Lock, store.py).
    store: Literal["s3", "file"] = "s3"
    s3_endpoint: str | None = None
    s3_region: str = "us-east-1"
    s3_bucket: str = "fv-audio"
    s3_evidence_bucket: str = "fv-evidence"
    s3_access_key_id: str | None = None
    s3_secret_access_key: str | None = None
    file_store_root: str = "./.objects"

    # Limits
    max_chunk_bytes: int = 8 * 1024 * 1024        # openapi putChunk
    max_ndjson_bytes: int = 5 * 1024 * 1024       # 11 §4.2
    urgent_hints_per_device_per_hour: int = 10    # 12 R7, 11 §4.6; also per user, across their devices
    # Before its manifest names them, a session takes chunk and event part numbers up to this (512 chunks
    # of 30 s is over 4 hours); after it, exactly the manifest's. Bounds what one session can store.
    max_parts_before_manifest: int = 512
    # Sessions one user may open per day and leave unfinalized: past it, opens are 429 until some finish.
    max_open_sessions_per_user_per_day: int = 100

    # Stub report endpoint (plan 13 P7, T4.1): GET /result serves canned review-bundle fixtures. Development
    # only; off unless set (Compose turns it on). `X-Stub-Fixture: <name>` picks one, else round robin.
    stub_reports: bool = False
    stub_fixtures_dir: str | None = None          # default: schemas/fixtures/review-bundle found upwards
    # Comma-separated fixture names the round robin cycles through; empty = all (T4.7's scripted run sets one).
    stub_rotation: str = ""

    @property
    def stub_rotation_names(self) -> list[str]:
        return [n.strip() for n in self.stub_rotation.split(",") if n.strip()]

    # Event streams (plan 0.4, events.py): the poll that wakes streams, the heartbeat comment, how long one
    # stream may last at most (it also ends when the caller's token expires). Events are kept 7 days for
    # `Last-Event-ID` replay (events.KEEP_DAYS); a client away longer gets `reset` and does a full fetch.
    events_poll_s: float = 1.0
    events_heartbeat_s: float = 30.0
    events_max_stream_s: int = 3600
    import_max_bytes: int = 200 * 1024 * 1024   # one uploaded utility export (plan 1.3)
    datapack_keys_file: str | None = None        # JWKS of the vendor keys that sign data packs (plan 1.5)
    # The offline licence (plan 6.6, licence.py): the installed licence file, the JWKS of the vendor's Ed25519
    # keys that sign licences (from the release bundle) and this appliance's id (`birdseye install` sets it).
    # A missing or expired licence shows a banner; it never locks anything.
    licence_file: str | None = None
    licence_keys_file: str | None = None
    install_id: str | None = None
    # The offline basemap (plan 4.1): a PMTiles file on local disk (e.g. a Protomaps extract of the service
    # territory, made beforehand), served with Range requests at GET /basemap.pmtiles. Never a URL.
    basemap_path: str | None = None
    basemap_attribution: str = "© OpenStreetMap contributors"
    # Aerial imagery (Rscribe T7.31, imagery.py): dated raster PMTiles layers that `birdseye imagery` builds,
    # one directory each (img-…/imagery.pmtiles + meta.json). Read-only here; never a URL.
    imagery_dir: str | None = None

    # The speech pipeline (plan phase 2, pipeline/). Off until the appliance has its models: a finished
    # session then waits `queued` (or gets a stub result in development). Weights come from local paths only.
    pipeline: bool = False
    stt_model_dir: str | None = None     # a sherpa-onnx transducer: Parakeet TDT 0.6B v2 on the appliance
    stt_mode: str = "offline"            # "online" for a streaming Zipformer (tests, small boxes)
    stt_threads: int = 4
    stt_provider: str = "cpu"            # "cuda" on the GPU appliance
    stt_hotwords_score: float = 2.0
    # The extraction model: an OpenAI-compatible base URL on the appliance's own network, llama.cpp's
    # llama-server (http://ai:8080/v1 in Compose; http://host.docker.internal:PORT/v1 for the native one on a
    # Mac, T7.3). Unset: the rule extractor alone.
    llm_url: str | None = None
    llm_model: str = "qwen3-vl-30b-a3b-q4_k_m"
    llm_timeout_s: float = 60.0
    # The embedding model (Rscribe T7.25): a second llama-server with --embedding (http://embed:8080/v1 in
    # Compose). Unset: nothing is embedded, and linking and retrieval go without similarity.
    embed_url: str | None = None
    embed_model: str = "qwen3-embedding-0.6b"
    embed_timeout_s: float = 20.0

    # Road routing (Rscribe T7.18): the appliance's OSRM, e.g. http://routing:5000 in Compose. Unset, down or
    # without data: drive times are straight-line distance × 1.4 at routing_fallback_kmh, marked approximate.
    routing_url: str | None = None
    routing_timeout_s: float = 3.0
    routing_max_snap_m: float = 1000.0     # a point further than this from a road is off the graph
    routing_fallback_kmh: float = 40.0

    # Pushes to phones (T4.2): always the content-free `{"t": "sync"}`. `log` only logs that one would be sent
    # (no FCM sender until there is a Firebase project); `none` drops them.
    push_sender: Literal["log", "none"] = "log"

    @property
    def jwks_url(self) -> str:
        return self.oidc_jwks_url or self.oidc_issuer.rstrip("/") + "/protocol/openid-connect/certs"
