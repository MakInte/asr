"""Fixtures: a real Postgres 18 + PostGIS + pgvector, bootstrapped and migrated exactly as in Compose.

The database comes from `FV_TEST_PG_URL` (a superuser URL; its server needs pgvector) or, if unset, a
throwaway container of the deploy image (deploy/db.Dockerfile, built on first use) started with the Docker
CLI. Without either, DB tests skip with the reason; the pure unit tests still run.
"""

from __future__ import annotations

import base64
import copy
import hashlib
import json
import os
import secrets
import shutil
import subprocess
import time
import uuid
from collections.abc import Mapping
from pathlib import Path
from urllib.parse import urlsplit, urlunsplit

import jwt
import psycopg
import pytest
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec, rsa
from cryptography.hazmat.primitives.asymmetric.utils import decode_dss_signature
from fastapi.testclient import TestClient

from fieldvoice_api import admin
from fieldvoice_api.auth import StaticKeySource
from fieldvoice_api.digest import jcs
from fieldvoice_api.dpop import ath, b64u, jwk_thumbprint
from fieldvoice_api.main import create_app
from fieldvoice_api.settings import Settings
from fieldvoice_api.signing import MANIFEST_TYP, PHOTO_TYP, RECEIPT_TYP, public_key_of, sign_jws, verify_jws
from fieldvoice_api.store import MemoryStore, S3Store, ensure_buckets, s3_client

ROOT = Path(__file__).resolve().parents[1]
SCHEMAS = ROOT.parents[1] / "schemas"
EXAMPLE = next((SCHEMAS / "examples").glob("session-*"))
DB_DOCKERFILE = ROOT.parents[1] / "deploy" / "db.Dockerfile"  # PostGIS + pgvector (T7.25); amd64 only, emulated on Apple silicon
SEAWEED_IMAGE = "chrislusf/seaweedfs:4.56"  # the version deploy/docker-compose.yml runs
PGBOUNCER_IMAGE = "edoburu/pgbouncer:v1.26.1-p0"  # likewise
S3_KEY, S3_SECRET = "fvtestkey", "fv-test-secret-key"
ISSUER = "https://idp.test/auth/realms/fieldvoice"
AUDIENCE = "fieldvoice-api"
APP_PW, MIG_PW = "app-test-pw", "mig-test-pw"
URGENT_LIMIT = 2
NONCE_SECRET = "test-dpop-nonce-secret"  # shared, as every worker and replica must share it
RECEIPT_SECRET = "test-receipt-key-secret"

# ---- database --------------------------------------------------------------------------------


def _with_user(url: str, user: str, password: str) -> str:
    parts = urlsplit(url)
    host = parts.hostname + (f":{parts.port}" if parts.port else "")
    return urlunsplit((parts.scheme, f"{user}:{password}@{host}", parts.path, "", ""))


def _docker_ok() -> str | None:
    if not shutil.which("docker"):
        return "docker CLI not found"
    try:
        subprocess.run(["docker", "info"], capture_output=True, check=True, timeout=20)
    except (subprocess.CalledProcessError, subprocess.TimeoutExpired):
        return "docker daemon not reachable"
    return None


def db_image() -> str:
    """The deploy DB image, built once per Dockerfile content: the tag carries the file's hash, so an edit to
    deploy/db.Dockerfile makes a new image and an unchanged one is reused."""
    text = DB_DOCKERFILE.read_bytes()
    tag = f"fieldvoice/db:test-{hashlib.sha256(text).hexdigest()[:12]}"
    if subprocess.run(["docker", "image", "inspect", tag], capture_output=True).returncode:
        subprocess.run(["docker", "build", "--platform", "linux/amd64", "-q", "-t", tag, "-"], input=text,
                       check=True, capture_output=True, timeout=900)
    return tag


