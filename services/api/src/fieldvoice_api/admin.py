"""`fieldvoice-admin`: migrations and dev seeding, as the migration role (never fv_app).

  fieldvoice-admin migrate                       alembic upgrade head (FV_MIGRATE_DATABASE_URL)
  fieldvoice-admin seed-org SLUG NAME [KC_ORG_ID]  idempotent; links a Keycloak organization
  fieldvoice-admin require-dpop SLUG on|off        bearer tokens refused for the org (T5.2); on unless
                                                 turned off, so off is an explicit opt-out
  fieldvoice-admin allow-unattested SLUG INSTALL_ID REASON…
                                                 one enrolment of INSTALL_ID without a valid key
                                                 attestation (T5.3, 10 §6.5); logged with $USER
  fieldvoice-admin rotate-receipt-key SLUG       the org's next receipt-signing key, endorsed by the
                                                 current one (T5.4); needs FV_RECEIPT_KEY_SECRET
  fieldvoice-admin create-upload-key SLUG PEM    the org's next upload key (T5.7); the private key goes
                                                 to the new file PEM (mode 0600), never the database
  fieldvoice-admin add-upload-key SLUG JSON      the org's next upload key from `fieldvoice-unwrap keygen`
                                                 ({kid, jwk}): public half only (T5.8)
  fieldvoice-admin audit-verify SLUG             recompute the org's audit hash chain and check its anchors;
                                                 exit 1 on a break
  fieldvoice-admin audit-anchor SLUG             copy the chain head to the evidence bucket (audit-anchors/),
                                                 under S3 Object Lock when FV_AUDIT_LOCK_DAYS is set
  fieldvoice-admin tsa-init DIR                  a key (DIR/tsa.key, 0600) and self-signed certificate (DIR/tsa.pem)
                                                 for the local time-stamp authority (plan 5.4); set
                                                 FV_TSA_KEY_FILE and FV_TSA_CERT_FILE to them
  fieldvoice-admin init-store                    create the upload bucket and the evidence bucket (versioning
                                                 + Object Lock) if missing; idempotent (FV_S3_* settings)
  fieldvoice-admin integrity SLUG                per device, as JSON: seal seqs never received (gaps),
                                                 discarded seqs, broken hash links, clock flags
  fieldvoice-admin work-function SLUG CODE NAME…  add or rename a work function (plan 0.5)
  fieldvoice-admin work-function-hazards SLUG CODE HAZARDS
                                                 the fault hazard types CODE is qualified for, comma-separated
                                                 (`*` any, `-` none said); recommendations rank by it (T7.19)
  fieldvoice-admin territory SLUG NAME GEOJSON   add or replace a territory from a GeoJSON file (Polygon,
                                                 MultiPolygon, Feature or FeatureCollection); prints its id
  fieldvoice-admin access SLUG KC_SUB FUNCTIONS TERRITORIES [EXPIRES]
                                                 a user's work functions (comma-separated codes, or -) and
                                                 territories (names or ids, comma-separated, or `all`);
                                                 EXPIRES an ISO time for a storm guest. The user must have
                                                 signed in once
  fieldvoice-admin config-keygen PEM_OUT         a config-signing key for the org's administrator: the private
                                                 half to the new file PEM_OUT (0600), {kid, jwk} printed
  fieldvoice-admin config-key SLUG JSON          register a config key's public half ({kid, jwk}) (plan 0.6)
  fieldvoice-admin config-sign PEM SLUG LAYER SCOPE VERSION SETTINGS
                                                 sign a layer file (SETTINGS: a JSON file of settings; SCOPE
                                                 "" for tenant); prints the JWS. Run where the key lives
  fieldvoice-admin config-import SLUG FILE       verify a signed layer file and make it the newest version
  fieldvoice-admin import-assets SLUG FILE SOURCE MAPPING [--dry-run] [--full]
                                                 load an asset register export (plan 1.3); MAPPING is a
                                                 JSON file of column names; prints counts and rejects
  fieldvoice-admin import-data SLUG KIND FILE SOURCE MAPPING [--dry-run] [--full]
                                                 the same for KIND customer_counts or critical_loads (1.5)
  fieldvoice-admin public-data-import SLUG KIND FILE [--states KS,MO] [--year YYYY] [--dry-run]
                                                 a public file (Rscribe T7.33): KIND census_counties,
                                                 census_blocks, eia861, eaglei_outages (eaglei_outages_YYYY
                                                 .csv[.gz], too big to upload) or eaglei_customers (MCC.csv);
                                                 counties first
  fieldvoice-admin public-data-fetch SLUG --states KS,MO [--dry-run]
                                                 download the newest TIGER/Line counties, the states' 2020
                                                 blocks and the newest EIA-861 zip, and import them; the
                                                 appliance needs to reach www2.census.gov and www.eia.gov
  fieldvoice-admin datapack-import SLUG PACK.fvpack.zip [--dry-run]
                                                 verify a signed public data pack against the keys in
                                                 FV_DATAPACK_KEYS_FILE and import it (replaces its older
                                                 version)
  fieldvoice-admin datapack-build KEY.pem DATA.geojson META.json OUT.fvpack.zip
                                                 vendor side: sign a pack (META: pack, version, title,
                                                 source, source_date, licence); make KEY with config-keygen
  fieldvoice-admin backup-objects DEST [--every SECONDS]
                                                 mirror both buckets into DEST (plan 6.3); with --every,
                                                 forever (the backup service)
  fieldvoice-admin restore-objects SRC           make the buckets and put a mirror's objects back
  fieldvoice-admin ops-exporter [--port 9188]    serve the operations metrics for Prometheus (plan 6.4):
                                                 queues, pipeline latency, backup age, certificate, licence
  fieldvoice-admin support-bundle OUT.zip [--logs DIR] [--env FILE]... [--yes] [--print]
                                                 versions, secret-stripped config, counts and scrubbed logs
                                                 (DIR/*.log) for the vendor (plan 6.5); fields tagged pii,
                                                 location or audio_ref are dropped. Shows the contents and
                                                 asks before writing; --print shows every log line
  fieldvoice-admin licence-keygen KEY.pem JWKS.json
                                                 vendor side: an Ed25519 licence key and its public JWKS
  fieldvoice-admin licence-sign KEY.pem LICENCE.json OUT.json
                                                 vendor side: sign a licence body (plan 6.6)
  fieldvoice-admin licence-check [FILE]          the licence state the dashboard shows, for FILE or the
                                                 installed FV_LICENCE_FILE (keys: FV_LICENCE_KEYS_FILE)
  fieldvoice-admin import-osm SLUG FILE [--dry-run] [--full]
                                                 seed the register with the power features of an offline
                                                 OSM extract (.osm.pbf), source `osm` (plan 1.4)
  fieldvoice-admin pipeline-stats [SLUG] [HOURS]  speech pipeline throughput per stage and engine over the
                                                 last HOURS (default 24), every org without SLUG: runs,
                                                 failures, audio hours, p50/p95 latency, real-time factor
                                                 (plan 2.5: the GPU sizing figures come from here)
  fieldvoice-admin reembed [SLUG] [--prune]      after a model change (T7.25): embed again every report
                                                 without a vector from the current model (FV_EMBED_MODEL),
                                                 every org without SLUG. --prune deletes other models'
                                                 vectors
  fieldvoice-admin support-list SLUG [STATUS]    the org's support tickets (T6.21) as JSON, newest first,
                                                 with the logs and queue counts the phone sent
  fieldvoice-admin support-reply TICKET_ID open|answered|closed MESSAGE…
                                                 add support's reply and set the status; the worker sees
                                                 both in the app
"""

