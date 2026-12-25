"""Local audit anchoring (plan 5.4): checkpoints, time-stamps, daily anchor files, SIEM export, and the
stand-alone verifier catching a rewrite of a past event. All data synthetic."""

from __future__ import annotations

import asyncio
import base64
import hashlib
import importlib.util
import io
import json
import socket
import threading
import uuid
from datetime import UTC, datetime
from pathlib import Path

import psycopg
import pytest
from psycopg.types.json import Jsonb

from fieldvoice_api import admin, anchoring, audit, jobqueue, tsa
from fieldvoice_api.db import Database
from fieldvoice_api.store import MemoryStore

from .conftest import ORG_CLAIMS, Caller, make_settings

ROOT = Path(__file__).resolve().parents[3]
AUDIT = "/api/v1/audit"


def load_verifier():
    spec = importlib.util.spec_from_file_location("birdseye_verify", ROOT / "tools" / "birdseye-verify.py")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


verifier = load_verifier()


def verify(tmp_path: Path, events: str, anchors: list[str], *extra: str) -> tuple[int, str]:
    (tmp_path / "events.jsonl").write_text(events)
    args = ["audit", "--events", str(tmp_path / "events.jsonl")]
    for i, a in enumerate(anchors):
        (tmp_path / f"a{i}.jws").write_text(a)
        args += ["--anchor", str(tmp_path / f"a{i}.jws")]
    out = io.StringIO()
    return verifier.main(args + list(extra), out=out), out.getvalue()


# ---- Merkle tree -------------------------------------------------------------------------------------


def test_the_merkle_tree_is_rfc_6962():
    # The certificate-transparency test vector: eight leaves of data, root of the whole tree.
    leaves = [b"", b"\x00", b"\x10", b"\x20\x21", b"\x30\x31", b"\x40\x41\x42\x43",
              b"\x50\x51\x52\x53\x54\x55\x56\x57", bytes(range(0x60, 0x70))]
    assert anchoring.merkle_root(leaves).hex() == "5dc9da79a70659a9ad559cb701ded9a2ab9d823aad2f4960cfe370eff4604328"
    assert anchoring.merkle_root([]) == hashlib.sha256(b"").digest()
    for n in range(1, 20):
        hs = [hashlib.sha256(bytes([i])).digest() for i in range(n)]
        root = anchoring.merkle_root(hs)
        assert verifier.merkle_root(hs) == root
        for i in range(n):
            proof = anchoring.inclusion_proof(i, hs)
            assert anchoring.root_from_proof(hs[i], i, n, proof) == root
            assert verifier.root_from_proof(hs[i], i, n, proof) == root
        if n > 1:
            assert anchoring.root_from_proof(hs[1], 0, n, anchoring.inclusion_proof(0, hs)) != root


# ---- the org and its people --------------------------------------------------------------------------


@pytest.fixture(scope="module")
def org_k(pg):
    """An org of its own, new each session: the tamper test rewrites its chain, and the test database may be
    reused from an earlier run."""
    slug = f"org-k-{uuid.uuid4().hex[:8]}"
    ORG_CLAIMS["K"] = {slug: {"id": f"kc-{slug}"}}
    org = admin.seed_org(slug, "Org K", f"kc-{slug}", url=pg["migrate"])
    admin.require_dpop(slug, False, url=pg["migrate"])
    yield org
    ORG_CLAIMS["K"] = {"org-k": {"id": "kc-org-k"}}


@pytest.fixture(scope="module")
def tsa_files(tmp_path_factory):
    d = tmp_path_factory.mktemp("tsa")
    key, cert = tsa.save(tsa.generate(), d)
    return str(key), str(cert)


@pytest.fixture
def people(client, org_k):
    auditor, admin_, boss, worker = (Caller(client, org="K", roles=(r,))
                                     for r in ("auditor", "admin", "supervisor", "field_worker"))
    for c in (auditor, admin_, boss, worker):
        assert client.get("/api/v1/config", headers=c.read).status_code == 200
    return auditor, admin_, boss, worker


class FakeSmtp:
    sent: list = []

    def __init__(self, host, port, timeout=None):
        self.host, self.port = host, port

    def __enter__(self):
        return self

    def __exit__(self, *a):
        return False

    def send_message(self, msg):
        FakeSmtp.sent.append((self.host, self.port, msg))