@pytest.fixture(scope="session")
def pg_superuser_url():
    url = os.environ.get("FV_TEST_PG_URL")
    if url:
        yield url
        return
    why = _docker_ok()
    if why:
        pytest.skip(f"no Postgres for DB tests: set FV_TEST_PG_URL or start Docker ({why})")
    image = db_image()
    name = f"fv-api-test-{uuid.uuid4().hex[:8]}"
    subprocess.run(["docker", "run", "-d", "--rm", "--platform", "linux/amd64", "--name", name, "-e", "POSTGRES_PASSWORD=postgres",
                    "-e", "POSTGRES_DB=fieldvoice", "-p", "127.0.0.1::5432", image],
                   check=True, capture_output=True, timeout=300)
    try:
        port = subprocess.run(["docker", "port", name, "5432/tcp"], check=True, capture_output=True, text=True,
                              timeout=30).stdout.strip().splitlines()[0].rsplit(":", 1)[1]
        url = f"postgresql://postgres:postgres@127.0.0.1:{port}/fieldvoice"
        deadline = time.monotonic() + 90
        while True:  # the image restarts Postgres once after initdb, so wait for PostGIS to be there
            try:
                with psycopg.connect(url, connect_timeout=2) as c:
                    c.execute("SELECT 1 FROM pg_available_extensions WHERE name = 'postgis'").fetchone()
                time.sleep(1)
                with psycopg.connect(url, connect_timeout=2) as c:
                    c.execute("SELECT 1")
                break
            except psycopg.OperationalError:
                if time.monotonic() > deadline:
                    raise
                time.sleep(0.5)
        yield url
    finally:
        subprocess.run(["docker", "rm", "-f", name], capture_output=True, timeout=60)


def bootstrap(super_url: str) -> None:
    sql = (ROOT / "sql" / "bootstrap.sql").read_text()
    sql = sql.replace(":'pw_mig'", f"'{MIG_PW}'").replace(":'pw_app'", f"'{APP_PW}'")
    with psycopg.connect(super_url, autocommit=True) as conn:
        if not conn.execute("SELECT 1 FROM pg_roles WHERE rolname = 'fv_app'").fetchone():
            conn.execute(sql)
        # A reused database may predate this line of bootstrap.sql.
        conn.execute("ALTER FUNCTION geography_overlaps(geography, geography) LEAKPROOF")


def set_tenant(slug: str, url: str, settings: dict) -> None:
    """Imports `slug`'s tenant layer as the newest version: the current one with `settings` over it,
    signed with a config key made for the call (the database may be reused, so versions only go up)."""
    import tempfile

    pem = str(Path(tempfile.mkdtemp()) / "config.pem")
    admin.add_config_key(slug, json.dumps(admin.config_keygen(pem)), url=url)
    with psycopg.connect(url) as conn:
        conn.execute("SET ROLE fv_owner")
        row = conn.execute(
            "SELECT l.version, l.settings FROM app.config_layer l JOIN app.org o ON o.id = l.org_id "
            "WHERE o.slug = %s AND l.layer = 'tenant' ORDER BY l.version DESC LIMIT 1", (slug,)).fetchone()
    version, current = (row[0], row[1]) if row else (0, {})
    admin.config_import(slug, admin.config_sign(pem, slug, "tenant", "", version + 1, {**current, **settings}, url=url),
                        url=url)


def allow_shift_trail(slug: str, url: str) -> None:
    """SEC-29: trail batches not tied to a session need the org's `shift_trail_upload`. Tests that place
    a device with a bare batch (crew alerts, coverage, photos) run in orgs that turned it on."""
    set_tenant(slug, url, {"shift_trail_upload": True})


@pytest.fixture(scope="session")
def pg(pg_superuser_url):
    """Bootstrapped and migrated; returns the three URLs and two seeded orgs."""
    bootstrap(pg_superuser_url)
    mig = _with_user(pg_superuser_url, "fv_migrate", MIG_PW)
    admin.migrate(mig)
    orgs = {
        "A": admin.seed_org("org-a", "Org A", "kc-org-a", url=mig),
        "B": admin.seed_org("org-b", "Org B", "kc-org-b", url=mig),
        "C": admin.seed_org("org-c", "Org C", "kc-org-c", url=mig),  # requires DPoP (T5.2), the default
    }
    for slug in ("org-a", "org-b"):  # these tests call with plain bearer tokens: an explicit opt-out
        admin.require_dpop(slug, False, url=mig)
        allow_shift_trail(slug, mig)  # their tests send trail batches without a session
    return {"super": pg_superuser_url, "migrate": mig, "app": _with_user(pg_superuser_url, "fv_app", APP_PW),
            "orgs": orgs}