from __future__ import annotations

import os
import re
import sys
from pathlib import Path

import psycopg

from . import anchoring, audit

MIGRATIONS = Path(__file__).resolve().parent / "migrations"  # shipped inside the package


def operator() -> str:
    """Who ran the command, for the audit log."""
    return "admin:" + (os.environ.get("SUDO_USER") or os.environ.get("USER") or "unknown")


def migrate(url: str | None = None) -> None:
    from alembic import command
    from alembic.config import Config

    cfg = Config()
    cfg.set_main_option("script_location", str(MIGRATIONS))
    cfg.set_main_option("sqlalchemy.url", (url or os.environ["FV_MIGRATE_DATABASE_URL"]).replace("%", "%%"))
    command.upgrade(cfg, "head")


def seed_org(slug: str, name: str, kc_org_id: str | None = None, url: str | None = None) -> str:
    with psycopg.connect(url or os.environ["FV_MIGRATE_DATABASE_URL"]) as conn, conn.transaction():
        conn.execute("SET LOCAL ROLE fv_owner")
        row = conn.execute(
            """INSERT INTO app.org (slug, name, kc_org_id) VALUES (%s, %s, %s)
               ON CONFLICT (slug) DO UPDATE SET name = EXCLUDED.name,
                   kc_org_id = coalesce(EXCLUDED.kc_org_id, app.org.kc_org_id)
               RETURNING id""", (slug, name, kc_org_id)).fetchone()
        return str(row[0])


def require_dpop(slug: str, on: bool, url: str | None = None) -> None:
    """Sets the org's `dpop_required`: on, its API calls need DPoP-bound tokens with proofs (T5.2)."""
    with psycopg.connect(url or os.environ["FV_MIGRATE_DATABASE_URL"]) as conn, conn.transaction():
        conn.execute("SET LOCAL ROLE fv_owner")
        org = conn.execute("UPDATE app.org SET settings = settings || jsonb_build_object('dpop_required', %s) "
                           "WHERE slug = %s RETURNING id", (on, slug)).fetchone()
        if org is None:
            raise SystemExit(f"no org {slug!r}")
        audit.record_sync(conn, org[0], operator(), "org.require_dpop", slug, {"on": on})


def allow_unattested(slug: str, install_id: str, reason: str, granted_by: str | None = None,
                     url: str | None = None) -> None:
    """The logged admin override of 10 §6.5. Granting again before it's used replaces the reason."""
    who = granted_by or os.environ.get("SUDO_USER") or os.environ.get("USER") or "unknown"
    with psycopg.connect(url or os.environ["FV_MIGRATE_DATABASE_URL"]) as conn, conn.transaction():
        conn.execute("SET LOCAL ROLE fv_owner")
        org = conn.execute("SELECT id FROM app.org WHERE slug = %s", (slug,)).fetchone()
        if org is None:
            raise SystemExit(f"no org {slug!r}")
        cur = conn.execute(
            """INSERT INTO app.attestation_override (org_id, install_id, reason, granted_by) VALUES (%s, %s, %s, %s)
               ON CONFLICT (org_id, install_id) DO UPDATE SET reason = EXCLUDED.reason,
                   granted_by = EXCLUDED.granted_by, granted_at = now()
               WHERE app.attestation_override.used_at IS NULL""", (org[0], install_id, reason, who))
        if cur.rowcount != 1:
            raise SystemExit(f"the override for {install_id!r} was already used")
        audit.record_sync(conn, org[0], operator(), "device.attestation_override_granted", install_id,
                          {"reason": reason, "granted_by": who})


def rotate_receipt_key(slug: str, secret: str | None = None, url: str | None = None) -> str:
    """Adds the org's next receipt key, endorsed by the current one, and returns its kid. Receipts are signed
    with it from the next finalize; phones accept it by walking the endorsement from the key they pinned."""
    import json

    from .dpop import jwk_thumbprint
    from .signing import ReceiptKeys, derive_key, endorsement, jwk_of

    keys = ReceiptKeys(secret or os.environ.get("FV_RECEIPT_KEY_SECRET"))
    with psycopg.connect(url or os.environ["FV_MIGRATE_DATABASE_URL"]) as conn, conn.transaction():
        conn.execute("SET LOCAL ROLE fv_owner")
        org = conn.execute("SELECT id FROM app.org WHERE slug = %s", (slug,)).fetchone()
        if org is None:
            raise SystemExit(f"no org {slug!r}")
        org_id = str(org[0])
        conn.execute("SELECT pg_advisory_xact_lock(hashtext('receipt_key:' || %s))", (org_id,))
        cur = conn.execute("SELECT version, kid FROM app.receipt_key WHERE org_id = %s ORDER BY version DESC LIMIT 1",
                           (org_id,)).fetchone()
        if cur is None:  # the API hasn't made version 1 yet: make it, then rotate from it
            jwk = jwk_of(derive_key(keys.secret, org_id, 1).public_key())
            conn.execute("INSERT INTO app.receipt_key (org_id, version, kid, jwk) VALUES (%s, 1, %s, %s) "
                         "ON CONFLICT DO NOTHING", (org_id, jwk_thumbprint(jwk), json.dumps(jwk)))
            cur = conn.execute("SELECT version, kid FROM app.receipt_key WHERE org_id = %s ORDER BY version DESC "
                               "LIMIT 1", (org_id,)).fetchone()
        prev = keys.key(org_id, cur[0], cur[1])  # refuses if the secret no longer derives the current key
        version = prev.version + 1
        jwk = jwk_of(derive_key(keys.secret, org_id, version).public_key())
        kid = jwk_thumbprint(jwk)
        conn.execute("INSERT INTO app.receipt_key (org_id, version, kid, jwk, endorsement) VALUES (%s, %s, %s, %s, %s)",
                     (org_id, version, kid, json.dumps(jwk), endorsement(prev.private, prev.kid, org_id, version, jwk)))
        audit.record_sync(conn, org_id, operator(), "org.receipt_key_rotated", kid,
                          {"version": version, "endorsed_by": prev.kid})
        return kid


