"""The seal sequence and the server's clock checks (manifest `seal`, sessions.py `seal_flags`)."""

from __future__ import annotations

import hashlib
import time

import pytest

from fieldvoice_api.digest import jcs

from .conftest import Caller, digest, events_ndjson, flac, manifest, open_body, ulid
from .test_api import err, finalize, put_chunk

H, MIN = 3_600_000, 60_000
NOW = int(time.time() * 1000)


class Phone:
    """One enrolled device sealing Sessions in order, as the phone does: seq + 1, linked to the last."""

    def __init__(self, client) -> None:
        self.c = Caller(client)
        self.device = self.c.enrol()
        self.seq, self.last = 0, None

    def seal(self, *, created: int, sealed: int | None = None, boot: int = 412, mono_ms: int = 0, seq: int | None = None,
             prev: str | None = "auto") -> tuple[str, dict]:
        """A sealed Session: opened, its chunk and events uploaded, its manifest built (not yet sent)."""
        self.seq = seq or self.seq + 1
        sid = ulid()
        body = open_body(sid, self.device, user_id=self.c.sub)
        body.update(boot=boot, created_utc_ms=created)
        body["start"]["mono_ns"] = 10**12 + mono_ms * 1_000_000
        r = self.c.client.put(f"/api/v1/sessions/{sid}", headers=self.c.upload, json=body)
        assert r.status_code == 201, r.text
        audio, ev = flac(sid), events_ndjson()
        assert put_chunk(self.c, sid, 1, audio).status_code == 201
        r = self.c.client.put(f"/api/v1/sessions/{sid}/events/1", content=ev,
                              headers={**self.c.upload, "Repr-Digest": digest(ev), "Content-Type": "application/x-ndjson"})
        assert r.status_code == 201, r.text
        m = manifest(body, [audio], ev)
        m.update(boot=boot, created_utc_ms=created)
        m["seal"] = {"seq": self.seq, "prev_sha256": self.last if prev == "auto" else prev,
                     "sealed_utc_ms": sealed if sealed is not None else created + MIN}
        self.last = hashlib.sha256(jcs(m)).hexdigest()
        return sid, m

    def finalize(self, sid: str, m: dict):
        return finalize(self.c, sid, m)


def flags(superuser, sid: str) -> list[str]:
    row = superuser.execute("SELECT flags FROM app.device_seal WHERE session_id = %s", (sid,)).fetchone()
    return [f["code"] for f in row[0]]


def test_a_sequence_in_order_is_recorded_with_no_flags(client, superuser):
    phone = Phone(client)
    sids = []
    for i in range(3):
        sid, m = phone.seal(created=NOW - (3 - i) * H, mono_ms=i * H)
        assert phone.finalize(sid, m).status_code == 200
        assert phone.finalize(sid, m).status_code == 200  # idempotent: one row
        sids.append(sid)
    rows = superuser.execute("SELECT seq, session_id, disposition, flags FROM app.device_seal WHERE device_id = %s "
                             "ORDER BY seq", (phone.device,)).fetchall()
    assert rows == [(i + 1, sid, "finalized", []) for i, sid in enumerate(sids)]
    assert superuser.execute("SELECT count(*) FROM app.audit_event WHERE action = 'session.finalized' AND subject = ANY(%s)",
                             (sids,)).fetchone()[0] == 3


def test_a_reused_seq_is_409_seal_conflict_and_on_record(client, superuser):
    phone = Phone(client)
    sid, m = phone.seal(created=NOW - H)
    assert phone.finalize(sid, m).status_code == 200
    other, m2 = phone.seal(created=NOW - MIN, seq=1, prev=None)
    assert err(phone.finalize(other, m2)) == (409, "seal_conflict")
    state = superuser.execute("SELECT manifest IS NULL FROM app.session WHERE id = %s", (other,)).fetchone()[0]
    assert state  # rolled back
    logged = superuser.execute("SELECT detail->>'held_by' FROM app.audit_event WHERE action = 'seal.conflict' "
                               "AND subject = %s", (other,)).fetchone()
    assert logged == (sid,)


