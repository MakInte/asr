"""Photos (plan 3.4), in their own org (org-h) because one test turns after_photo_required off. All synthetic."""

from __future__ import annotations

import base64
import json
import random
import time

import pytest

from fieldvoice_api import admin

from .conftest import Caller, allow_shift_trail, jpeg, photo_put, set_tenant, ulid
from .test_api import conforms, open_session
from .test_crewalerts import at


@pytest.fixture(scope="module")
def org_h(pg):
    org = admin.seed_org("org-h", "Org H", "kc-org-h", url=pg["migrate"])
    admin.require_dpop("org-h", False, url=pg["migrate"])
    allow_shift_trail("org-h", pg["migrate"])
    return org


@pytest.fixture(scope="module")
def tenant_config(pg, org_h):
    """Imports org-h's tenant layer as the newest version, keeping the settings it doesn't name."""

    def set_(settings: dict) -> None:
        set_tenant("org-h", pg["migrate"], settings)

    set_({"after_photo_required": True})
    return set_


def spot() -> tuple[float, float]:
    return round(random.uniform(-120, -75), 5), round(random.uniform(30, 47), 5)


def fault(c: Caller, where) -> dict:
    r = c.client.post("/api/v1/hazard-flags", headers=c.read, json={
        "hazard_type": "tree_on_line", "severity": "high", "point": {"type": "Point", "coordinates": list(where)},
        "confirm_new": True})
    assert r.status_code == 201, r.text
    return r.json()


def move(c: Caller, flag: dict, to: str):
    return c.client.post(f"/api/v1/hazard-flags/{flag['id']}/transitions",
                         headers={**c.read, "If-Match": f'"{flag["version"]}"'}, json={"to": to})


def test_a_photo_is_stored_encrypted_and_its_time_and_place_come_from_the_manifest_not_exif(client, org_h, store):
    c = Caller(client, org="H")
    where = spot()
    flag = fault(c, where)
    exif = b"GPSLatitude 51.5074 GPSLongitude -0.1278 DateTimeOriginal 2001:01:01 00:00:00"
    data = jpeg(exif)
    taken = int(time.time() * 1000) - 120_000
    r = photo_put(c, c.enrol(), data, flag_id=flag["id"], kind="before", where=where, taken_ms=taken)
    assert r.status_code == 201, r.text
    ph = r.json()
    assert ph["point"]["coordinates"] == list(where) and ph["taken_at"].startswith(
        time.strftime("%Y-%m-%dT%H:%M", time.gmtime(taken / 1000)))
    blob = store.objects[f"photos/{org_h}/{ph['id']}"] if hasattr(store, "objects") else None
    if blob is not None:
        assert blob[:4] == b"FVC1" and exif not in blob and data not in blob, "encrypted at rest"
    got = client.get(f"/api/v1/photos/{ph['id']}/content", headers=c.read)
    assert got.status_code == 200 and got.content == data and got.headers["content-type"] == "image/jpeg"
    rec = client.get(f"/api/v1/photos/{ph['id']}", headers=c.read).json()
    assert rec["manifest"]["sha256"] == ph["sha256"] and rec["manifest_jws"].count(".") == 2


def test_the_place_is_checked_against_the_devices_own_trail(client, org_h):
    c = Caller(client, org="H")
    where = spot()
    device = at(c, where, age_s=30)
    flag = fault(c, where)
    near = photo_put(c, device, flag_id=flag["id"], kind="during", where=(where[0] + 0.0003, where[1]))
    assert near.status_code == 201, near.text
    assert near.json()["trail_check"] == "match" and near.json()["trail_distance_m"] < 50
    far = photo_put(c, device, flag_id=flag["id"], kind="during", where=(where[0] + 0.1, where[1]))
    assert far.json()["trail_check"] == "mismatch" and far.json()["trail_distance_m"] > 5000, "shown, not refused"
    old = photo_put(c, device, flag_id=flag["id"], kind="during", where=where,
                    taken_ms=int(time.time() * 1000) - 3 * 3600_000)
    assert old.json()["trail_check"] == "no_trail"