def create_upload_key(slug: str, pem_out: str, url: str | None = None) -> str:
    """Makes the org's next upload key (hardened mode, T5.7) and returns its kid. The private half is
    written to [pem_out], which must not exist, for the unwrap service (T5.8); only the public half is
    stored. Phones that enrol or check in afterwards seal new Sessions to it."""
    import json

    from cryptography.hazmat.primitives import serialization
    from cryptography.hazmat.primitives.asymmetric import ec

    from .dpop import jwk_thumbprint
    from .signing import jwk_of

    priv = ec.generate_private_key(ec.SECP256R1())
    jwk = jwk_of(priv.public_key())
    kid = jwk_thumbprint(jwk)
    pem = priv.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                             serialization.NoEncryption())
    with psycopg.connect(url or os.environ["FV_MIGRATE_DATABASE_URL"]) as conn, conn.transaction():
        conn.execute("SET LOCAL ROLE fv_owner")
        org = conn.execute("SELECT id FROM app.org WHERE slug = %s", (slug,)).fetchone()
        if org is None:
            raise SystemExit(f"no org {slug!r}")
        conn.execute("SELECT pg_advisory_xact_lock(hashtext('upload_key:' || %s))", (str(org[0]),))
        fd = os.open(pem_out, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)  # before the row: no orphan key
        with os.fdopen(fd, "wb") as f:
            f.write(pem)
        conn.execute(
            """INSERT INTO app.upload_key (org_id, version, kid, jwk)
               SELECT %s, coalesce(max(version), 0) + 1, %s, %s FROM app.upload_key WHERE org_id = %s""",
            (org[0], kid, json.dumps(jwk), org[0]))
        audit.record_sync(conn, org[0], operator(), "org.upload_key_added", kid)
        return kid


def add_upload_key(slug: str, key_json: str, url: str | None = None) -> str:
    """Registers a public upload key made by the unwrap service (T5.8), which keeps the private half; the
    org's next version. Returns the kid."""
    import json

    from .dpop import jwk_thumbprint
    from .signing import public_key_of

    key = json.loads(key_json)
    jwk = {k: key["jwk"][k] for k in ("kty", "crv", "x", "y")}
    public_key_of(jwk)  # a P-256 point, or SignatureError
    kid = jwk_thumbprint(jwk)
    if key.get("kid", kid) != kid:
        raise SystemExit("kid is not the key's thumbprint")
    with psycopg.connect(url or os.environ["FV_MIGRATE_DATABASE_URL"]) as conn, conn.transaction():
        conn.execute("SET LOCAL ROLE fv_owner")
        org = conn.execute("SELECT id FROM app.org WHERE slug = %s", (slug,)).fetchone()
        if org is None:
            raise SystemExit(f"no org {slug!r}")
        conn.execute("SELECT pg_advisory_xact_lock(hashtext('upload_key:' || %s))", (str(org[0]),))
        conn.execute(
            """INSERT INTO app.upload_key (org_id, version, kid, jwk)
               SELECT %s, coalesce(max(version), 0) + 1, %s, %s FROM app.upload_key WHERE org_id = %s""",
            (org[0], kid, json.dumps(jwk), org[0]))
        audit.record_sync(conn, org[0], operator(), "org.upload_key_added", kid)
        return kid


def _org(conn, slug: str):
    org = conn.execute("SELECT id FROM app.org WHERE slug = %s", (slug,)).fetchone()
    if org is None:
        raise SystemExit(f"no org {slug!r}")
    return org[0]


def _objects(objects=None):
    """The evidence store (audit anchors live in the Object Lock bucket), unless a test passes its own."""
    if objects is not None:
        return objects
    from .main import make_store
    from .settings import Settings

    return make_store(Settings(), evidence=True)


def init_store(client=None) -> list[str]:
    """Creates the S3 buckets the api needs; returns the ones it made. A no-op for `FV_STORE=file`."""
    from .settings import Settings
    from .store import ensure_buckets, s3_client

    s = Settings()
    if s.store != "s3":
        return []
    client = client or s3_client(s.s3_endpoint, s.s3_region, s.s3_access_key_id, s.s3_secret_access_key)
    return ensure_buckets(client, s.s3_bucket, s.s3_evidence_bucket)


def anchor_prefix(org_id) -> str:
    return f"audit-anchors/{org_id}"


def audit_verify(slug: str, objects=None, url: str | None = None,
                 cert_der: bytes | None = None) -> tuple[int, list[str]]:
    """(events checked, problems). A problem is a break in the chain, an anchor the chain no longer has, or a
    checkpoint (plan 5.4) whose head or Merkle root the chain no longer gives; with [cert_der] (the TSA
    certificate, from FV_TSA_CERT_FILE on the command line) each checkpoint's time-stamp is checked too."""
    import asyncio
    import json

    from psycopg.rows import dict_row

    with psycopg.connect(url or os.environ["FV_MIGRATE_DATABASE_URL"], row_factory=dict_row) as conn, \
            conn.transaction():
        conn.execute("SET LOCAL ROLE fv_owner")
        org_id = conn.execute("SELECT id FROM app.org WHERE slug = %s", (slug,)).fetchone()
        if org_id is None:
            raise SystemExit(f"no org {slug!r}")
        org_id = org_id["id"]
        rows = conn.execute("SELECT * FROM app.audit_event WHERE org_id = %s ORDER BY seq", (org_id,)).fetchall()
        checkpoints = conn.execute(f"SELECT {anchoring.CHECKPOINT_COLUMNS} FROM app.audit_checkpoint "
                                   "WHERE org_id = %s ORDER BY seq", (org_id,)).fetchall()
    n, problem = audit.verify_rows(org_id, rows)
    problems = [problem] if problem else []
    problems += anchoring.check_checkpoints(org_id, {r["seq"]: bytes(r["hash"]) for r in rows},
                                            [anchoring.checkpoint_json(org_id, c) for c in checkpoints], cert_der)
    store = _objects(objects)

    async def anchors() -> list[dict]:
        return [json.loads(await store.get(k)) for k in await store.list_prefix(anchor_prefix(org_id))]

    hashes = {r["seq"]: bytes(r["hash"]).hex() for r in rows}
    for a in asyncio.run(anchors()):
        if a.get("org_id") != str(org_id):
            problems.append(f"anchor {a.get('seq')} names another org")
        elif a["seq"] not in hashes:
            problems.append(f"anchor {a['seq']}: the chain no longer reaches it (events were removed)")
        elif hashes[a["seq"]] != a["hash"]:
            problems.append(f"anchor {a['seq']}: the chain's hash there differs (events were rewritten)")
    return n, problems


