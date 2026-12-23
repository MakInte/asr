"""The evidence pack per work order (plan 5.3, X14): built from a recorded session, its report, the fault it
became, before/after photos and a sign-off; checked by the stand-alone verifier, which catches an edited
file. All data synthetic."""

from __future__ import annotations

import hashlib
import io
import json
import uuid
import zipfile
from pathlib import Path

import psycopg
import pytest
from fastapi.testclient import TestClient

from fieldvoice_api import admin, tsa
from fieldvoice_api.auth import StaticKeySource
from fieldvoice_api.digest import jcs
from fieldvoice_api.main import create_app
from fieldvoice_api.store import MemoryStore

from .conftest import (ORG_CLAIMS, Caller, events_ndjson, flac, jwks, make_settings, manifest, photo_put,
                       sign_reenergize)
from .test_anchoring import load_verifier, slug_of, tsa_jwk
from .test_api import finalize, open_session, put_chunk, put_events
from .test_reports import confirm, result

verifier = load_verifier()
CHICAGO = (-87.6298, 41.8781)  # the hazard-pin fixture's point


@pytest.fixture(scope="module")
def org_x(pg):
    """An org of its own, new each session, so the pack holds only this test's objects."""
    slug = f"org-x-{uuid.uuid4().hex[:8]}"
    ORG_CLAIMS["X"] = {slug: {"id": f"kc-{slug}"}}
    org = admin.seed_org(slug, "Org X", f"kc-{slug}", url=pg["migrate"])
    admin.require_dpop(slug, False, url=pg["migrate"])
    yield org
    del ORG_CLAIMS["X"]


@pytest.fixture(scope="module")
def xclient(pg, store, pushes, tmp_path_factory, org_x):
    """The app with the stub report endpoint and a local TSA, so the pack's checkpoints are time-stamped."""
    key, cert = tsa.save(tsa.generate(), tmp_path_factory.mktemp("tsa"))
    app = create_app(make_settings(pg, stub_reports=True, tsa_key_file=str(key), tsa_cert_file=str(cert)),
                     store=store, keys=StaticKeySource(jwks()), push=pushes)
    with TestClient(app) as c:
        yield c


@pytest.fixture(scope="module")
def work_order(xclient, pg):
    """A worker records a hazard, confirms the report it makes, photographs the fault before and after and
    signs it safe to re-energize; a supervisor puts the fault on a work order."""
    c = xclient
    worker, boss = Caller(c, org="X"), Caller(c, org="X", roles=("supervisor",))
    sid, opened, r = open_session(worker)
    assert r.status_code == 201, r.text
    chunks = [flac("x1"), flac("x2")]
    for i, data in enumerate(chunks, start=1):
        assert put_chunk(worker, sid, i, data).status_code == 201
    assert put_events(worker, sid, 1, events_ndjson()).status_code == 201
    fin = finalize(worker, sid, manifest(opened, chunks, events_ndjson()))
    assert fin.status_code == 200, fin.text
    r = result(worker, sid, "hazard-pin")
    assert r.status_code == 200, r.text
    report = r.json()["reports"][0]
    assert confirm(worker, report["id"], report["version"]).status_code == 200
    with psycopg.connect(pg["super"]) as su:
        flag_id = su.execute("SELECT id FROM app.hazard_flag WHERE report_id = %s", (report["id"],)).fetchone()[0]
    device = worker.enrol()
    photos = [photo_put(worker, device, flag_id=flag_id, kind=k, where=CHICAGO) for k in ("before", "after")]
    assert all(p.status_code == 201 for p in photos), [p.text for p in photos]
    signed = sign_reenergize(worker, flag_id, where=CHICAGO)
    assert signed.status_code == 201, signed.text
    wo = c.post("/api/v1/work-orders", headers=boss.read, json={"flag_ids": [flag_id]})
    assert wo.status_code == 201, wo.text
    return {"id": wo.json()["id"], "sid": sid, "report": report["id"], "flag": flag_id, "chunks": chunks,
            "photos": [p.json()["id"] for p in photos], "sign_off": signed.json()["id"],
            "receipt": fin.json()["receipt"], "worker": worker, "boss": boss}