@pytest.fixture(scope="session")
def pgbouncer(pg):
    """PgBouncer in transaction mode in front of the test database, as fv_app, with a server pool of 2: the
    api's URL through it. Skips without Docker. It reaches Postgres on the host's published port."""
    why = _docker_ok()
    if why:
        pytest.skip(f"no PgBouncer: start Docker ({why})")
    parts = urlsplit(pg["app"])
    name = f"fv-bouncer-test-{uuid.uuid4().hex[:8]}"
    # Reach a Postgres container by its address on Docker's bridge: on Linux (CI) the host gateway can't
    # reach a port published on 127.0.0.1. Postgres from FV_TEST_PG_URL is reached through the host.
    db_host, db_port = "host.docker.internal", parts.port
    listed = subprocess.run(["docker", "ps", "--format", "{{.ID}} {{.Ports}}"], capture_output=True, text=True,
                            timeout=30).stdout.splitlines()
    owner = [line.split()[0] for line in listed if f":{parts.port}->5432/tcp" in line]
    if owner:
        ip = subprocess.run(["docker", "inspect", "-f", "{{range .NetworkSettings.Networks}}{{.IPAddress}} {{end}}",
                             owner[0]], capture_output=True, text=True, timeout=30).stdout.split()
        if ip:
            db_host, db_port = ip[0], 5432
    subprocess.run(["docker", "run", "-d", "--rm", "--name", name, "--add-host", "host.docker.internal:host-gateway",
                    "-e", f"DATABASE_URL=postgres://fv_app:{APP_PW}@{db_host}:{db_port}{parts.path}",
                    "-e", "POOL_MODE=transaction", "-e", "AUTH_TYPE=scram-sha-256", "-e", "DEFAULT_POOL_SIZE=2",
                    "-e", "MAX_CLIENT_CONN=200", "-e", "MAX_PREPARED_STATEMENTS=200", "-p", "127.0.0.1::5432",
                    PGBOUNCER_IMAGE], check=True, capture_output=True, timeout=120)
    try:
        port = subprocess.run(["docker", "port", name, "5432/tcp"], check=True, capture_output=True, text=True,
                              timeout=30).stdout.strip().splitlines()[0].rsplit(":", 1)[1]
        url = f"postgresql://fv_app:{APP_PW}@127.0.0.1:{port}{parts.path}"
        deadline = time.monotonic() + 60
        while True:
            try:
                with psycopg.connect(url, connect_timeout=2) as c:
                    c.execute("SELECT 1")
                break
            except psycopg.OperationalError:
                if time.monotonic() > deadline:
                    raise
                time.sleep(0.3)
        yield url
    finally:
        subprocess.run(["docker", "rm", "-f", name], capture_output=True, timeout=60)


# ---- tokens ----------------------------------------------------------------------------------

_KEY = rsa.generate_private_key(public_exponent=65537, key_size=2048)
_KID = "test-key-1"


def jwks() -> dict:
    pub = json.loads(jwt.algorithms.RSAAlgorithm.to_jwk(_KEY.public_key()))
    return {"keys": [{**pub, "kid": _KID, "use": "sig", "alg": "RS256"}]}


ORG_CLAIMS = {"A": {"org-a": {"id": "kc-org-a"}}, "B": {"org-b": {"id": "kc-org-b"}},
              "C": {"org-c": {"id": "kc-org-c"}},
              "D": {"org-d": {"id": "kc-org-d"}},
              "E": {"org-e": {"id": "kc-org-e"}},  # seeded by test_audit, which tampers with its chain  # seeded by test_dpop with no settings at all
              "F": {"org-f": {"id": "kc-org-f"}},  # seeded by test_config, which changes its settings
              "G": {"org-g": {"id": "kc-org-g"}},  # seeded by test_crewalerts: field operations (plan 3)
              "H": {"org-h": {"id": "kc-org-h"}},  # seeded by test_photos, which turns after_photo_required off
              "P": {"org-p": {"id": "kc-org-p"}},  # seeded by test_pipeline, with its own lists
              "W": {"org-w": {"id": "kc-org-w"}},  # seeded by test_operations: storms, crews, work orders
              "K": {"org-k": {"id": "kc-org-k"}},  # seeded by test_anchoring: checkpoints, anchors, tampering
              "T": {"org-t": {"id": "kc-org-t"}},  # seeded by test_trailupload, which turns shift_trail_upload off and on
              "R": {"org-r": {"id": "kc-org-r"}},  # seeded by test_signing, which rotates its receipt key
              "U": {"org-u": {"id": "kc-org-u"}}, "V": {"org-v": {"id": "kc-org-v"}}}  # test_signing's upload keys