def audit_anchor(slug: str, objects=None, lock_days: int | None = None, url: str | None = None) -> dict | None:
    """Writes the chain head {org_id, seq, hash, at} to `audit-anchors/<org>/<seq>.json`; None if no events."""
    import asyncio
    import json
    from datetime import UTC, datetime

    with psycopg.connect(url or os.environ["FV_MIGRATE_DATABASE_URL"]) as conn, conn.transaction():
        conn.execute("SET LOCAL ROLE fv_owner")
        org_id = _org(conn, slug)
        head = conn.execute(audit.HEAD_SQL, (org_id,)).fetchone()
    if head is None:
        return None
    anchor = {"org_id": str(org_id), "seq": head[0], "hash": bytes(head[1]).hex(),
              "at": datetime.now(UTC).isoformat().replace("+00:00", "Z")}
    key = f"{anchor_prefix(org_id)}/{head[0]:020d}.json"
    body = json.dumps(anchor, sort_keys=True).encode()
    if lock_days is None:
        from .settings import Settings

        lock_days = Settings().audit_lock_days
    store = _objects(objects)
    if lock_days:
        asyncio.run(store.put_locked(key, body, "application/json", lock_days))
    else:
        asyncio.run(store.put(key, body, "application/json"))
    return anchor


def _url(url: str | None) -> str:
    return url or os.environ["FV_MIGRATE_DATABASE_URL"]


def add_work_function(slug: str, code: str, name: str, url: str | None = None) -> None:
    with psycopg.connect(_url(url)) as conn, conn.transaction():
        conn.execute("SET LOCAL ROLE fv_owner")
        org = _org(conn, slug)
        conn.execute("""INSERT INTO app.work_function (org_id, code, name) VALUES (%s, %s, %s)
                        ON CONFLICT (org_id, code) DO UPDATE SET name = EXCLUDED.name""", (org, code, name))
        audit.record_sync(conn, org, operator(), "access.work_function_set", code, {"name": name})


def set_work_function_hazards(slug: str, code: str, hazards: list[str], url: str | None = None) -> None:
    """Which fault hazard types a work function is qualified for (Rscribe T7.19); `*` is any."""
    bad = [h for h in hazards if h != "*" and not re.fullmatch(r"[a-z][a-z0-9_]{0,47}", h)]
    if bad:
        raise SystemExit(f"not a hazard type code: {', '.join(bad)}")
    with psycopg.connect(_url(url)) as conn, conn.transaction():
        conn.execute("SET LOCAL ROLE fv_owner")
        org = _org(conn, slug)
        done = conn.execute("UPDATE app.work_function SET hazard_types = %s WHERE org_id = %s AND code = %s",
                            (sorted(set(hazards)), org, code)).rowcount
        if not done:
            raise SystemExit(f"no work function {code!r}; add it with `work-function` first")
        audit.record_sync(conn, org, operator(), "access.work_function_hazards_set", code,
                          {"hazard_types": sorted(set(hazards))})


def _multipolygon(geojson: dict) -> str:
    """A GeoJSON geometry, Feature or FeatureCollection of polygons → one MultiPolygon geometry as JSON."""
    import json

    if geojson.get("type") == "FeatureCollection":
        geoms = [f["geometry"] for f in geojson["features"]]
    elif geojson.get("type") == "Feature":
        geoms = [geojson["geometry"]]
    else:
        geoms = [geojson]
    rings = []
    for g in geoms:
        if g["type"] == "Polygon":
            rings.append(g["coordinates"])
        elif g["type"] == "MultiPolygon":
            rings.extend(g["coordinates"])
        else:
            raise SystemExit(f"a territory is made of polygons, not {g['type']}")
    return json.dumps({"type": "MultiPolygon", "coordinates": rings})


def add_territory(slug: str, name: str, geojson: dict, url: str | None = None) -> str:
    """Adds the territory, or replaces the area of the one with that name; returns its id."""
    with psycopg.connect(_url(url)) as conn, conn.transaction():
        conn.execute("SET LOCAL ROLE fv_owner")
        org = _org(conn, slug)
        row = conn.execute(
            """INSERT INTO app.territory (org_id, name, geom)
               VALUES (%s, %s, ST_Multi(ST_MakeValid(ST_SetSRID(ST_GeomFromGeoJSON(%s), 4326)))::geography)
               ON CONFLICT (org_id, name) DO UPDATE SET geom = EXCLUDED.geom RETURNING id""",
            (org, name, _multipolygon(geojson))).fetchone()
        audit.record_sync(conn, org, operator(), "access.territory_set", row[0], {"name": name})
        return row[0]


def set_access(slug: str, kc_sub: str, functions: list[str], territories: list[str] | None,
               expires_at: str | None = None, url: str | None = None) -> dict:
    """Sets a user's work functions and territories (None: all). Names or ids for territories."""
    with psycopg.connect(_url(url)) as conn, conn.transaction():
        conn.execute("SET LOCAL ROLE fv_owner")
        org = _org(conn, slug)
        user = conn.execute("SELECT id FROM app.app_user WHERE org_id = %s AND kc_sub = %s", (org, kc_sub)).fetchone()
        if user is None:
            raise SystemExit(f"no user {kc_sub!r} in {slug}: they must sign in once first")
        known = {r[0] for r in conn.execute("SELECT code FROM app.work_function WHERE org_id = %s", (org,))}
        if unknown := set(functions) - known:
            raise SystemExit(f"unknown work functions: {', '.join(sorted(unknown))}")
        ids = None
        if territories is not None:
            rows = conn.execute("SELECT id, name FROM app.territory WHERE org_id = %s", (org,)).fetchall()
            by = {n: i for i, n in rows} | {i: i for i, _ in rows}
            if unknown := [t for t in territories if t not in by]:
                raise SystemExit(f"unknown territories: {', '.join(unknown)}")
            ids = sorted({by[t] for t in territories})
        conn.execute(
            """INSERT INTO app.user_access (org_id, user_id, work_functions, territory_ids, expires_at)
               VALUES (%s, %s, %s, %s, %s)
               ON CONFLICT (org_id, user_id) DO UPDATE SET work_functions = EXCLUDED.work_functions,
                 territory_ids = EXCLUDED.territory_ids, expires_at = EXCLUDED.expires_at, updated_at = now()""",
            (org, user[0], sorted(set(functions)), ids, expires_at))
        detail = {"work_functions": sorted(set(functions)), "territory_ids": ids, "expires_at": expires_at}
        audit.record_sync(conn, org, operator(), "access.user_set", str(user[0]), detail)
        return detail