def pack_of(client, caller, wo_id: str):
    return client.get(f"/api/v1/work-orders/{wo_id}/evidence-pack", headers=caller.read)


def check(tmp_path: Path, data: bytes, *extra: str) -> tuple[int, str]:
    (tmp_path / "pack.zip").write_bytes(data)
    out = io.StringIO()
    return verifier.main(["pack", str(tmp_path / "pack.zip"), *extra], out=out), out.getvalue()


def rezip(data: bytes, change) -> bytes:
    """The pack with [change](name, bytes) -> bytes | None applied to each file (None drops it)."""
    src, buf = zipfile.ZipFile(io.BytesIO(data)), io.BytesIO()
    with zipfile.ZipFile(buf, "w") as dst:
        for info in src.infolist():
            new = change(info.filename, src.read(info))
            if new is not None:
                dst.writestr(info, new)
    return buf.getvalue()


def test_the_pack_holds_the_work_orders_evidence_and_verifies(xclient, pg, org_x, work_order, superuser,
                                                              tmp_path):
    wo, boss = work_order, work_order["boss"]
    auditor = Caller(xclient, org="X", roles=("auditor",))
    r = pack_of(xclient, auditor, wo["id"])
    assert r.status_code == 200, r.text
    assert r.headers["content-type"] == "application/zip" and r.headers["cache-control"] == "no-store"
    assert f'evidence-{wo["id"]}-' in r.headers["content-disposition"]
    z = zipfile.ZipFile(io.BytesIO(r.content))
    names = set(z.namelist())
    sid = wo["sid"]
    for name in ("work_order.json", f"faults/{wo['flag']}.json", f"reports/{wo['report']}.json",
                 f"sessions/{sid}/session.json", f"sessions/{sid}/receipt.jws", f"sessions/{sid}/transcript.json",
                 f"sessions/{sid}/audio/00001.flac", f"sessions/{sid}/audio/00002.flac",
                 f"sign_offs/{wo['sign_off']}.json", "audit/events.jsonl", "audit/proofs.json",
                 "audit/checkpoints.json", "audit/tsa.pem", "manifest.json", "manifest.jws",
                 *(f"photos/{p}.json" for p in wo["photos"]), *(f"photos/{p}.jpg" for p in wo["photos"])):
        assert name in names, name
    # The audio is what the phone sent; the receipt is signed over the same fields the phone got.
    assert [z.read(f"sessions/{sid}/audio/{i:05d}.flac") for i in (1, 2)] == wo["chunks"]
    _, payload, _ = z.read(f"sessions/{sid}/receipt.jws").decode().split(".")
    signed = json.loads(verifier.b64u(payload))
    assert signed == {k: v for k, v in wo["receipt"].items() if k not in ("jws", "endorsements")}
    m = json.loads(z.read("manifest.json"))
    assert m["work_order_id"] == wo["id"] and m["org_id"] == str(org_x)
    assert "evidence_pack.made" not in z.read("audit/events.jsonl").decode()   # made after the pack's events

    code, out = check(tmp_path, r.content)
    assert code == 0, out
    for said in (f"session {sid}: manifest, receipt and 2 audio chunk(s) agree", "files match the manifest",
                 "image, device-signed manifest and audit event agree", "revision(s) match the audit log",
                 f"sign-off {wo['sign_off']}: logged", "creation logged", "is in its checkpoint",
                 "time-stamped", "no anchor file yet", "PASSED"):
        assert said in out, (said, out)

    # The pack's making is audited with its manifest digest; with the full export the verifier finds it.
    made = superuser.execute("SELECT detail FROM app.audit_event WHERE org_id = %s AND action = "
                             "'evidence_pack.made' AND subject = %s", (org_x, wo["id"])).fetchall()
    assert made and made[-1][0]["manifest_sha256"] == hashlib.sha256(z.read("manifest.json")).hexdigest()
    lines = xclient.get("/api/v1/audit/events", headers=auditor.read, params={"limit": 10000}).text
    (tmp_path / "events.jsonl").write_text(lines)
    code, out = check(tmp_path, r.content, "--events", str(tmp_path / "events.jsonl"))
    assert code == 0 and "the audit log records this pack being made" in out, out

    # A pinned org key that isn't the signer's fails; the right one passes.
    (tmp_path / "k.json").write_text(json.dumps(m["org_keys"][-1]["jwk"]))
    assert check(tmp_path, r.content, "--org-key", str(tmp_path / "k.json"))[0] == 0
    (tmp_path / "other.json").write_text(json.dumps(tsa_jwk()))
    code, out = check(tmp_path, r.content, "--org-key", str(tmp_path / "other.json"))
    assert code == 1 and "not a pinned org key" in out

    # Supervisors may make one too; field workers may not, nor anyone for a work order that isn't there.
    assert pack_of(xclient, boss, wo["id"]).status_code == 200
    assert pack_of(xclient, wo["worker"], wo["id"]).status_code == 403
    assert pack_of(xclient, auditor, "wo_" + "0" * 32).status_code == 404
    assert pack_of(xclient, auditor, "not-a-work-order").status_code == 400
    # Another org's auditor sees no such work order.
    assert pack_of(xclient, Caller(xclient, org="A", roles=("auditor",)), wo["id"]).status_code == 404
    # The appliance's own check still passes after the pack's checkpoint.
    assert admin.audit_verify(slug_of(org_x, pg), objects=MemoryStore(), url=pg["migrate"])[1] == []