def mint(sub: str, org: str | None = "A", scopes: str = "openid read upload", roles=("field_worker",),
         key=None, kid: str = _KID, alg: str = "RS256", **override) -> str:
    now = int(time.time())
    claims = {"iss": ISSUER, "aud": AUDIENCE, "sub": sub, "iat": now, "exp": now + 600, "scope": scopes,
              "realm_access": {"roles": list(roles)}, "preferred_username": sub}
    if org:
        claims["organization"] = ORG_CLAIMS[org]
    claims.update(override)
    return jwt.encode(claims, key or _KEY, algorithm=alg, headers={"kid": kid})


class Caller:
    """One user's two credentials (12 R5)."""

    def __init__(self, client: TestClient, org: str = "A", roles=("field_worker",)) -> None:
        self.client, self.org, self.sub = client, org, f"user-{uuid.uuid4()}"
        self.read = {"Authorization": f"Bearer {mint(self.sub, org, 'openid read', roles)}"}
        self.upload = {"Authorization": f"Bearer {mint(self.sub, org, 'upload', roles)}"}
        self.key = DpopKey()  # the device key its devices enrol with; it signs their manifests (T5.4)
        self.receipt_key: dict | None = None
        self.upload_key: dict | None = None

    def enrol(self) -> str:
        body = registration()
        body["public_key_spki"] = base64.b64encode(self.key.spki).decode()
        r = self.client.post("/api/v1/devices", headers=self.read, json=body)
        assert r.status_code == 201, r.text
        self.receipt_key = r.json()["receipt_key"]
        self.upload_key = r.json().get("upload_key")
        return r.json()["device_id"]

    def sign(self, manifest: dict) -> str:
        return self.key.sign_manifest(manifest)


class DpopKey:
    """A P-256 device key as the phone holds it (K_dev): its SPKI for enrolment, its JWK and DPoP proofs."""

    def __init__(self) -> None:
        self.priv = ec.generate_private_key(ec.SECP256R1())
        pub = self.priv.public_key()
        self.spki = pub.public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
        n = pub.public_numbers()
        self.jwk = {"kty": "EC", "crv": "P-256", "x": b64u(n.x.to_bytes(32, "big")), "y": b64u(n.y.to_bytes(32, "big"))}
        self.jkt = jwk_thumbprint(self.jwk)

    def proof(self, method: str, uri: str, token: str | None = None, nonce: str | None = None,
              header: dict | None = None, **claims) -> str:
        body = {"jti": uuid.uuid4().hex, "htm": method, "htu": uri, "iat": int(time.time())}
        if token is not None:
            body["ath"] = ath(token)
        if nonce is not None:
            body["nonce"] = nonce
        body.update(claims)
        hdr = {"typ": "dpop+jwt", "alg": "ES256", "jwk": self.jwk, **(header or {})}
        signing = f"{b64u(json.dumps(hdr).encode())}.{b64u(json.dumps(body).encode())}"
        r, s = decode_dss_signature(self.priv.sign(signing.encode(), ec.ECDSA(hashes.SHA256())))
        return f"{signing}.{b64u(r.to_bytes(32, 'big') + s.to_bytes(32, 'big'))}"

    def sign_photo(self, manifest: dict) -> str:
        """The phone's detached JWS over a photo manifest's JCS bytes (plan 3.4)."""
        return sign_jws(self.priv, {"typ": PHOTO_TYP}, jcs(manifest), detached=True)

    def sign_manifest(self, manifest: dict) -> str:
        """The phone's detached JWS over the manifest's JCS bytes (T5.4)."""
        return sign_jws(self.priv, {"typ": MANIFEST_TYP}, jcs(manifest), detached=True)


