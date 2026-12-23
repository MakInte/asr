"""Dispatch messages (Rscribe plan T7.16; messages.py), on an org of their own (org-s, as test_scouterstate).
All synthetic."""

from __future__ import annotations

import hashlib
from datetime import UTC, datetime, timedelta

import pytest

from .conftest import Caller
from .test_reports import conforms
from .test_scouterstate import org_s, uid_of  # noqa: F401  (fixture)

ZERO = "00000000-0000-0000-0000-000000000000"


def iso(dt: datetime) -> str:
    return dt.astimezone(UTC).isoformat().replace("+00:00", "Z")


def now() -> datetime:
    return datetime.now(UTC)


class Scouter:
    """A field worker with an enrolled phone."""

    def __init__(self, client, superuser) -> None:
        self.c = Caller(client, org="S")
        self.device = self.c.enrol()
        self.uid = uid_of(superuser, self.device)

    def inbox(self, **params):
        return self.c.client.get(f"/api/v1/devices/{self.device}/messages", headers=self.c.read, params=params)

    def receipt(self, mid: str, device: str | None = None, **body):
        return self.c.client.post(f"/api/v1/messages/{mid}/receipts", headers=self.c.read,
                                  json={"device_id": device or self.device, **body})


@pytest.fixture
def disp(client, org_s):
    return Caller(client, org="S", roles=("dispatcher",))


def send(c: Caller, headers=None, **body):
    return c.client.post("/api/v1/messages", headers={**c.read, **(headers or {})}, json=body)


def sent(c: Caller, **body) -> dict:
    r = send(c, **body)
    assert r.status_code == 201, r.text
    conforms(r.json(), "DispatchMessage")
    return r.json()


def events_for(superuser, org_id, audience: str, user_id=None) -> list[tuple]:
    return superuser.execute(
        "SELECT type, user_id::text, high FROM app.event WHERE org_id = %s AND audience = %s "
        "AND (%s::uuid IS NULL OR user_id = %s::uuid) ORDER BY seq", (org_id, audience, user_id, user_id)).fetchall()


def audit_of(superuser, mid: str) -> list[tuple]:
    return superuser.execute("SELECT action, actor, detail FROM app.audit_event WHERE subject = %s ORDER BY seq",
                             (mid,)).fetchall()


def feed_of(superuser, mid: str) -> list[tuple]:
    return superuser.execute("SELECT type, headline, severity, user_id::text FROM app.feed_item "
                             "WHERE refs ->> 'message_id' = %s ORDER BY seq", (mid,)).fetchall()


# ---- who may ------------------------------------------------------------------------------------


def test_who_sends_and_who_reads(client, org_s, superuser):
    a = Scouter(client, superuser)
    body = {"to_user_ids": [a.uid], "text": "Check the feeder on Elm"}
    assert send(a.c, **body).status_code == 403
    assert client.get("/api/v1/messages", headers=a.c.read).status_code == 403
    for role in ("admin", "auditor"):   # they read messages but don't send them
        c = Caller(client, org="S", roles=(role,))
        assert send(c, **body).status_code == 403, role
        assert client.get("/api/v1/messages", headers=c.read).status_code == 200, role
    for role in ("dispatcher", "supervisor"):
        sent(Caller(client, org="S", roles=(role,)), **body)


# ---- sending ------------------------------------------------------------------------------------


def test_a_message_to_people_and_a_crew_reaches_each_once(client, disp, org_s, superuser):
    boss = Caller(client, org="S", roles=("supervisor",))
    a, b, c = (Scouter(client, superuser) for _ in range(3))
    crew = client.post("/api/v1/crews", headers=boss.read, json={"name": f"Line crew {a.uid[:6]}"}).json()
    for s in (b, c):
        assert client.put(f"/api/v1/crews/{crew['id']}/members/{s.uid}", headers=boss.read,
                          json={}).status_code in (200, 201, 204)
    seq0 = superuser.execute("SELECT coalesce(max(seq), 0) FROM app.event WHERE org_id = %s",
                             (org_s["id"],)).fetchone()[0]
    m = sent(disp, to_user_ids=[a.uid, b.uid], crew_id=crew["id"], text="  Wire down on Elm and 5th. Hold back.  ",
             priority="urgent")
    assert m["text"] == "Wire down on Elm and 5th. Hold back." and m["priority"] == "urgent"
    assert sorted(r["user_id"] for r in m["recipients"]) == sorted([a.uid, b.uid, c.uid])   # b once
    assert m["counts"] == {"recipients": 3, "delivered": 0, "spoken": 0, "acknowledged": 0, "replied": 0}
    assert (m["crew_id"], m["crew_name"], m["expired"]) == (crew["id"], crew["name"], False)
    # Each recipient's phone gets a high `message` event; the console a dashboard one and a feed item.
    new = superuser.execute("SELECT audience, type, user_id::text, high FROM app.event WHERE org_id = %s AND seq > %s "
                            "ORDER BY seq", (org_s["id"], seq0)).fetchall()
    assert sorted((u, h) for aud, t, u, h in new if aud == "device") == sorted((s.uid, True) for s in (a, b, c))
    assert ("dashboard", "message", None, False) in new and ("dashboard", "feed", None, False) in new
    (kind, headline, severity, who), = feed_of(superuser, m["id"])
    assert (kind, severity) == ("message_sent", "high") and headline.endswith("Wire down on Elm and 5th. Hold back.")
    assert f"to crew {crew['name']}" in headline
    # The audit chain keeps who was told, and the text's hash.
    (action, actor, detail), = audit_of(superuser, m["id"])
    assert action == "message.sent" and sorted(detail["to"]) == sorted([a.uid, b.uid, c.uid])
    assert detail["text_sha256"] == hashlib.sha256(m["text"].encode()).hexdigest()
    assert (detail["priority"], detail["crew_id"]) == ("urgent", crew["id"])