def run_jobs(pg, store, settings, *calls):
    async def go():
        db = Database(pg["app"])
        await db.open()
        jobqueue.bind(jobqueue.Resources(db, store, settings))
        try:
            for fn, kw in calls:
                await fn(**kw)
        finally:
            jobqueue.bind(None)
            await db.close()

    asyncio.run(go())


def export(client, caller, **params) -> str:
    r = client.get(f"{AUDIT}/events", headers=caller.read, params={"limit": 10000, **params})
    assert r.status_code == 200, r.text
    return r.text


# ---- checkpoints, anchor files, export ---------------------------------------------------------------


def test_checkpoints_and_a_daily_anchor_verify(client, pg, store, org_k, people, tsa_files, superuser, tmp_path,
                                               monkeypatch):
    auditor, admin_, boss, worker = people
    settings = make_settings(pg, tsa_key_file=tsa_files[0], tsa_cert_file=tsa_files[1], smtp_host="mail.utility.test",
                             smtp_port=2525, anchor_mail_to="records@utility.test")
    org = str(org_k)
    run_jobs(pg, store, settings, (anchoring.audit_checkpoint, {"org_id": org}))
    run_jobs(pg, store, settings, (anchoring.audit_checkpoint, {"org_id": org}))   # nothing new: no checkpoint
    Caller(client, org="K").enrol()                                                # more events
    run_jobs(pg, store, settings, (anchoring.audit_checkpoint, {"org_id": org}))
    cps = superuser.execute("SELECT seq, first_seq, last_seq, tst IS NOT NULL FROM app.audit_checkpoint "
                            "WHERE org_id = %s ORDER BY seq", (org,)).fetchall()
    assert [c[0] for c in cps] == [1, 2] and cps[0][1] == 1 and cps[1][1] == cps[0][2] + 1 and all(c[3] for c in cps)

    # The periodic fan-out queues one checkpoint job per org.
    ts = int(datetime.now(UTC).timestamp()) + 7200
    run_jobs(pg, store, settings, (anchoring.audit_checkpoints, {"timestamp": ts}))
    queued = superuser.execute("SELECT args->>'org_id' FROM jobs.procrastinate_jobs WHERE task_name = "
                               "'fv:audit_checkpoint' AND queueing_lock = %s", (f"checkpoint:{org}:{ts}",)).fetchall()
    assert queued == [(org,)]

    # Today's anchor file: signed, kept in the evidence bucket, mailed through the utility's relay.
    today = datetime.now(UTC).date()
    evidence = MemoryStore()
    FakeSmtp.sent.clear()
    monkeypatch.setattr(anchoring.smtplib, "SMTP", FakeSmtp)
    run_jobs(pg, store, settings, (anchoring.audit_anchor_day, {"org_id": org, "day": today.isoformat(),
                                                                "evidence": evidence}))
    run_jobs(pg, store, settings, (anchoring.audit_anchor_day, {"org_id": org, "day": today.isoformat(),
                                                                "evidence": evidence}))   # once only
    kept = asyncio.run(evidence.get(anchoring.anchor_key(org, today))).decode()
    assert len(FakeSmtp.sent) == 1
    host, port, msg = FakeSmtp.sent[0]
    assert (host, port, msg["To"]) == ("mail.utility.test", 2525, "records@utility.test")
    attached = next(msg.iter_attachments())
    assert attached.get_content().decode() == kept
    actions = [r[0] for r in superuser.execute("SELECT action FROM app.audit_event WHERE org_id = %s", (org,))]
    assert actions.count("audit.anchor_made") == 1 and actions.count("audit.anchor_mailed") == 1

    # The records officer's view: admins and auditors only.
    for c in (boss, worker):
        assert client.get(f"{AUDIT}/checkpoints", headers=c.read).status_code == 403
        assert client.get(f"{AUDIT}/events", headers=c.read).status_code == 403
    monkeypatch.setattr(client.app.state.settings, "tsa_cert_file", tsa_files[1])
    got = client.get(f"{AUDIT}/checkpoints", headers=auditor.read).json()
    assert [c["seq"] for c in got["checkpoints"]] == [1, 2] and got["tsa_certificate"].startswith("-----BEGIN")
    assert [c["seq"] for c in client.get(f"{AUDIT}/checkpoints", headers=admin_.read,
                                         params={"after_seq": 1}).json()["checkpoints"]] == [2]
    newest = lambda **q: [c["seq"] for c in client.get(f"{AUDIT}/checkpoints", headers=auditor.read,  # noqa: E731
                                                       params={"order": "desc", **q}).json()["checkpoints"]]
    assert newest() == [2, 1] and newest(limit=1) == [2] and newest(before_seq=2) == [1]
    assert client.get(f"{AUDIT}/checkpoints", headers=auditor.read, params={"order": "up"}).status_code == 400
    listed = client.get(f"{AUDIT}/anchors", headers=auditor.read).json()["anchors"]
    assert listed[0]["day"] == today.isoformat() and listed[0]["checkpoints"] == 2
    r = client.get(f"{AUDIT}/anchors/{today.isoformat()}", headers=auditor.read)
    assert r.status_code == 200 and r.headers["content-type"] == "application/jose" and r.text == kept
    assert client.get(f"{AUDIT}/anchors/2001-01-01", headers=auditor.read).status_code == 404
    assert client.get(f"{AUDIT}/anchors/not-a-day", headers=auditor.read).status_code == 400

    # Each checkpoint's token is the TSA's over the checkpoint's hash.
    cert_der = tsa.load(*tsa_files).cert_der
    for c in got["checkpoints"]:
        tsa.verify(base64.b64decode(c["tst"]), bytes.fromhex(c["hash"]), cert_der)

    # The export: JSON lines (what the verifier reads) or RFC 5424 syslog.
    lines = export(client, auditor)
    events = [json.loads(x) for x in lines.splitlines()]
    assert [e["seq"] for e in events] == list(range(1, len(events) + 1))
    r = client.get(f"{AUDIT}/events", headers=auditor.read, params={"after_seq": 2, "limit": 3, "format": "syslog"})
    assert r.headers["fv-last-seq"] == "5" and r.headers["content-type"].startswith("text/plain")
    first = r.text.splitlines()[0]
    assert first.startswith("<110>1 ") and " birdseye - " in first and json.loads(first.split(" - ", 2)[2])["seq"] == 3
    exported = superuser.execute("SELECT count(*) FROM app.audit_event WHERE org_id = %s AND action = "
                                 "'audit.exported'", (org,)).fetchone()[0]
    assert exported == 1   # one an hour per caller, not one per poll

    # Away from the appliance: the export and the file agree.
    code, out = verify(tmp_path, lines, [kept], "--tsa-cert", tsa_files[1])
    assert code == 0, out
    assert "checkpoint 1 (events 1.." in out and "time-stamped" in out and "PASSED" in out
    assert admin.audit_verify(slug_of(org_k, pg), objects=MemoryStore(), url=pg["migrate"], cert_der=cert_der)[1] == []

    # A file someone edited no longer verifies; nor does one checked against another TSA.
    h, p, s = kept.split(".")
    payload = json.loads(base64.urlsafe_b64decode(p + "=="))
    payload["checkpoints"][0]["merkle_root"] = "00" * 32
    forged = f"{h}.{base64.urlsafe_b64encode(json.dumps(payload).encode()).rstrip(b'=').decode()}.{s}"
    code, out = verify(tmp_path, lines, [forged])
    assert code == 1 and "signature does not verify" in out
    other = tmp_path / "other.pem"
    other.write_text(tsa.generate().cert_pem)
    code, out = verify(tmp_path, lines, [kept], "--tsa-cert", str(other))
    assert code == 1 and "another TSA certificate" in out
    # A pinned org key that isn't the signer's.
    (tmp_path / "k.json").write_text(json.dumps(tsa_jwk()))
    code, out = verify(tmp_path, lines, [kept], "--org-key", str(tmp_path / "k.json"))
    assert code == 1 and "not a pinned org key" in out