class DpopCaller(Caller):
    """A user whose two tokens are bound to a device key (T5.1) and who calls with proofs (T5.2)."""

    def __init__(self, client: TestClient, org: str = "A", roles=("field_worker",), key: DpopKey | None = None):
        self.client, self.org, self.sub = client, org, f"user-{uuid.uuid4()}"
        self.key = key or DpopKey()
        self.receipt_key: dict | None = None
        cnf = {"jkt": self.key.jkt}
        self.tokens = {"read": mint(self.sub, org, "openid read", roles, cnf=cnf),
                       "upload": mint(self.sub, org, "upload", roles, cnf=cnf)}
        self.nonce: str | None = None

    def headers(self, method: str, path: str, slot: str = "read", **proof) -> dict:
        tok = self.tokens[slot]
        return {"Authorization": f"DPoP {tok}",
                "DPoP": self.key.proof(method, f"http://testserver{path}", tok, self.nonce, **proof)}

    def call(self, method: str, path: str, slot: str = "read", headers: dict | None = None, **kw):
        """Like the phone: proof with the last nonce; one retry on `use_dpop_nonce`."""
        for _ in range(2):
            r = self.client.request(method, path, headers={**(headers or {}), **self.headers(method, path, slot)}, **kw)
            self.nonce = r.headers.get("dpop-nonce", self.nonce)
            if not (r.status_code == 401 and r.json().get("code") == "use_dpop_nonce"):
                return r
        return r

    def enrol(self, spki: bytes | None = None) -> str:
        body = registration()
        body["public_key_spki"] = base64.b64encode(spki or self.key.spki).decode()
        r = self.call("POST", "/api/v1/devices", json=body)
        assert r.status_code == 201, r.text
        self.receipt_key = r.json()["receipt_key"]
        self.upload_key = r.json().get("upload_key")
        return r.json()["device_id"]


def receipt_payload(receipt: dict, pinned: dict) -> dict:
    """What the phone does with a finalize receipt (T5.4): verify its JWS with the pinned key, use the payload."""
    _, payload = verify_jws(public_key_of(pinned["jwk"]), receipt["jws"], RECEIPT_TYP)
    return json.loads(payload)


# ---- payloads --------------------------------------------------------------------------------

_CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"


def ulid() -> str:
    return "0" + "".join(secrets.choice(_CROCKFORD) for _ in range(25))


def jpeg(extra: bytes = b"") -> bytes:
    """Bytes that start and end like a JPEG; unique per call. [extra] goes in an APP1 (EXIF) segment."""
    app1 = b"\xff\xe1" + (len(extra) + 8).to_bytes(2, "big") + b"Exif\x00\x00" + extra if extra else b""
    return b"\xff\xd8\xff\xe0\x00\x10JFIF\x00" + app1 + os.urandom(64) + b"\xff\xd9"


def photo_put(c: Caller, device: str, data: bytes | None = None, *, photo_id: str | None = None,
              where=(-100.0, 40.0), taken_ms: int | None = None, headers: dict | None = None, **fields):
    """PUT one photo with a manifest signed by the caller's device key; the response."""
    data = jpeg() if data is None else data
    photo_id = photo_id or ulid()
    manifest = {"v": 1, "photo_id": photo_id, "device_id": device, "sha256": hashlib.sha256(data).hexdigest(),
                "size": len(data), "content_type": "image/jpeg",
                "taken_at_utc_ms": taken_ms if taken_ms is not None else int(time.time() * 1000),
                "lat": where[1], "lon": where[0], "acc_m": 5, "kind": "after", **fields}
    manifest = {k: v for k, v in manifest.items() if v is not None}
    return c.client.put(f"/api/v1/photos/{photo_id}", content=data, headers={
        **(headers or c.read), "Content-Type": manifest["content_type"],
        "Photo-Manifest": b64u(json.dumps(manifest).encode()), "Photo-Signature": c.key.sign_photo(manifest)})