@pytest.mark.parametrize("body, code", [
    ({"text": "nobody"}, "schema_invalid_fields"),
    ({"to_user_ids": [ZERO], "text": "   "}, "schema_invalid_fields"),
    ({"to_user_ids": [ZERO], "text": "x" * 501}, "schema_invalid_fields"),
    ({"to_user_ids": [ZERO], "text": "hi", "priority": "panic"}, "schema_invalid_fields"),
    ({"to_user_ids": [ZERO], "text": "hi"}, "unknown_recipient"),
    ({"crew_id": "crw_" + "0" * 32, "text": "hi"}, "unknown_crew"),
])
def test_a_bad_send_is_refused(client, disp, body, code):
    r = send(disp, **body)
    assert (r.status_code, r.json()["code"]) == (422, code), r.text


def test_refs_expiry_and_an_empty_crew_are_checked(client, disp, org_s, superuser):
    a = Scouter(client, superuser)
    to = {"to_user_ids": [a.uid], "text": "hi"}
    r = send(disp, **to, refs={"flag_id": "flt_" + "0" * 32})
    assert (r.status_code, r.json()["code"]) == (422, "unknown_ref")
    for when in (now() - timedelta(minutes=1), now() + timedelta(days=8)):
        r = send(disp, **to, expires_at=iso(when))
        assert (r.status_code, r.json()["code"]) == (422, "bad_expiry")
    boss = Caller(client, org="S", roles=("supervisor",))
    crew = client.post("/api/v1/crews", headers=boss.read, json={"name": f"Empty {a.uid[:6]}"}).json()
    r = send(disp, crew_id=crew["id"], text="hi")
    assert (r.status_code, r.json()["code"]) == (422, "no_recipients")
    assert sent(disp, **to, crew_id=crew["id"])["counts"]["recipients"] == 1   # named people still go


def test_an_idempotency_key_replays_the_send(client, disp, org_s, superuser):
    a = Scouter(client, superuser)
    key = {"Idempotency-Key": f"k-{a.uid}"}
    body = {"to_user_ids": [a.uid], "text": "Once only"}
    first = send(disp, key, **body)
    assert first.status_code == 201
    again = send(disp, key, **body)
    assert again.status_code == 200 and again.headers["idempotent-replayed"] == "true"
    assert again.json()["id"] == first.json()["id"]
    assert len(a.inbox().json()["messages"]) == 1
    r = send(disp, key, **{**body, "text": "Something else"})
    assert (r.status_code, r.json()["code"]) == (422, "idempotency_key_reused")
    # Another sender may use the same key.
    assert send(Caller(client, org="S", roles=("dispatcher",)), key, **body).status_code == 201


# ---- the phone ----------------------------------------------------------------------------------


def test_the_inbox_holds_only_the_scouters_unexpired_messages(client, disp, org_s, superuser):
    a, b = Scouter(client, superuser), Scouter(client, superuser)
    m1 = sent(disp, to_user_ids=[a.uid], text="First")
    m2 = sent(disp, to_user_ids=[a.uid, b.uid], text="Second", refs={})
    gone = sent(disp, to_user_ids=[a.uid], text="Soon gone", expires_at=iso(now() + timedelta(minutes=5)))
    superuser.execute("UPDATE app.dispatch_message SET created_at = now() - interval '10 minutes', "
                      "expires_at = now() - interval '1 second' WHERE id = %s", (gone["id"],))
    r = a.inbox()
    assert r.status_code == 200
    conforms(r.json(), "InboxPage")
    assert [m["id"] for m in r.json()["messages"]] == [m1["id"], m2["id"]] and r.json()["next"] is None
    first = r.json()["messages"][0]
    assert first["from_name"] == disp.sub and first["receipt"]["delivered_at"] is None
    assert [m["id"] for m in b.inbox().json()["messages"]] == [m2["id"]]
    assert [m["id"] for m in a.inbox(after=m1["id"]).json()["messages"]] == [m2["id"]]
    page = a.inbox(limit=1).json()
    assert [m["id"] for m in page["messages"]] == [m1["id"]] and page["next"] == {"after": m1["id"]}
    # Older than a day without a cursor: left out; with a cursor before it: there.
    superuser.execute("UPDATE app.dispatch_message SET created_at = now() - interval '25 hours' WHERE id = %s",
                      (m1["id"],))
    assert [m["id"] for m in a.inbox().json()["messages"]] == [m2["id"]]
    # Someone else's phone: 404.
    r = client.get(f"/api/v1/devices/{b.device}/messages", headers=a.c.read)
    assert r.status_code == 404


