"""POST /sessions/{sid}/discard: a sealed Session the worker trashed (contract §3)."""

from __future__ import annotations

import pytest

from .conftest import Caller, DpopKey, flac, open_body, ulid
from .test_api import err, put_chunk
from .test_seal import MIN, NOW, Phone


def discard(phone: Phone, sid: str, m: dict, jws: str | None = None, caller: Caller | None = None):
    c = caller or phone.c
    return c.client.post(f"/api/v1/sessions/{sid}/discard", headers=c.upload,
                         json={"manifest": m, "manifest_jws": jws or phone.c.sign(m)})


def seal_row(superuser, sid: str):
    return superuser.execute("SELECT seq, disposition FROM app.device_seal WHERE session_id = %s", (sid,)).fetchone()


def test_an_uploaded_session_is_cancelled_and_its_seq_recorded(client, store, superuser):
    phone = Phone(client)
    sid, m = phone.seal(created=NOW - MIN)
    assert any(f"/s/{sid}/" in k for k in store.objects)
    r = discard(phone, sid, m)
    assert (r.status_code, r.json()) == (200, {"status": "discarded"})
    assert not any(f"/s/{sid}/" in k for k in store.objects)
    assert seal_row(superuser, sid) == (1, "discarded")
    assert superuser.execute("SELECT state FROM app.session WHERE id = %s", (sid,)).fetchone() == ("abandoned",)
    assert discard(phone, sid, m).status_code == 200  # a repeat
    assert superuser.execute("SELECT count(*) FROM app.audit_event WHERE action = 'session.discarded' AND subject = %s",
                             (sid,)).fetchone() == (1,)
    assert err(phone.finalize(sid, m)) == (409, "invalid_transition")
    assert err(put_chunk(phone.c, sid, 2, flac("late"))) == (409, "invalid_transition")


def test_a_session_never_opened_is_recorded_and_cannot_be_opened_after(client, superuser):
    """Sealed offline and trashed before it ever reached the server: only its seq is recorded."""
    phone = Phone(client)
    _, m = phone.seal(created=NOW - MIN)
    fresh = ulid()
    m = {**m, "session_id": fresh}
    assert discard(phone, fresh, m).status_code == 200
    assert seal_row(superuser, fresh) == (1, "discarded")
    assert superuser.execute("SELECT count(*) FROM app.session WHERE id = %s", (fresh,)).fetchone() == (0,)
    r = client.put(f"/api/v1/sessions/{fresh}", headers=phone.c.upload,
                   json=open_body(fresh, phone.device, user_id=phone.c.sub))
    assert err(r) == (409, "invalid_transition")


def test_finalized_or_urgent_sessions_are_not_discarded(client, superuser):
    phone = Phone(client)
    sid, m = phone.seal(created=NOW - MIN)
    assert phone.finalize(sid, m).status_code == 200
    assert err(discard(phone, sid, m)) == (409, "invalid_transition")
    assert seal_row(superuser, sid) == (1, "finalized")

    sid, m = phone.seal(created=NOW - MIN)
    superuser.execute("UPDATE app.session SET urgent_hint = true WHERE id = %s", (sid,))
    assert err(discard(phone, sid, m)) == (409, "invalid_transition")


@pytest.mark.parametrize("change, expected", [
    ("no_seal", (422, "schema_invalid_fields")),
    ("other_sid", (422, "schema_invalid_fields")),
    ("other_user", (422, "schema_invalid_fields")),
    ("bad_signature", (422, "manifest_signature_invalid")),
    ("not_my_device", (404, "not_found")),
    ("invalid_manifest", (422, "schema_invalid_fields")),
])
def test_discard_checks(client, change, expected):
    phone = Phone(client)
    sid, m = phone.seal(created=NOW - MIN)
    jws, caller = None, None
    if change == "no_seal":
        del m["seal"]
    elif change == "other_sid":
        sid = sid[:-1] + ("0" if sid[-1] != "0" else "1")
    elif change == "other_user":
        m["user_id"] = "someone-else"
    elif change == "bad_signature":
        jws = DpopKey().sign_manifest(m)
    elif change == "not_my_device":
        caller = Caller(client)
        caller.enrol()
        m["user_id"] = caller.sub
    elif change == "invalid_manifest":
        m["seal"]["seq"] = 0
    assert err(discard(phone, sid, m, jws, caller)) == expected