REENERGIZE = json.loads((SCHEMAS / "examples" / "templates" / "safe-to-reenergize.json").read_text())
REENERGIZE_ANSWERS = {"crew_clear": True, "grounds_removed": True, "grounds_count": 2, "tags_cleared": True,
                      "device": "Fuse"}


def reenergize_template(client: TestClient, org: str) -> int:
    """The org's Safe to Re-Energize checklist (plan 3.5), saved by an admin if it has none; its version."""
    admin_ = {"Authorization": f"Bearer {mint(f'user-{uuid.uuid4()}', org, 'openid read', ('admin',))}"}
    r = client.get("/api/v1/setup/templates/safe_to_reenergize", headers=admin_)
    if r.status_code == 200 and r.json()["body"] == REENERGIZE:
        return r.json()["version"]
    r = client.post("/api/v1/setup/templates/safe_to_reenergize", headers=admin_,
                    json={"kind": "checklist", "name": "Safe to Re-Energize", "body": REENERGIZE})
    assert r.status_code == 201, r.text
    return r.json()["version"]


def sign_reenergize(c: Caller, flag_id: str | None = None, *, work_order_id: str | None = None, where=(-100.0, 40.0),
                    answers: dict | None = None, **extra):
    reenergize_template(c.client, c.org)
    return c.client.post("/api/v1/sign-offs", headers=c.read, json={
        "template_code": "safe_to_reenergize", "flag_id": flag_id, "work_order_id": work_order_id,
        "answers": REENERGIZE_ANSWERS if answers is None else answers, "signer_name": "Pat Lineworker",
        "point": {"type": "Point", "coordinates": list(where)}, **extra})


def registration(install_id: str | None = None) -> dict:
    return {"install_id": install_id or f"inst-{uuid.uuid4()}", "platform": "android", "manufacturer": "Google",
            "model": "Pixel 7a", "os_sdk": 36, "app_version": "0.1.0",
            "public_key_spki": base64.b64encode(b"spki-bytes").decode()}


def open_body(sid: str, device_id: str, urgent: bool = False, user_id: str = "usr_41") -> dict:
    """The example open for this session and device. `user_id` must be the caller's subject."""
    body = json.loads((EXAMPLE / "open.json").read_text())
    body.update(session_id=sid, urgent_hint=urgent, user_id=user_id)
    body["device"]["device_id"] = device_id
    return body


def manifest(opened: dict, chunks: list[bytes], events: bytes = b"") -> dict:
    m = json.loads((EXAMPLE / "manifest.json").read_text())
    for k in ("session_id", "shift_id", "purpose", "tool", "device", "user_id", "start", "urgent_hint"):
        m[k] = copy.deepcopy(opened[k])
    template = m["audio"]["chunks"][0]
    m["audio"]["chunks"] = [
        {**template, "seq": i, "file": f"audio/{i:04d}.flac", "bytes": len(c), "sha256": hashlib.sha256(c).hexdigest()}
        for i, c in enumerate(chunks, start=1)
    ]
    m["files"]["events"].update(bytes=len(events), sha256=hashlib.sha256(events).hexdigest())
    return m


def flac(tag: str) -> bytes:
    return b"fLaC" + tag.encode() * 32


def digest(data: bytes) -> str:
    return f"sha-256=:{base64.b64encode(hashlib.sha256(data).digest()).decode()}:"


def events_ndjson() -> bytes:
    return (EXAMPLE / "events.jsonl").read_bytes()


# ---- app -------------------------------------------------------------------------------------


def make_settings(pg, **kw) -> Settings:
    return Settings(database_url=pg["app"], oidc_issuer=ISSUER, oidc_audience=AUDIENCE, store="file",
                    urgent_hints_per_device_per_hour=URGENT_LIMIT,
                    **{"dpop_nonce_secret": NONCE_SECRET, "attestation_required": False,
                       "receipt_key_secret": RECEIPT_SECRET,
                       "content_key_secret": "test-content-key", **kw})