def slug_of(org, pg) -> str:
    with psycopg.connect(pg["super"]) as conn:
        return conn.execute("SELECT slug FROM app.org WHERE id = %s", (org,)).fetchone()[0]


def tsa_jwk():
    from cryptography.hazmat.primitives.asymmetric import ec

    from fieldvoice_api.signing import jwk_of

    return jwk_of(ec.generate_private_key(ec.SECP256R1()).public_key())


def test_checkpoints_and_anchor_files_are_append_only(pg, org_k):
    with psycopg.connect(pg["migrate"]) as conn:
        for sql in ("UPDATE app.audit_checkpoint SET at = now()", "DELETE FROM app.audit_anchor_file",
                    "TRUNCATE app.audit_checkpoint"):
            with pytest.raises(psycopg.errors.InsufficientPrivilege), conn.transaction():
                conn.execute("SET LOCAL ROLE fv_owner")
                conn.execute(sql)


# ---- SIEM push ---------------------------------------------------------------------------------------


def collector():
    """A syslog collector on loopback: TCP with octet counting."""
    srv = socket.create_server(("127.0.0.1", 0))
    got: list[str] = []

    def serve():
        while True:
            try:
                conn, _ = srv.accept()
            except OSError:
                return
            buf = b""
            with conn:
                while chunk := conn.recv(65536):
                    buf += chunk
            while buf:
                n, _, rest = buf.partition(b" ")
                got.append(rest[:int(n)].decode())
                buf = rest[int(n):]

    threading.Thread(target=serve, daemon=True).start()
    return srv, got