def test_a_backdated_session_is_flagged_but_accepted(client, superuser):
    """The worker sets the clock back a day, records, sets it right and uploads."""
    phone = Phone(client)
    first, m1 = phone.seal(created=NOW - 2 * H, mono_ms=0)
    assert phone.finalize(first, m1).status_code == 200
    back, m2 = phone.seal(created=NOW - 26 * H, mono_ms=H)  # an hour later by the monotonic clock, same boot
    r = phone.finalize(back, m2)
    assert r.status_code == 200, r.text
    assert set(flags(superuser, back)) == {"sealed_before_previous", "clock_jump"}
    logged = superuser.execute("SELECT detail FROM app.audit_event WHERE action = 'seal.flagged' AND subject = %s",
                               (back,)).fetchone()[0]
    assert logged["seq"] == 2 and {f["code"] for f in logged["flags"]} == {"sealed_before_previous", "clock_jump"}


def test_a_session_arriving_before_its_predecessor_flags_the_order_from_either_side(client, superuser):
    phone = Phone(client)
    a, ma = phone.seal(created=NOW - H, mono_ms=0)
    b, mb = phone.seal(created=NOW - 3 * H, mono_ms=MIN)  # the clock went back before b
    assert phone.finalize(b, mb).status_code == 200  # b first (a stayed offline)
    assert flags(superuser, b) == []  # nothing to compare with yet
    assert phone.finalize(a, ma).status_code == 200
    assert set(flags(superuser, a)) == {"sealed_after_next", "clock_jump"}


@pytest.mark.parametrize("case, expected", [
    ("future", {"future"}),
    ("ended_before_start", {"sealed_before_created"}),
    ("bad_link", {"prev_mismatch"}),
    ("first_with_prev", {"prev_mismatch"}),
])
def test_clock_and_link_flags(client, superuser, case, expected):
    phone = Phone(client)
    if case == "first_with_prev":
        sid, m = phone.seal(created=NOW - H, prev="a" * 64)
    else:
        first, m1 = phone.seal(created=NOW - 3 * H)
        assert phone.finalize(first, m1).status_code == 200
        if case == "future":
            sid, m = phone.seal(created=NOW + 2 * H, mono_ms=5 * H)
        elif case == "ended_before_start":
            sid, m = phone.seal(created=NOW - H, sealed=NOW - 2 * H, mono_ms=2 * H)
        else:
            sid, m = phone.seal(created=NOW - H, mono_ms=2 * H, prev="b" * 64)
    assert phone.finalize(sid, m).status_code == 200
    assert set(flags(superuser, sid)) == expected


def test_a_manifest_without_seal_still_finalizes(client, superuser):
    phone = Phone(client)
    sid, m = phone.seal(created=NOW - H)
    del m["seal"]
    assert phone.finalize(sid, m).status_code == 200
    assert superuser.execute("SELECT count(*) FROM app.device_seal WHERE session_id = %s", (sid,)).fetchone()[0] == 0


def test_integrity_report_shows_gaps_discards_links_and_flags(client, pg, monkeypatch, capsys):
    from fieldvoice_api import admin

    from .test_discard import discard

    phone = Phone(client)
    s1, m1 = phone.seal(created=NOW - 5 * H, mono_ms=0)
    s2, m2 = phone.seal(created=NOW - 4 * H, mono_ms=H)
    _lost = phone.seal(created=NOW - 3 * H, mono_ms=2 * H)  # sealed, never sent: seq 3
    s4, m4 = phone.seal(created=NOW - 30 * H, mono_ms=3 * H)  # backdated
    assert phone.finalize(s1, m1).status_code == 200
    assert discard(phone, s2, m2).status_code == 200
    assert phone.finalize(s4, m4).status_code == 200
    report = admin.integrity("org-a", url=pg["migrate"])["devices"][phone.device]
    assert report["highest_seq"] == 4 and report["gaps"] == [3]
    assert report["discarded"] == [{"seq": 2, "session_id": s2}]
    assert report["broken_links"] == []
    assert [f["seq"] for f in report["flagged"]] == [4]
    assert {f["code"] for f in report["flagged"][0]["flags"]} == {"sealed_before_previous", "clock_jump"}
    monkeypatch.setenv("FV_MIGRATE_DATABASE_URL", pg["migrate"])
    assert admin.main(["integrity", "org-a"]) == 0 and phone.device in capsys.readouterr().out