@pytest.fixture(scope="session")
def seaweed():
    """A throwaway SeaweedFS (S3 API) started with the Docker CLI: an S3 client with both buckets made by
    `ensure_buckets`, and their names. Skips without Docker."""
    why = _docker_ok()
    if why:
        pytest.skip(f"no SeaweedFS for S3 tests: start Docker ({why})")
    name = f"fv-s3-test-{uuid.uuid4().hex[:8]}"
    config = json.dumps({"identities": [{"name": "fv-api", "credentials": [{"accessKey": S3_KEY, "secretKey": S3_SECRET}],
                                         "actions": ["Admin", "Read", "Write", "List", "Tagging"]}]})
    # The config is written inside the container: no bind mount, so it works wherever Docker runs.
    subprocess.run(["docker", "run", "-d", "--rm", "--name", name, "-e", f"S3_CONFIG={config}", "-e", "GOMEMLIMIT=256MiB",
                    "-p", "127.0.0.1::8333",
                    "--entrypoint", "sh", SEAWEED_IMAGE, "-c",
                    'printf "%s" "$S3_CONFIG" > /tmp/s3.json && exec /entrypoint.sh server -dir=/data -s3 '
                    "-s3.config=/tmp/s3.json -master.telemetry=false -master.volumeSizeLimitMB=64 -volume.max=60"],
                   check=True, capture_output=True, timeout=300)
    try:
        port = subprocess.run(["docker", "port", name, "8333/tcp"], check=True, capture_output=True, text=True,
                              timeout=30).stdout.strip().splitlines()[0].rsplit(":", 1)[1]
        client = s3_client(f"http://127.0.0.1:{port}", "us-east-1", S3_KEY, S3_SECRET)
        deadline = time.monotonic() + 90
        while True:
            try:
                ensure_buckets(client, "fv-audio", "fv-evidence")
                break
            except Exception:  # noqa: BLE001 - not up yet
                if time.monotonic() > deadline:
                    raise
                time.sleep(0.5)
        yield {"client": client, "bucket": "fv-audio", "evidence": "fv-evidence", "container": name}
    finally:
        subprocess.run(["docker", "rm", "-f", name], capture_output=True, timeout=60)


class _BucketView(Mapping):
    """`MemoryStore.objects` for a real bucket, read live: the tests that look at stored objects run unchanged."""

    def __init__(self, client, bucket: str) -> None:
        self.client, self.bucket = client, bucket

    def __iter__(self):
        for page in self.client.get_paginator("list_objects_v2").paginate(Bucket=self.bucket):
            yield from (o["Key"] for o in page.get("Contents", []))

    def __len__(self) -> int:
        return sum(1 for _ in self)

    def __getitem__(self, key: str) -> bytes:
        try:
            return self.client.get_object(Bucket=self.bucket, Key=key)["Body"].read()
        except self.client.exceptions.NoSuchKey:
            raise KeyError(key) from None


class SeaweedStore(S3Store):
    @property
    def objects(self) -> Mapping[str, bytes]:
        return _BucketView(self.client, self.bucket)


@pytest.fixture(scope="session")
def store(request):
    """The store every app fixture shares: in memory, or with `FV_TEST_STORE=seaweedfs` the real S3 API of a
    SeaweedFS container, so the upload tests run against the store Compose ships (plan phase 0.1)."""
    if os.environ.get("FV_TEST_STORE") == "seaweedfs":
        s3 = request.getfixturevalue("seaweed")
        return SeaweedStore(s3["bucket"], endpoint=None, region="us-east-1", access_key_id=None,
                       secret_access_key=None, client=s3["client"])
    return MemoryStore()


@pytest.fixture(scope="session")
def client(pg, store):
    app = create_app(make_settings(pg), store=store, keys=StaticKeySource(jwks()))
    with TestClient(app) as c:
        yield c


@pytest.fixture(scope="session")
def stub_client(pg, store):
    """The same database with the stub report endpoint on (plan 13 T4.1)."""
    app = create_app(make_settings(pg, stub_reports=True), store=store, keys=StaticKeySource(jwks()))
    with TestClient(app) as c:
        yield c


@pytest.fixture
def worker(client):
    return Caller(client)


@pytest.fixture
def superuser(pg):
    with psycopg.connect(pg["super"], autocommit=True) as conn:
        yield conn