def config_keygen(pem_out: str) -> dict:
    from cryptography.hazmat.primitives import serialization
    from cryptography.hazmat.primitives.asymmetric import ec

    from .dpop import jwk_thumbprint
    from .signing import jwk_of

    key = ec.generate_private_key(ec.SECP256R1())
    pem = key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                            serialization.NoEncryption())
    fd = os.open(pem_out, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, "wb") as f:
        f.write(pem)
    jwk = jwk_of(key.public_key())
    return {"kid": jwk_thumbprint(jwk), "jwk": jwk}


def add_config_key(slug: str, key_json: str, url: str | None = None) -> str:
    import json

    from psycopg.types.json import Jsonb

    from .dpop import jwk_thumbprint
    from .signing import public_key_of

    key = json.loads(key_json)
    jwk = {k: key["jwk"][k] for k in ("kty", "crv", "x", "y")}
    public_key_of(jwk)
    kid = jwk_thumbprint(jwk)
    if key.get("kid", kid) != kid:
        raise SystemExit("kid is not the key's thumbprint")
    with psycopg.connect(_url(url)) as conn, conn.transaction():
        conn.execute("SET LOCAL ROLE fv_owner")
        org = _org(conn, slug)
        conn.execute("INSERT INTO app.config_key (org_id, kid, jwk) VALUES (%s, %s, %s) ON CONFLICT DO NOTHING",
                     (org, kid, Jsonb(jwk)))
        audit.record_sync(conn, org, operator(), "config.key_added", kid)
    return kid


def config_sign(pem: str, slug: str, layer: str, scope: str, version: int, settings: dict,
                url: str | None = None) -> str:
    from cryptography.hazmat.primitives import serialization

    from . import config
    from .dpop import jwk_thumbprint
    from .signing import jwk_of, sign_jws

    key = serialization.load_pem_private_key(Path(pem).read_bytes(), None)
    config.validate(settings)
    with psycopg.connect(_url(url)) as conn, conn.transaction():
        conn.execute("SET LOCAL ROLE fv_owner")
        org = _org(conn, slug)
    kid = jwk_thumbprint(jwk_of(key.public_key()))
    return sign_jws(key, {"typ": config.CONFIG_TYP, "kid": kid},
                    config.layer_payload(org, layer, scope, version, settings))


def config_import(slug: str, compact: str, url: str | None = None) -> dict:
    import asyncio

    from psycopg.rows import dict_row

    from . import config

    async def go():
        async with await psycopg.AsyncConnection.connect(_url(url), row_factory=dict_row) as conn:
            async with conn.transaction():
                await conn.execute("SET LOCAL ROLE fv_owner")
                org = await (await conn.execute("SELECT id FROM app.org WHERE slug = %s", (slug,))).fetchone()
                if org is None:
                    raise SystemExit(f"no org {slug!r}")
                lf = await config.import_layer(conn, org["id"], compact.strip(), operator())
                return {"layer": lf.layer, "scope": lf.scope, "version": lf.version, "kid": lf.kid}

    return asyncio.run(go())


PIPELINE_STATS_SQL = """
SELECT stage, engine, count(*) AS runs, count(*) FILTER (WHERE NOT ok) AS failed,
       round(coalesce(sum(audio_ms), 0) / 3600000.0, 3) AS audio_h,
       percentile_cont(0.5) WITHIN GROUP (ORDER BY elapsed_ms) AS p50_ms,
       percentile_cont(0.95) WITHIN GROUP (ORDER BY elapsed_ms) AS p95_ms,
       round((sum(elapsed_ms) FILTER (WHERE ok AND audio_ms > 0))::numeric
             / nullif(sum(audio_ms) FILTER (WHERE ok AND audio_ms > 0), 0), 4) AS real_time_factor,
       min(created_at) AS first, max(created_at) AS last
FROM app.pipeline_run
WHERE created_at > now() - make_interval(hours => %(hours)s)
  AND (%(org)s::uuid IS NULL OR org_id = %(org)s)
GROUP BY stage, engine ORDER BY stage, engine"""


def pipeline_stats(slug: str | None = None, hours: int = 24, url: str | None = None) -> list[dict]:
    """Per stage and engine: what the pipeline did in the last `hours`. Real-time factor is wall time per
    second of audio, summed over successful runs: under 1 keeps up with one stream; the number of streams a
    box keeps up with is roughly concurrency / factor (measured, plan 2.5, not computed from specs)."""
    from psycopg.rows import dict_row

    with psycopg.connect(url or os.environ["FV_MIGRATE_DATABASE_URL"], row_factory=dict_row) as conn, \
            conn.transaction():
        conn.execute("SET LOCAL ROLE fv_owner")
        org = None
        if slug:
            row = conn.execute("SELECT id FROM app.org WHERE slug = %s", (slug,)).fetchone()
            if row is None:
                raise SystemExit(f"no org {slug!r}")
            org = row["id"]
        rows = conn.execute(PIPELINE_STATS_SQL, {"hours": hours, "org": org}).fetchall()
    return [{**r, "real_time_factor": float(r["real_time_factor"]) if r["real_time_factor"] is not None else None,
             "audio_h": float(r["audio_h"]), "first": r["first"].isoformat(), "last": r["last"].isoformat()}
            for r in rows]


def reembed(slug: str | None = None, model: str | None = None, prune: bool = False,
            url: str | None = None) -> dict:
    """Queues `fv:reembed` for the org ([slug]) or every org: in the worker, under the org's context, it
    queues `fv:embed` for each report with no vector from [model] (default: FV_EMBED_MODEL, else the
    settings' default). With [prune], deletes vectors from any other model now. Counts."""
    import json

    from .jobqueue import DEFER_SQL
    from .settings import Settings

    model = model or os.environ.get("FV_EMBED_MODEL") or Settings.model_fields["embed_model"].default
    with psycopg.connect(url or os.environ["FV_MIGRATE_DATABASE_URL"]) as conn, conn.transaction():
        conn.execute("SET LOCAL ROLE fv_owner")
        orgs = [r[0] for r in conn.execute("SELECT id FROM app.org WHERE %s::text IS NULL OR slug = %s",
                                           (slug, slug)).fetchall()]
        if slug and not orgs:
            raise SystemExit(f"no org {slug!r}")
        queued = 0
        for org_id in orgs:
            try:
                with conn.transaction():          # one already queued for the org is not an error
                    conn.execute(DEFER_SQL, {"queue": "maint", "task": "fv:reembed", "key": f"reembed:{org_id}",
                                             "at": None, "priority": 0, "args": json.dumps({"org_id": str(org_id), "model": model})})
                queued += 1
            except psycopg.errors.UniqueViolation:
                pass
        pruned = 0
        if prune:
            pruned = conn.execute("DELETE FROM app.text_embedding WHERE model <> %s AND (%s::uuid IS NULL OR "
                                  "org_id = ANY(%s))", (model, slug and orgs[0], orgs)).rowcount
    return {"model": model, "orgs_queued": queued, "pruned": pruned}