def test_siem_push_sends_each_event_once_and_retries_after_a_failure(pg, org_k, people):
    org = str(org_k)
    srv, got = collector()
    port = srv.getsockname()[1]

    async def push(target):
        db = Database(pg["app"])
        await db.open()
        try:
            async with db.tx(org) as conn:
                return await anchoring.siem_push(conn, org, target, "birdseye-1", batch=100000)
        finally:
            await db.close()

    closed = socket.create_server(("127.0.0.1", 0))
    dead = closed.getsockname()[1]
    closed.close()
    with pytest.raises(OSError):
        asyncio.run(push(f"tcp://127.0.0.1:{dead}"))   # the collector is down: the cursor stays
    n = asyncio.run(push(f"tcp://127.0.0.1:{port}"))
    assert n > 0
    assert asyncio.run(push(f"tcp://127.0.0.1:{port}")) == 0
    srv.close()
    for _ in range(50):
        if len(got) >= n:
            break
        threading.Event().wait(0.05)
    assert len(got) == n and all(g.startswith("<110>1 ") and " birdseye-1 birdseye - " in g for g in got)
    assert [json.loads(g.split(" - ", 2)[2])["seq"] for g in got] == list(range(1, n + 1))
    with pytest.raises(ValueError):
        anchoring.parse_target("http://siem.utility.test:514")


# ---- the tamper test (last: it rewrites org K's chain) -----------------------------------------------


def test_a_rewritten_past_event_is_caught_by_the_verifier(client, pg, org_k, people, tsa_files, superuser, tmp_path):
    """SRV-SEC-5's done-when: someone with superuser access rewrites a past audit row and re-hashes every
    event after it so the chain itself is intact again. The anchor file the records officer kept catches it."""
    auditor = people[0]
    org = str(org_k)
    today = datetime.now(UTC).date()
    kept = client.get(f"{AUDIT}/anchors/{today.isoformat()}", headers=auditor.read).text
    assert verify(tmp_path, export(client, auditor), [kept], "--tsa-cert", tsa_files[1])[0] == 0

    rows = superuser.execute("SELECT seq, at, actor, action, subject, detail, prev_hash, hash FROM app.audit_event "
                             "WHERE org_id = %s ORDER BY seq", (org,)).fetchall()
    victim = next(r for r in rows if r[3] == "org.require_dpop")
    superuser.execute("ALTER TABLE app.audit_event DISABLE TRIGGER append_only")
    try:
        prev = bytes(rows[victim[0] - 2][7]) if victim[0] > 1 else audit.GENESIS
        for seq, at, actor, action, subject, detail, _, _ in rows[victim[0] - 1:]:
            if seq == victim[0]:
                detail = {**detail, "on": not detail.get("on")}   # the lie
            h = audit.event_hash(prev, org, seq, at, actor, action, subject, detail)
            superuser.execute("UPDATE app.audit_event SET detail = %s, prev_hash = %s, hash = %s "
                              "WHERE org_id = %s AND seq = %s", (Jsonb(detail), prev, h, org, seq))
            prev = h
    finally:
        superuser.execute("ALTER TABLE app.audit_event ENABLE TRIGGER append_only")

    # The chain alone now looks fine ...
    rewritten = export(client, auditor)
    code, out = verify(tmp_path, rewritten, [])
    assert code == 0 and "unbroken hash chain" in out
    # ... but not against the checkpoints in the anchor file, nor those in the database.
    code, out = verify(tmp_path, rewritten, [kept], "--tsa-cert", tsa_files[1])
    assert code == 1, out
    assert "checkpoint 1: the chain's hash at event" in out and "events were rewritten" in out
    _, problems = admin.audit_verify(slug_of(org_k, pg), objects=MemoryStore(), url=pg["migrate"])
    assert problems and all("checkpoint" in p and "rewritten" in p for p in problems), problems