def test_receipts_go_forward_once_each_and_reach_the_console(client, disp, org_s, superuser):
    a, b = Scouter(client, superuser), Scouter(client, superuser)
    m = sent(disp, to_user_ids=[a.uid, b.uid], text="Road closed at Oak; go round by Pine")
    t0 = now() - timedelta(seconds=30)
    r = a.receipt(m["id"], delivered_at=iso(t0))
    assert r.status_code == 200, r.text
    conforms(r.json(), "MessageReceiptResult")
    assert r.json()["applied"] is True and r.json()["receipt"]["delivered_at"]
    # The same step again changes nothing; a later one does.
    assert a.receipt(m["id"], delivered_at=iso(t0 + timedelta(seconds=5))).json()["applied"] is False
    assert a.receipt(m["id"], spoken_at=iso(t0 + timedelta(seconds=10))).json()["applied"] is True
    r = a.receipt(m["id"], acknowledged_at=iso(t0 + timedelta(seconds=14)), ack_via="voice", reply="Copy, heading round")
    assert r.json()["receipt"]["ack_via"] == "voice" and r.json()["receipt"]["reply"] == "Copy, heading round"
    r = a.receipt(m["id"], reply="Something else")
    assert (r.status_code, r.json()["code"]) == (409, "already_replied")
    assert a.receipt(m["id"], reply="Copy, heading round").json()["applied"] is False   # the same reply: fine
    # Acknowledging by button marks delivered too; a reply needs an acknowledgement.
    r = b.receipt(m["id"], reply="What?")
    assert (r.status_code, r.json()["code"]) == (422, "reply_needs_ack")
    r = b.receipt(m["id"], acknowledged_at=iso(now()), ack_via="button")
    assert r.json()["receipt"]["delivered_at"] == r.json()["receipt"]["acknowledged_at"]
    assert r.json()["receipt"]["spoken_at"] is None
    # The console sees every step.
    full = client.get(f"/api/v1/messages/{m['id']}", headers=disp.read)
    assert full.status_code == 200
    conforms(full.json(), "DispatchMessage")
    assert full.json()["counts"] == {"recipients": 2, "delivered": 2, "spoken": 1, "acknowledged": 2, "replied": 1}
    mine = next(x for x in full.json()["recipients"] if x["user_id"] == a.uid)
    assert (mine["device_id"], mine["reply"]) == (a.device, "Copy, heading round")
    # Audit: one record per step, actor the scouter; the reply by its hash.
    acts = [(x[0], x[1]) for x in audit_of(superuser, m["id"])]
    assert acts == [("message.sent", disp_uid(superuser, disp)), ("message.delivered", a.uid),
                    ("message.spoken", a.uid), ("message.acknowledged", a.uid), ("message.replied", a.uid),
                    ("message.delivered", b.uid), ("message.acknowledged", b.uid)]
    replied = next(x[2] for x in audit_of(superuser, m["id"]) if x[0] == "message.replied")
    assert replied["reply_sha256"] == hashlib.sha256(b"Copy, heading round").hexdigest()
    # Feed: sent, then each step as it came; a reply is the acknowledgement's headline.
    items = feed_of(superuser, m["id"])
    assert [i[0] for i in items] == ["message_sent", "message_delivered", "message_spoken", "message_acknowledged",
                                     "message_delivered", "message_acknowledged"]
    assert items[3][1].endswith("replied: Copy, heading round") and items[3][3] == a.uid
    # And the device inbox shows the scouter's own receipt.
    assert a.inbox().json()["messages"][0]["receipt"]["acknowledged_at"]


def disp_uid(superuser, c: Caller) -> str:
    return str(superuser.execute("SELECT id FROM app.app_user WHERE kc_sub = %s", (c.sub,)).fetchone()[0])