def integrity(slug: str, url: str | None = None) -> dict:
    """The org's seal sequences, per device registration: what the phones sealed and the server never got
    (`gaps`: below the highest seq seen, so a Session dropped after the last upload shows once the next
    one arrives), what the worker trashed (`discarded`), hash links that don't hold, and clock flags."""
    from psycopg.rows import dict_row

    with psycopg.connect(url or os.environ["FV_MIGRATE_DATABASE_URL"], row_factory=dict_row) as conn, \
            conn.transaction():
        conn.execute("SET LOCAL ROLE fv_owner")
        org = conn.execute("SELECT id FROM app.org WHERE slug = %s", (slug,)).fetchone()
        if org is None:
            raise SystemExit(f"no org {slug!r}")
        rows = conn.execute(
            "SELECT * FROM app.device_seal WHERE org_id = %s ORDER BY device_id, seq", (org["id"],)).fetchall()
    devices: dict[str, dict] = {}
    for r in rows:
        d = devices.setdefault(str(r["device_id"]), {"seqs": {}, "gaps": [], "discarded": [], "broken_links": [],
                                                      "flagged": []})
        d["seqs"][r["seq"]] = r
    for d in devices.values():
        seqs = d.pop("seqs")
        top = max(seqs)
        d["highest_seq"] = top
        d["gaps"] = [n for n in range(1, top + 1) if n not in seqs]
        for n, r in seqs.items():
            if r["disposition"] == "discarded":
                d["discarded"].append({"seq": n, "session_id": r["session_id"]})
            prev = seqs.get(n - 1)
            if prev is not None and (r["prev_sha256"] is None or bytes(r["prev_sha256"]) != bytes(prev["manifest_sha256"])):
                d["broken_links"].append(n)
            if r["flags"]:
                d["flagged"].append({"seq": n, "session_id": r["session_id"], "flags": r["flags"]})
    return {"org": slug, "devices": devices}


def support_list(slug: str, status: str | None = None, url: str | None = None) -> list[dict]:
    from psycopg.rows import dict_row

    with psycopg.connect(url or os.environ["FV_MIGRATE_DATABASE_URL"], row_factory=dict_row) as conn, \
            conn.transaction():
        conn.execute("SET LOCAL ROLE fv_owner")
        org = conn.execute("SELECT id FROM app.org WHERE slug = %s", (slug,)).fetchone()
        if org is None:
            raise SystemExit(f"no org {slug!r}")
        rows = conn.execute(
            "SELECT * FROM app.support_ticket WHERE org_id = %s AND (%s::text IS NULL OR status = %s) "
            "ORDER BY created_at DESC", (org["id"], status, status)).fetchall()
    return [{**r, "id": str(r["id"]), "org_id": str(r["org_id"]), "user_id": str(r["user_id"]),
             "created_at": r["created_at"].isoformat(), "updated_at": r["updated_at"].isoformat()} for r in rows]


SUPPORT_STATUSES = ("open", "answered", "closed")


def support_reply(ticket_id: str, status: str, message: str, url: str | None = None) -> None:
    """Appends support's reply to the ticket and sets its status (T6.21); recorded in the audit log."""
    from datetime import UTC, datetime

    from psycopg.types.json import Jsonb

    if status not in SUPPORT_STATUSES:
        raise SystemExit(f"status must be one of {', '.join(SUPPORT_STATUSES)}")
    if not message.strip():
        raise SystemExit("an empty reply")
    reply = {"at": datetime.now(UTC).isoformat(), "message": message.strip()}
    with psycopg.connect(url or os.environ["FV_MIGRATE_DATABASE_URL"]) as conn, conn.transaction():
        conn.execute("SET LOCAL ROLE fv_owner")
        row = conn.execute(
            "UPDATE app.support_ticket SET status = %s, replies = replies || %s, updated_at = now() "
            "WHERE id = %s RETURNING org_id", (status, Jsonb([reply]), ticket_id)).fetchone()
        if row is None:
            raise SystemExit(f"no ticket {ticket_id!r}")
        audit.record_sync(conn, row[0], operator(), "support.reply", ticket_id, {"status": status})


def import_data(slug: str, kind: str, path: str, source: str, mapping: dict | None, dry_run: bool = False,
                full: bool = False, url: str | None = None, pack_keys: dict | None = None) -> dict:
    """Records and runs one file import inline, as fv_owner (what the `import` job does for an upload)."""
    import asyncio
    import json

    from psycopg.rows import dict_row

    from . import dataimport

    fmt = dataimport.detect_format(path)
    m = dataimport.default_mapping(kind, fmt, source,
                                   None if mapping is None else dataimport.Mapping.model_validate(mapping))

    async def go() -> dict:
        async with await psycopg.AsyncConnection.connect(_url(url), row_factory=dict_row) as conn:
            async with conn.transaction():
                await conn.execute("SET LOCAL ROLE fv_owner")
                org = await (await conn.execute("SELECT id FROM app.org WHERE slug = %s", (slug,))).fetchone()
                if org is None:
                    raise SystemExit(f"no org {slug!r}")
                imp = await (await conn.execute(
                    """INSERT INTO app.data_import (org_id, kind, source, format, filename, mapping, dry_run,
                         full_load, status, started_at) VALUES (%s, %s, %s, %s, %s, %s, %s, %s, 'running', now())
                       RETURNING *""",
                    (org["id"], kind, source, fmt, Path(path).name, m.model_dump_json(exclude_none=True, exclude_defaults=True), dry_run,
                     full))).fetchone()
                result = await dataimport.run_import(conn, org["id"], imp, Path(path), pack_keys)
                if not dry_run:
                    await audit.record(conn, org["id"], operator(), "import.done", imp["id"],
                                       {"kind": kind, "source": source, "full": full, **result.counts})
                return {"id": imp["id"], "counts": result.counts, "rejects": result.rejects}

    return asyncio.run(go())


