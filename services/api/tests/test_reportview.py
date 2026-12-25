"""The dashboard's report list, report detail and audio playback (plan 4.2)."""

from __future__ import annotations

import pytest

from .conftest import Caller, flac, photo_put
from .test_api import open_session, put_chunk
from .test_reports import confirm, conforms, result


@pytest.fixture
def sworker(stub_client):
    return Caller(stub_client)


@pytest.fixture
def boss(stub_client):
    return Caller(stub_client, roles=("supervisor",))


def report(c: Caller, name: str = "cloud") -> tuple[str, dict, str]:
    device = c.enrol()
    sid, _, r = open_session(c, device=device)
    assert r.status_code == 201, r.text
    r = result(c, sid, name)
    assert r.status_code == 200, r.text
    return sid, r.json()["reports"][0], device


def test_a_supervisor_lists_reports_newest_first_with_a_cursor(sworker, boss):
    made = [report(sworker)[1]["id"] for _ in range(3)]
    page = boss.client.get("/api/v1/reports", headers=boss.read, params={"limit": 2})
    assert page.status_code == 200, page.text
    conforms(page.json(), "ReportList")

    # The worker's own three, through the author filter, newest first, two then one.
    uid = sworker_id(boss, made[0])
    q = {"user_id": uid, "limit": 2}
    first = boss.client.get("/api/v1/reports", headers=boss.read, params=q).json()
    assert [r["id"] for r in first["reports"]] == made[::-1][:2] and first["next_cursor"]
    second = boss.client.get("/api/v1/reports", headers=boss.read, params={**q, "cursor": first["next_cursor"]}).json()
    assert [r["id"] for r in second["reports"]] == made[:1] and second["next_cursor"] is None

    bad = boss.client.get("/api/v1/reports", headers=boss.read, params={"cursor": "nonsense"})
    assert (bad.status_code, bad.json()["code"]) == (422, "invalid_cursor")


def sworker_id(c: Caller, rid: str) -> str:
    return c.client.get(f"/api/v1/reports/{rid}", headers=c.read).json()["session"]["user_id"]


def test_field_workers_list_only_their_own_reports(sworker, stub_client):
    other = Caller(stub_client)
    mine = report(sworker)[1]["id"]
    theirs = report(other)[1]["id"]
    ids = {r["id"] for r in sworker.client.get("/api/v1/reports", headers=sworker.read,
                                                 params={"limit": 500}).json()["reports"]}
    assert mine in ids and theirs not in ids
    assert sworker.client.get(f"/api/v1/reports/{theirs}", headers=sworker.read).status_code == 404


def test_the_detail_carries_the_transcript_trail_photos_audio_and_revisions(sworker, boss, superuser):
    sid, rep, device = report(sworker)
    assert put_chunk(sworker, sid, 1, flac("one")).status_code in (200, 201)
    superuser.execute(
        """INSERT INTO app.device_trail (org_id, device_id, boot, t_mono_ns, t_utc, geom, accuracy_m, tier, payload)
           SELECT s.org_id, s.device_id, 1, 1, s.t0_utc - interval '2 minutes',
                  ST_SetSRID(ST_MakePoint(-105.0, 40.0), 4326)::geography, 5, 'fine', '{}'::jsonb
           FROM app.session s WHERE s.id = %s""", (sid,))
    assert confirm(sworker, rep["id"], rep["version"]).status_code == 200

    r = boss.client.get(f"/api/v1/reports/{rep['id']}", headers=boss.read)
    assert r.status_code == 200, r.text
    conforms(r.json(), "ReportDetail")
    d = r.json()
    assert d["report"]["id"] == rep["id"] and r.headers["etag"] == f'"{d["report"]["version"]}"'
    assert d["session"]["id"] == sid and d["session"]["device_id"] == device
    assert d["transcript"] is not None and d["transcript"]["source"].startswith("stub:")
    assert [a["seq"] for a in d["audio"]] == [1]
    assert len(d["trail"]) == 1 and d["trail"][0]["point"]["coordinates"] == [-105.0, 40.0]
    assert [v["kind"] for v in d["revisions"]] == ["confirmation"]
    assert "flags" in d["verification"]


def test_the_detail_lists_photos_from_the_recording_and_which_the_scouter_kept(sworker, boss, superuser):
    """Rscribe T7.7: each photo with its own signed fix; `kept` follows the transcript check (T7.6)."""
    sid, rep, device = report(sworker)
    taken = [photo_put(sworker, device, session_id=sid, kind="during", where=w)
             for w in ((-105.01, 40.01), (-105.02, 40.02))]
    assert all(t.status_code == 201 for t in taken), [t.text for t in taken]
    ids = [t.json()["id"] for t in taken]

    def photos() -> list[dict]:
        r = boss.client.get(f"/api/v1/reports/{rep['id']}", headers=boss.read)
        assert r.status_code == 200, r.text
        conforms(r.json(), "ReportDetail")
        return r.json()["photos"]

    before = {p["id"]: p for p in photos()}
    assert {i: p["kept"] for i, p in before.items()} == {ids[0]: None, ids[1]: None}, "not checked yet"
    assert before[ids[0]]["point"]["coordinates"] == [-105.01, 40.01] and before[ids[0]]["acc_m"] == 5
    superuser.execute(
        """INSERT INTO app.session_verification (org_id, session_id, user_id, mode, verified_text, photo_ids,
                                                 submitted_at, submitted_by, request_sha256)
           SELECT org_id, id, user_id, 'scouter', 'pole down', %s, now(), user_id, sha256('x')
           FROM app.session WHERE id = %s""", ([ids[1]], sid))
    assert {p["id"]: p["kept"] for p in photos()} == {ids[0]: False, ids[1]: True}, \
        "a photo left out at the check is still listed"


def test_only_oversight_plays_audio_and_each_playback_is_audited(sworker, boss, superuser):
    sid, _, _ = report(sworker)
    audio = flac("played")
    assert put_chunk(sworker, sid, 1, audio).status_code in (200, 201)

    assert sworker.client.get(f"/api/v1/sessions/{sid}/audio/1", headers=sworker.read).status_code == 403
    r = boss.client.get(f"/api/v1/sessions/{sid}/audio/1", headers=boss.read)
    assert r.status_code == 200 and r.content == audio and r.headers["content-type"] == "audio/flac"
    assert r.headers["cache-control"] == "no-store"
    played = superuser.execute("SELECT count(*) FROM app.audit_event WHERE action = 'audio.played' AND subject = %s",
                               (f"{sid}/1",)).fetchone()[0]
    assert played == 1
    gone = boss.client.get(f"/api/v1/sessions/{sid}/audio/2", headers=boss.read)
    assert (gone.status_code, gone.json()["code"]) == (410, "audio_gone")