def test_remediated_needs_an_after_photo_unless_the_org_turns_that_off(client, org_h, tenant_config):
    boss = Caller(client, org="H", roles=("supervisor",))
    device = boss.enrol()
    where = spot()
    flag = fault(boss, where)
    before = photo_put(boss, device, flag_id=flag["id"], kind="before", where=where).json()
    r = move(boss, flag, "remediated")
    assert (r.status_code, r.json()["code"]) == (409, "after_photo_required"), "a before photo isn't enough"
    after = photo_put(boss, device, flag_id=flag["id"], kind="after", pair_of=before["id"], where=where)
    assert after.status_code == 201 and after.json()["pair_of"] == before["id"]
    assert move(boss, flag, "remediated").status_code == 200

    tenant_config({"after_photo_required": False})
    try:
        other = fault(boss, spot())
        assert move(boss, other, "remediated").status_code == 200
    finally:
        tenant_config({"after_photo_required": True})


def test_pairs_and_drawings_must_fit(client, org_h):
    c = Caller(client, org="H")
    device, where = c.enrol(), spot()
    flag, elsewhere = fault(c, where), fault(c, spot())
    during = photo_put(c, device, flag_id=flag["id"], kind="during", where=where).json()
    other_before = photo_put(c, device, flag_id=elsewhere["id"], kind="before", where=where).json()
    for pair in (during["id"], other_before["id"], ulid()):
        r = photo_put(c, device, flag_id=flag["id"], kind="after", pair_of=pair, where=where)
        assert (r.status_code, r.json()["code"]) == (422, "invalid_pair"), pair
    r = photo_put(c, device, flag_id=flag["id"], kind="before", pair_of=other_before["id"], where=where)
    assert r.json()["code"] == "invalid_pair", "only an after photo pairs"

    png = b"\x89PNG\r\n\x1a\n" + bytes(32)
    r = photo_put(c, device, jpeg(), flag_id=flag["id"], kind="during", layer="drawing", drawing_of=during["id"],
                  where=where)
    assert (r.status_code, r.json()["code"]) == (422, "invalid_drawing"), "a drawing is a PNG"
    r = photo_put(c, device, png, flag_id=flag["id"], kind="during", where=where, layer="drawing",
                  content_type="image/png")
    assert r.json()["code"] == "invalid_drawing", "a drawing names its photo"
    drawing = photo_put(c, device, png, flag_id=flag["id"], kind="during", layer="drawing", drawing_of=during["id"],
                        content_type="image/png", where=where)
    assert drawing.status_code == 201, drawing.text
    listed = client.get("/api/v1/photos", headers=c.read, params={"flag_id": flag["id"]}).json()["photos"]
    assert [(p["id"], p["layer"]) for p in listed] == [(during["id"], "photo"), (drawing.json()["id"], "drawing")]


def test_the_manifest_must_be_signed_by_the_callers_device_and_match_the_bytes(client, org_h):
    c, someone = Caller(client, org="H"), Caller(client, org="H")
    device, where = c.enrol(), spot()
    flag = fault(c, where)
    data = jpeg()
    r = photo_put(someone, device, data, flag_id=flag["id"], where=where)
    assert (r.status_code, r.json()["code"]) == (422, "manifest_signature_invalid"), "not their device"

    pid = ulid()
    manifest = {"v": 1, "photo_id": pid, "device_id": device, "sha256": "0" * 64, "size": len(data),
                "content_type": "image/jpeg", "taken_at_utc_ms": int(time.time() * 1000), "lat": where[1],
                "lon": where[0], "kind": "after", "flag_id": flag["id"]}
    headers = {**c.read, "Photo-Manifest": base64.urlsafe_b64encode(json.dumps(manifest).encode()).decode().rstrip("="),
               "Photo-Signature": c.key.sign_photo(manifest)}
    r = client.put(f"/api/v1/photos/{pid}", content=data, headers=headers)
    assert (r.status_code, r.json()["code"]) == (422, "manifest_mismatch"), "the bytes aren't what was signed"
    r = client.put(f"/api/v1/photos/{pid}", content=data, headers={**headers, "Photo-Signature": c.sign(manifest)})
    assert r.status_code == 422, "a session-manifest signature isn't a photo signature"
    r = photo_put(c, device, b"GIF89a" + bytes(16), flag_id=flag["id"], where=where)
    assert r.status_code == 415
    r = photo_put(c, device, flag_id=flag["id"], where=where, taken_ms=int(time.time() * 1000) + 3600_000)
    assert r.json()["code"] == "manifest_mismatch", "taken in the future"
    r = photo_put(c, device, where=where)
    assert r.json()["code"] == "unlinked_photo"

    taken = int(time.time() * 1000)
    first = photo_put(c, device, data, flag_id=flag["id"], where=where, taken_ms=taken)
    assert first.status_code == 201
    pid = first.json()["id"]
    replay = photo_put(c, device, data, photo_id=pid, flag_id=flag["id"], where=where, taken_ms=taken)
    assert replay.status_code == 200 and replay.headers["Idempotent-Replayed"] == "true"
    assert replay.json() == first.json()
    clash = photo_put(c, device, jpeg(), photo_id=pid, flag_id=flag["id"], where=where, taken_ms=taken)
    assert (clash.status_code, clash.json()["code"]) == (409, "photo_exists")
    assert photo_put(c, device, flag_id=flag["id"], where=where, headers=c.upload).status_code == 201, \
        "the in-service uploader sends photos too"