def datapack_import(slug: str, path: str, keys_file: str | None = None, dry_run: bool = False,
                    url: str | None = None) -> dict:
    """Verifies a signed data pack against the appliance's trusted keys and imports it (plan 1.5)."""
    import tempfile

    from . import datapack

    keys = datapack.load_keys(keys_file or os.environ.get("FV_DATAPACK_KEYS_FILE"))
    with tempfile.TemporaryDirectory() as d:
        pack = datapack.verify(Path(path), keys, Path(d))
    return import_data(slug, pack.manifest["kind"], path, pack.manifest["pack"], None, dry_run, True, url, keys)


def support_bundle_cli(args: list[str], ask=input) -> int:
    from . import supportbundle
    from .settings import Settings

    out, rest = Path(args[0]), args[1:]
    logs: dict[str, Path] = {}
    envs: dict[str, Path] = {}
    yes = show_all = False
    while rest:
        flag = rest.pop(0)
        if flag in ("--logs", "--env") and rest:
            path = Path(rest.pop(0))
            if flag == "--logs":
                logs.update({f.stem: f for f in sorted(path.glob("*.log"))})
            else:
                envs[path.name] = path
        elif flag == "--yes":
            yes = True
        elif flag == "--print":
            show_all = True
        else:
            print(__doc__, file=sys.stderr)
            return 2
    if out.exists():
        print(f"refused: {out} exists", file=sys.stderr)
        return 1
    b = supportbundle.collect(Settings(), db_url=os.environ.get("FV_MIGRATE_DATABASE_URL"), logs=logs,
                              env_files=envs, release_manifest=os.environ.get("BIRDSEYE_RELEASE_MANIFEST"))
    print(supportbundle.preview(b, head=10 ** 9 if show_all else 15))
    if not yes and ask(f"Write {out}? [y/N] ").strip().lower() not in ("y", "yes"):
        print("nothing written")
        return 1
    m = supportbundle.write(b, out)
    print(f"wrote {out} ({len(m['files'])} files)")
    return 0