def test_a_receipt_needs_a_recipient_on_their_own_phone(client, disp, org_s, superuser):
    a, b = Scouter(client, superuser), Scouter(client, superuser)
    m = sent(disp, to_user_ids=[a.uid], text="Only for a")
    assert b.receipt(m["id"], delivered_at=iso(now())).status_code == 404       # not a recipient
    assert a.receipt(m["id"], device=b.device, delivered_at=iso(now())).status_code == 404   # not a's phone
    assert a.receipt("msg_" + "0" * 32, delivered_at=iso(now())).status_code == 404
    r = a.receipt(m["id"], delivered_at=iso(now() + timedelta(minutes=10)))
    assert (r.status_code, r.json()["code"]) == (422, "at_in_future")
    for bad in ({}, {"acknowledged_at": iso(now())}, {"ack_via": "voice"}, {"spoken_at": "yesterday"}):
        assert a.receipt(m["id"], **bad).status_code == 422, bad
    # An expired message still takes a receipt.
    superuser.execute("UPDATE app.dispatch_message SET created_at = now() - interval '2 hours', "
                      "expires_at = now() - interval '1 hour' WHERE id = %s", (m["id"],))
    assert a.receipt(m["id"], delivered_at=iso(now())).json()["applied"] is True
    assert client.get(f"/api/v1/messages/{m['id']}", headers=disp.read).json()["expired"] is True


# ---- the console ------------------------------------------------------------------------------------


def test_the_list_filters_and_pages(client, org_s, superuser):
    d1, d2 = Caller(client, org="S", roles=("dispatcher",)), Caller(client, org="S", roles=("supervisor",))
    a, b = Scouter(client, superuser), Scouter(client, superuser)
    m1 = sent(d1, to_user_ids=[a.uid], text="one")
    m2 = sent(d2, to_user_ids=[a.uid, b.uid], text="two")
    m3 = sent(d1, to_user_ids=[b.uid], text="three")

    def ids(**params):
        r = client.get("/api/v1/messages", headers=d1.read, params=params)
        assert r.status_code == 200, r.text
        conforms(r.json(), "DispatchMessageList")
        return [m["id"] for m in r.json()["messages"]]

    assert ids(to=a.uid) == [m2["id"], m1["id"]]
    assert ids(to=b.uid) == [m3["id"], m2["id"]]
    assert ids(**{"from": disp_uid(superuser, d1)})[:2] == [m3["id"], m1["id"]]
    assert ids(to=a.uid, limit=1) == [m2["id"]]
    page = client.get("/api/v1/messages", headers=d1.read, params={"to": a.uid, "limit": 1}).json()
    assert page["next"] == {"before": m2["id"]}
    assert ids(to=a.uid, before=m2["id"]) == [m1["id"]]
    assert client.get("/api/v1/messages", headers=d1.read, params={"ref": "nope"}).status_code == 400
    assert client.get("/api/v1/messages/msg_" + "0" * 32, headers=d1.read).status_code == 404
    assert client.get("/api/v1/messages/nope", headers=d1.read).status_code in (400, 422)


def test_a_field_worker_sees_only_their_own_rows(client, disp, org_s, superuser, pg):
    """RLS, under the api's own role: a field worker's queries see only messages and receipts that are theirs."""
    import psycopg

    a, b = Scouter(client, superuser), Scouter(client, superuser)
    sent(disp, to_user_ids=[a.uid], text="for a")
    mb = sent(disp, to_user_ids=[b.uid], text="for b")
    with psycopg.connect(pg["app"]) as conn, conn.transaction():
        conn.execute("SELECT set_config('app.org_id', %s, true), set_config('app.user_id', %s, true), "
                     "set_config('app.roles', 'field_worker', true)", (str(org_s["id"]), a.uid))
        assert conn.execute("SELECT count(*) FROM app.dispatch_message WHERE id = %s", (mb["id"],)).fetchone()[0] == 0
        assert conn.execute("SELECT count(*) FROM app.message_receipt WHERE user_id <> %s",
                            (a.uid,)).fetchone()[0] == 0
        assert conn.execute("UPDATE app.message_receipt SET spoken_at = now() WHERE message_id = %s",
                            (mb["id"],)).rowcount == 0


# ---- statistics ---------------------------------------------------------------------------------


def test_roster_stats_count_messages_and_acknowledgements(client, disp, org_s, superuser):
    a = Scouter(client, superuser)
    m1 = sent(disp, to_user_ids=[a.uid], text="one")
    sent(disp, to_user_ids=[a.uid], text="two")
    a.receipt(m1["id"], acknowledged_at=iso(now()), ack_via="button")
    r = client.get("/api/v1/roster/stats", headers=disp.read)
    assert r.status_code == 200
    conforms(r.json(), "RosterStats")
    me = next(s for s in r.json()["scouters"] if s["user_id"] == a.uid)
    assert me["messages"] == {"received": 2, "acknowledged": 1, "acknowledged_share": 0.5}
    assert r.json()["totals"]["messages"]["received"] >= 2