def test_a_field_worker_sees_fault_photos_and_only_their_own_session_photos(client, org_h):
    c, other = Caller(client, org="H"), Caller(client, org="H")
    device = c.enrol()
    sid, _, r = open_session(c, device)
    assert r.status_code in (200, 201), r.text
    mine = photo_put(c, device, session_id=sid, kind="during")
    assert mine.status_code == 201, mine.text
    assert client.get(f"/api/v1/photos/{mine.json()['id']}", headers=other.read).status_code == 404
    assert client.get("/api/v1/photos", headers=other.read, params={"session_id": sid}).status_code == 404
    assert client.get(f"/api/v1/photos/{mine.json()['id']}", headers=c.read).status_code == 200
    r = photo_put(other, other.enrol(), session_id=sid, kind="during")
    assert (r.status_code, r.json()["code"]) == (422, "unknown_session"), "not their Session"
    where = spot()
    flag = fault(c, where)
    on_fault = photo_put(c, device, flag_id=flag["id"], where=where).json()
    assert client.get(f"/api/v1/photos/{on_fault['id']}/content", headers=other.read).status_code == 200
    boss = Caller(client, org="H", roles=("supervisor",))
    assert client.get(f"/api/v1/photos/{mine.json()['id']}", headers=boss.read).status_code == 200


def test_a_photo_taken_during_a_recording_comes_from_the_phone_that_recorded_it(client, org_h):
    """Rscribe T7.7: a Session photo is the recording phone's, with its own signed fix, listed by the Session."""
    c = Caller(client, org="H")
    device = c.enrol()
    sid, opened, r = open_session(c, device)
    assert r.status_code in (200, 201), r.text
    elsewhere = photo_put(c, c.enrol(), session_id=sid, kind="during")
    assert (elsewhere.status_code, elsewhere.json()["code"]) == (422, "unknown_session"), "same user, other phone"
    where = spot()
    first = photo_put(c, device, session_id=sid, kind="during", where=where)
    second = photo_put(c, device, session_id=sid, kind="during", where=spot())
    assert first.status_code == 201 and second.status_code == 201, (first.text, second.text)
    listed = client.get(f"/api/v1/sessions/{sid}/photos", headers=c.read)
    assert listed.status_code == 200, listed.text
    for photo in listed.json()["photos"]:
        conforms(photo, "Photo")
    got = {p["id"]: p for p in listed.json()["photos"]}
    assert set(got) == {first.json()["id"], second.json()["id"]}
    assert got[first.json()["id"]]["point"]["coordinates"] == list(where), "its own fix, not the Session's"
    assert listed.json() == client.get("/api/v1/photos", headers=c.read, params={"session_id": sid}).json()
    other = Caller(client, org="H")
    assert client.get(f"/api/v1/sessions/{sid}/photos", headers=other.read).status_code == 404
    assert client.get(f"/api/v1/sessions/{ulid()}/photos", headers=c.read).status_code == 404