def main(argv: list[str] | None = None) -> int:
    args = sys.argv[1:] if argv is None else argv
    if args[:1] == ["migrate"]:
        migrate()
    elif args[:1] == ["seed-org"] and len(args) in (3, 4):
        print(seed_org(*args[1:]))
    elif args[:1] == ["require-dpop"] and len(args) == 3 and args[2] in ("on", "off"):
        require_dpop(args[1], args[2] == "on")
    elif args[:1] == ["allow-unattested"] and len(args) >= 4:
        allow_unattested(args[1], args[2], " ".join(args[3:]))
    elif args[:1] == ["rotate-receipt-key"] and len(args) == 2:
        print(rotate_receipt_key(args[1]))
    elif args[:1] == ["add-upload-key"] and len(args) == 3:
        print(add_upload_key(args[1], args[2]))
    elif args[:1] == ["create-upload-key"] and len(args) == 3:
        print(create_upload_key(args[1], args[2]))
    elif args[:1] == ["audit-verify"] and len(args) == 2:
        from . import tsa
        from .settings import Settings

        cert = tsa.cert_from_settings(Settings())
        der = cert.public_bytes(tsa.serialization.Encoding.DER) if cert else None
        n, problems = audit_verify(args[1], cert_der=der)
        for p in problems:
            print(p, file=sys.stderr)
        print(f"{n} events, {'BROKEN' if problems else 'intact'}")
        return 1 if problems else 0
    elif args[:1] == ["integrity"] and len(args) == 2:
        import json

        print(json.dumps(integrity(args[1]), indent=2))
    elif args[:1] == ["audit-anchor"] and len(args) == 2:
        import json

        print(json.dumps(audit_anchor(args[1])))
    elif args[:1] == ["tsa-init"] and len(args) == 2:
        from . import tsa

        key_path, cert_path = tsa.save(tsa.generate(), args[1])
        print(f"FV_TSA_KEY_FILE={key_path}\nFV_TSA_CERT_FILE={cert_path}")
    elif args[:1] == ["init-store"] and len(args) == 1:
        made = init_store()
        print(f"created {', '.join(made)}" if made else "buckets ready")
    elif args[:1] == ["work-function"] and len(args) >= 4:
        add_work_function(args[1], args[2], " ".join(args[3:]))
    elif args[:1] == ["work-function-hazards"] and len(args) == 4:
        set_work_function_hazards(args[1], args[2], [] if args[3] == "-" else [h for h in args[3].split(",") if h])
    elif args[:1] == ["territory"] and len(args) == 4:
        import json

        print(add_territory(args[1], args[2], json.loads(Path(args[3]).read_text())))
    elif args[:1] == ["access"] and len(args) in (5, 6):
        import json

        functions = [] if args[3] == "-" else [f for f in args[3].split(",") if f]
        territories = None if args[4] == "all" else [t for t in args[4].split(",") if t]
        print(json.dumps(set_access(args[1], args[2], functions, territories, args[5] if len(args) == 6 else None)))
    elif args[:1] == ["config-keygen"] and len(args) == 2:
        import json

        print(json.dumps(config_keygen(args[1])))
    elif args[:1] == ["config-key"] and len(args) == 3:
        print(add_config_key(args[1], args[2]))
    elif args[:1] == ["config-sign"] and len(args) == 7:
        import json

        print(config_sign(args[1], args[2], args[3], args[4], int(args[5]), json.loads(Path(args[6]).read_text())))
    elif args[:1] == ["config-import"] and len(args) == 3:
        import json

        from .config import ConfigError
        from .signing import SignatureError

        try:
            print(json.dumps(config_import(args[1], Path(args[2]).read_text())))
        except (ConfigError, SignatureError) as e:
            print(f"refused: {e}", file=sys.stderr)
            return 1
    elif args[:1] == ["import-assets"] and len(args) >= 5:
        import json

        from .dataimport import MappingError

        flags = set(args[5:])
        if flags - {"--dry-run", "--full"}:
            print(__doc__, file=sys.stderr)
            return 2
        try:
            out = import_data(args[1], "assets", args[2], args[3], json.loads(Path(args[4]).read_text()),
                              "--dry-run" in flags, "--full" in flags)
        except MappingError as e:
            print(f"refused: {e}", file=sys.stderr)
            return 1
        print(json.dumps(out, indent=2))
    elif args[:1] == ["import-data"] and len(args) >= 6 and args[2] in ("assets", "customer_counts", "critical_loads"):
        import json

        from .dataimport import MappingError

        flags = set(args[6:])
        if flags - {"--dry-run", "--full"}:
            print(__doc__, file=sys.stderr)
            return 2
        try:
            out = import_data(args[1], args[2], args[3], args[4], json.loads(Path(args[5]).read_text()),
                              "--dry-run" in flags, "--full" in flags)
        except MappingError as e:
            print(f"refused: {e}", file=sys.stderr)
            return 1
        print(json.dumps(out, indent=2))
    elif args[:1] in (["public-data-import"], ["public-data-fetch"]) and len(args) >= 2:
        import json
        import tempfile

        from . import publicdata
        from .dataimport import MappingError

        opts, rest, i = {}, [], 1
        while i < len(args):
            if args[i] in ("--states", "--year") and i + 1 < len(args):
                opts[args[i][2:]] = args[i + 1]
                i += 2
            else:
                rest.append(args[i])
                i += 1
        dry = "--dry-run" in rest
        rest = [a for a in rest if a != "--dry-run"]
        states = opts["states"].upper().split(",") if "states" in opts else None
        year = int(opts["year"]) if "year" in opts else None
        try:
            if args[0] == "public-data-import":
                if len(rest) != 3 or rest[1] not in publicdata.KINDS:
                    print(__doc__, file=sys.stderr)
                    return 2
                slug, kind, path = rest
                print(json.dumps(import_data(slug, kind, path, publicdata.KINDS[kind][0],
                                             {"states": states, "year": year}, dry), indent=2, default=str))
            else:
                if len(rest) != 1 or not states:
                    print(__doc__, file=sys.stderr)
                    return 2
                with tempfile.TemporaryDirectory(prefix="fv-public-") as d:
                    for kind, path in publicdata.fetch(states, Path(d)):
                        print(f"{kind}: {path.name}", file=sys.stderr)
                        out = import_data(rest[0], kind, str(path), publicdata.KINDS[kind][0],
                                          {"states": states}, dry)
                        print(json.dumps({"kind": kind, "file": path.name, **out}, indent=2, default=str))
        except MappingError as e:
            print(f"refused: {e}", file=sys.stderr)
            return 1
    elif args[:1] == ["datapack-import"] and len(args) in (3, 4):
        import json

        from .datapack import PackError

        if args[3:] not in ([], ["--dry-run"]):
            print(__doc__, file=sys.stderr)
            return 2
        try:
            print(json.dumps(datapack_import(args[1], args[2], dry_run=args[3:] == ["--dry-run"]), indent=2))
        except PackError as e:
            print(f"refused: {e}", file=sys.stderr)
            return 1
    elif args[:1] == ["datapack-build"] and len(args) == 5:
        import json

        from . import datapack

        meta = json.loads(Path(args[3]).read_text())
        print(json.dumps(datapack.build(args[1], args[4], data=Path(args[2]).read_bytes(), **meta), indent=2))
    elif args[:1] == ["backup-objects"] and len(args) in (2, 4) and args[2:3] in ([], ["--every"]):
        import json

        from . import objbackup

        if len(args) == 4:
            objbackup.loop(Path(args[1]), int(args[3]))
        client, buckets = objbackup.from_settings()
        print(json.dumps(objbackup.mirror(client, buckets, Path(args[1])), indent=2))
    elif args[:1] == ["ops-exporter"] and len(args) in (1, 3) and args[1:2] in ([], ["--port"]):
        from . import opsmetrics

        opsmetrics.serve(opsmetrics.from_env(), int(args[2]) if len(args) == 3 else 9188)
    elif args[:1] == ["restore-objects"] and len(args) == 2:
        import json

        from . import objbackup

        init_store()
        client, buckets = objbackup.from_settings()
        print(json.dumps(objbackup.restore(client, buckets, Path(args[1])), indent=2))
    elif args[:1] == ["support-bundle"] and len(args) >= 2:
        return support_bundle_cli(args[1:])
    elif args[:1] == ["licence-keygen"] and len(args) == 3:
        import json

        from cryptography.hazmat.primitives import serialization
        from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey

        from . import licence

        key = Ed25519PrivateKey.generate()
        pem = key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                                serialization.NoEncryption())
        out = Path(args[1])
        out.touch(mode=0o600, exist_ok=False)
        out.write_bytes(pem)
        jwk = licence.jwk_of(key.public_key())
        Path(args[2]).write_text(json.dumps({"keys": [{**jwk, "kid": licence.thumbprint(jwk)}]}, indent=2))
        print(licence.thumbprint(jwk))
    elif args[:1] == ["licence-sign"] and len(args) == 4:
        import json

        from . import licence

        try:
            doc = licence.sign(args[1], json.loads(Path(args[2]).read_text()))
        except licence.LicenceError as e:
            print(f"refused: {e}", file=sys.stderr)
            return 1
        Path(args[3]).write_text(json.dumps(doc, indent=2))
        print(doc["licence"]["id"])
    elif args[:1] == ["licence-check"] and len(args) <= 2:
        import json

        from . import licence
        from .settings import Settings

        s = Settings()
        if args[1:]:
            s = s.model_copy(update={"licence_file": args[1]})
        st = licence.current(s)
        print(json.dumps({**st.render(), "reason": st.reason}, indent=2))
        return 0 if st.state in ("valid", "expiring") else 1
    elif args[:1] == ["import-osm"] and len(args) >= 3:
        import json

        from .dataimport import MappingError

        flags = set(args[3:])
        if flags - {"--dry-run", "--full"}:
            print(__doc__, file=sys.stderr)
            return 2
        try:
            out = import_data(args[1], "assets", args[2], "osm", None, "--dry-run" in flags, "--full" in flags)
        except MappingError as e:
            print(f"refused: {e}", file=sys.stderr)
            return 1
        print(json.dumps(out, indent=2))
    elif args[:1] == ["pipeline-stats"] and len(args) <= 3:
        import json

        rest = args[1:]
        hours = int(rest.pop()) if rest and rest[-1].isdigit() else 24
        print(json.dumps(pipeline_stats(rest[0] if rest else None, hours), indent=2))
    elif args[:1] == ["reembed"] and len(args) <= 3:
        import json

        rest = [a for a in args[1:] if a != "--prune"]
        if len(rest) > 1 or any(a.startswith("-") for a in rest):
            print(__doc__, file=sys.stderr)
            return 2
        print(json.dumps(reembed(rest[0] if rest else None, prune="--prune" in args)))
    elif args[:1] == ["support-list"] and len(args) in (2, 3):
        import json

        print(json.dumps(support_list(*args[1:]), indent=2))
    elif args[:1] == ["support-reply"] and len(args) >= 4:
        support_reply(args[1], args[2], " ".join(args[3:]))
    else:
        print(__doc__, file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