def test_an_edited_pack_fails(xclient, work_order, tmp_path):
    wo = work_order
    data = pack_of(xclient, Caller(xclient, org="X", roles=("auditor",)), wo["id"]).content
    sid = wo["sid"]
    photo = f"photos/{wo['photos'][0]}.jpg"

    # A swapped photo: its digest no longer matches the manifest.
    code, out = check(tmp_path, rezip(data, lambda n, b: b[:-3] + b"\x00\xff\xd9" if n == photo else b))
    assert code == 1 and f"{photo} was changed" in out and "the image doesn't match its digest" in out, out

    # Audio swapped and the manifest re-listed to match: the manifest's signature no longer holds.
    def swap_audio(n, b):
        if n == f"sessions/{sid}/audio/00001.flac":
            return flac("forged")
        return b
    forged = rezip(data, swap_audio)
    z = zipfile.ZipFile(io.BytesIO(forged))
    m = json.loads(z.read("manifest.json"))
    for f in m["files"]:
        if f["path"] == f"sessions/{sid}/audio/00001.flac":
            f.update(sha256=hashlib.sha256(flac("forged")).hexdigest(), bytes=len(flac("forged")))
    forged = rezip(forged, lambda n, b: jcs(m) if n == "manifest.json" else b)
    code, out = check(tmp_path, forged)
    assert code == 1 and "manifest.jws signs other content than manifest.json" in out, out

    # A file slipped in, or one removed.
    extra = io.BytesIO(data)
    with zipfile.ZipFile(extra, "a") as z:
        z.writestr("notes.txt", b"added later")
    code, out = check(tmp_path, extra.getvalue())
    assert code == 1 and "notes.txt is in the zip but not in the manifest" in out
    code, out = check(tmp_path, rezip(data, lambda n, b: None if n == f"sign_offs/{wo['sign_off']}.json" else b))
    assert code == 1 and "is in the manifest but not in the zip" in out

    # An audit event edited inside the pack: its hash and proof no longer hold.
    def edit_event(n, b):
        if n != "audit/events.jsonl":
            return b
        rows = [json.loads(x) for x in b.decode().splitlines()]
        rows[0]["detail"] = {**(rows[0]["detail"] or {}), "edited": True}
        return "".join(json.dumps(x) + "\n" for x in rows).encode()
    code, out = check(tmp_path, rezip(data, edit_event))
    assert code == 1 and "it was changed after it was written" in out, out

    # Not a pack at all.
    (tmp_path / "x.zip").write_bytes(b"not a zip")
    assert verifier.main(["pack", str(tmp_path / "x.zip")], out=io.StringIO()) == 2



