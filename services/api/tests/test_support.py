"""Report a problem (plan 14 T6.21): `POST|GET /support/tickets`, `fieldvoice-admin support-list|support-reply`."""

from __future__ import annotations

import copy
import json

import pytest

from fieldvoice_api import admin

from .conftest import SCHEMAS, Caller

EXAMPLE = json.loads((SCHEMAS / "examples" / "support-ticket.json").read_text())


def post(caller: Caller, body: dict, headers: dict | None = None):
    return caller.client.post("/api/v1/support/tickets", headers=headers or caller.read, json=body)


def test_a_ticket_is_stored_and_listed_to_its_author_only(client, pg, superuser):
    worker, colleague = Caller(client), Caller(client)
    r = post(worker, EXAMPLE)
    assert r.status_code == 201, r.text
    ticket = r.json()
    assert ticket["status"] == "open" and ticket["replies"] == [] and ticket["description"] == EXAMPLE["description"]

    mine = client.get("/api/v1/support/tickets", headers=worker.read).json()["tickets"]
    assert [t["id"] for t in mine] == [ticket["id"]]
    assert "logs" not in mine[0] and "queue" not in mine[0], "the list carries status and replies, not diagnostics"
    assert client.get("/api/v1/support/tickets", headers=colleague.read).json() == {"tickets": []}
    other_org = Caller(client, org="B")
    assert client.get("/api/v1/support/tickets", headers=other_org.read).json() == {"tickets": []}

    row = superuser.execute("SELECT logs, queue FROM app.support_ticket WHERE id = %s", (ticket["id"],)).fetchone()
    assert row == (EXAMPLE["logs"], EXAMPLE["queue"])
    actions = superuser.execute("SELECT action FROM app.audit_event WHERE subject = %s", (ticket["id"],)).fetchall()
    assert actions == [("support.ticket_opened",)]


def test_support_replies_and_the_worker_sees_them(client, pg):
    worker = Caller(client)
    tid = post(worker, EXAMPLE).json()["id"]
    admin.support_reply(tid, "answered", "Server was down 09:00-10:15; your uploads have gone through.",
                        url=pg["migrate"])
    [t] = client.get("/api/v1/support/tickets", headers=worker.read).json()["tickets"]
    assert t["status"] == "answered"
    assert [r["message"] for r in t["replies"]] == ["Server was down 09:00-10:15; your uploads have gone through."]

    listed = admin.support_list("org-a", "answered", url=pg["migrate"])
    assert tid in [x["id"] for x in listed]
    assert next(x for x in listed if x["id"] == tid)["queue"] == EXAMPLE["queue"]
    with pytest.raises(SystemExit):
        admin.support_reply(tid, "escalated", "no such status", url=pg["migrate"])


@pytest.mark.parametrize("mutate", [
    lambda t: t.__setitem__("transcript", "pole down on Main"),
    lambda t: t.__setitem__("location", {"lat": 40.0, "lon": -105.0}),
    lambda t: t["queue"].__setitem__("last_session", "01JF3Z8Q4K7M2N5P8R1S3T6V9W"),
    lambda t: t.__setitem__("logs", ["x"] * 201),
    lambda t: t.__setitem__("description", ""),
    lambda t: t.__setitem__("os_version", "Android 15"),
])
def test_content_has_nowhere_to_go(client, mutate):
    worker = Caller(client)
    bad = copy.deepcopy(EXAMPLE)
    mutate(bad)
    r = post(worker, bad)
    assert r.status_code == 422 and r.json()["code"] == "schema_invalid_fields", r.text


def test_the_upload_only_token_is_refused(client):
    worker = Caller(client)
    assert post(worker, EXAMPLE, headers=worker.upload).status_code == 403
    assert client.get("/api/v1/support/tickets", headers=worker.upload).status_code == 403