def test_dispatch_messages_about_the_fault_go_in_the_pack(xclient, work_order, superuser, tmp_path):
    """T7.16: a message that refers to the work order's fault is in the pack with its receipts, its sending
    and acknowledgment are among the pack's audit events, and the pack still verifies."""
    from .test_scouterstate import uid_of
    wo, boss, worker = work_order, work_order["boss"], work_order["worker"]
    device = worker.enrol()
    uid = uid_of(superuser, device)
    r = xclient.post("/api/v1/messages", headers=boss.read,
                     json={"to_user_ids": [uid], "text": "Hold at the pole until the crew arrives",
                           "priority": "urgent", "refs": {"flag_id": wo["flag"]}})
    assert r.status_code == 201, r.text
    mid = r.json()["id"]
    ack = xclient.post(f"/api/v1/messages/{mid}/receipts", headers=worker.read,
                       json={"device_id": device, "acknowledged_at": "2026-01-01T00:00:00Z", "ack_via": "voice"})
    assert ack.status_code == 200, ack.text
    # An unrelated message stays out.
    other = xclient.post("/api/v1/messages", headers=boss.read, json={"to_user_ids": [uid], "text": "Lunch?"})
    assert other.status_code == 201, other.text

    pack = pack_of(xclient, Caller(xclient, org="X", roles=("auditor",)), wo["id"])
    assert pack.status_code == 200, pack.text
    z = zipfile.ZipFile(io.BytesIO(pack.content))
    assert f"messages/{other.json()['id']}.json" not in z.namelist()
    held = json.loads(z.read(f"messages/{mid}.json"))
    assert held["message"]["text"] == "Hold at the pole until the crew arrives"
    assert "idempotency_key" not in held["message"] and "request_sha256" not in held["message"]
    assert [x["acknowledged_at"] is not None for x in held["receipts"]] == [True]
    events = z.read("audit/events.jsonl").decode()
    assert '"message.sent"' in events and '"message.acknowledged"' in events
    code, out = check(tmp_path, pack.content)
    assert code == 0, out


def test_the_faults_grouped_with_the_work_orders_go_in_the_pack(xclient, work_order, tmp_path):
    """T7.21: a second report of the same hazard, grouped under the work order's fault, is in the pack with
    its own history, and the group with its link; the pack still verifies."""
    wo, boss, worker = work_order, work_order["boss"], work_order["worker"]
    r = xclient.post("/api/v1/hazard-flags", headers=worker.read, json={
        "hazard_type": "wire_down", "severity": "high", "confirm_new": True,
        "point": {"type": "Point", "coordinates": [CHICAGO[0] + 0.0001, CHICAGO[1]]}})
    assert r.status_code == 201, r.text
    second = r.json()["id"]
    r = xclient.post("/api/v1/fault-links", headers=boss.read, json={"a": wo["flag"], "b": second, "kind": "duplicate"})
    assert r.status_code == 201, r.text
    gid = xclient.get(f"/api/v1/hazard-flags/{second}", headers=worker.read).json()["group_id"]
    assert gid

    pack = pack_of(xclient, Caller(xclient, org="X", roles=("auditor",)), wo["id"])
    assert pack.status_code == 200, pack.text
    z = zipfile.ZipFile(io.BytesIO(pack.content))
    held = json.loads(z.read(f"faults/{second}.json"))
    assert held["fault"]["duplicate_of"] == wo["flag"] and [x["to_status"] for x in held["revisions"]] == [
        "reported", "duplicate"]
    group = json.loads(z.read(f"groups/{gid}.json"))
    assert group["group"]["primary_flag_id"] == wo["flag"] and [x["id"] for x in group["links"]] == [r.json()["id"]]
    assert '"fault_group.made"' in z.read("audit/events.jsonl").decode()
    code, out = check(tmp_path, pack.content)
    assert code == 0, out
