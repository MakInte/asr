"""Revoking a device and wiping it remotely (Rscribe T8.19, 10 §6.6; migration 0051).

**Revoke.** `POST /devices/{id}/revoke` (admin, fresh sign-in) sets `revoked_at` with a reason. From then on
every call made with that device's key is refused with 403 `device_revoked` (deps.resolve), its event stream
ends, and the key can't enrol again under a new install (devices.refuse_revoked_key). Revoking twice changes
nothing.

**Wipe.** With `wipe: true`, now or in a later call, the server also signs a wipe command with the org's
receipt key, the key the phone pinned at enrolment, so only this server can order a wipe and a forged
answer can't. The command names the device (id, install, key thumbprint) and carries nothing else: not the
reason, not the admin. It is signed once and stored. Every refusal of that device's key carries it
(`wipe`, with the org's key `endorsements` so a phone that pinned an older key can follow a rotation), and
so does the end of its event stream. A wipe can't be taken back: the phone may already hold the command.

The phone checks the command and erases its data, then signs an acknowledgement with its device key and
deletes that key. It sends the acknowledgement to `POST /devices/wipe-acks`, which needs no token because
the phone has none left: the device key's signature is the proof. The server then records
`wipe_confirmed_at`.

**Unsent sessions.** Anything the phone recorded and hasn't uploaded is lost in a wipe. The server knows the
sessions it opened for the device and hasn't received in full (`state = 'receiving'`), so ordering a wipe
while there are any needs `unsent_sessions` equal to their count (409 `unsent_sessions` otherwise, with
the count and ids). Sessions the server never heard of can't be counted.

**What a wipe can't do.** A phone that never reaches the server again never gets the command; the read gate's
offline lock (7 days without contact) and the device manager's wipe are the backstop. In an org that still
takes bearer tokens (`dpop_required` off), a call without a DPoP key isn't tied to a device, so it isn't
refused. New orgs require DPoP.

`GET /devices` and `GET /devices/{id}` show each device's state: `live`, `revoked`, `wipe_pending` (ordered,
not confirmed) or `wiped`.
"""

from __future__ import annotations

import hashlib
import json
from datetime import UTC, datetime
from typing import Annotated, Any, Literal
from uuid import UUID

from fastapi import APIRouter, Depends, Path, Query, Request, Response
from pydantic import Field

from . import audit
from .access import permit
from .db import Principal
from .deps import fresh_sign_in
from .faults import _Closed, parse
from .problems import ApiError, not_found
from .sessions import read_json
from .signing import WIPE_ACK_TYP, SignatureError, b64u_decode, device_public_key, verify_jws

router = APIRouter(tags=["devices"])

UNSENT_LIST_MAX = 1000

COLUMNS = """d.id, d.user_id, u.display_name, d.install_id, d.manufacturer, d.model, d.os_sdk, d.app_version,
             d.enrolled_at, d.revoked_at, d.revoked_by, d.revoke_reason, d.wipe_requested_at,
             d.wipe_requested_by, d.wipe_unsent, d.wipe_confirmed_at,
             (SELECT count(*) FROM app.session s WHERE s.device_id = d.id AND s.state = 'receiving') AS unsent"""
FROM = "FROM app.device d JOIN app.app_user u ON u.id = d.user_id"


class RevokeBody(_Closed):
    reason: Annotated[str, Field(min_length=1, max_length=500)]
    wipe: bool = False
    #: With `wipe`: how many unsent sessions the admin agreed to lose (the count `GET /devices/{id}` shows).
    unsent_sessions: Annotated[int, Field(ge=0)] | None = None


class AckBody(_Closed):
    ack: Annotated[str, Field(min_length=1, max_length=8192)]


def status_of(row: dict[str, Any]) -> str:
    if row["revoked_at"] is None:
        return "live"
    if row["wipe_requested_at"] is None:
        return "revoked"
    return "wiped" if row["wipe_confirmed_at"] is not None else "wipe_pending"


def _iso(v: datetime | None) -> str | None:
    return v.isoformat() if v else None


def _uid(v: UUID | None) -> str | None:
    return str(v) if v else None


def render(row: dict[str, Any]) -> dict[str, Any]:
    return {
        "device_id": str(row["id"]), "user_id": str(row["user_id"]), "display_name": row["display_name"],
        "install_id": row["install_id"], "manufacturer": row["manufacturer"], "model": row["model"],
        "os_sdk": row["os_sdk"], "app_version": row["app_version"], "enrolled_at": _iso(row["enrolled_at"]),
        "status": status_of(row),
        "revoked_at": _iso(row["revoked_at"]), "revoked_by": _uid(row["revoked_by"]),
        "revoke_reason": row["revoke_reason"],
        "wipe_requested_at": _iso(row["wipe_requested_at"]), "wipe_requested_by": _uid(row["wipe_requested_by"]),
        "wipe_confirmed_at": _iso(row["wipe_confirmed_at"]),
        "unsent_sessions": row["unsent"],
        "sessions_lost_to_wipe": list(row["wipe_unsent"]),
    }


async def one(conn, device_id: UUID, *, lock: bool = False) -> dict[str, Any]:
    row = await (await conn.execute(
        f"SELECT {COLUMNS} {FROM} WHERE d.id = %s{' FOR UPDATE OF d' if lock else ''}", (device_id,))).fetchone()
    if row is None:
        raise not_found("no such device")
    return row


async def unsent_ids(conn, device_id: UUID) -> list[str]:
    rows = await (await conn.execute(
        "SELECT id FROM app.session WHERE device_id = %s AND state = 'receiving' ORDER BY id LIMIT %s",
        (device_id, UNSENT_LIST_MAX))).fetchall()
    return [r["id"] for r in rows]


def parse_device_id(device_id: str) -> UUID:
    try:
        return UUID(device_id)
    except ValueError:
        raise not_found("no such device") from None


@router.get("/devices", operation_id="listDevices")
async def list_devices(request: Request, p: Principal = Depends(permit("device.read")),
                       status: Literal["live", "revoked", "wipe_pending", "wiped"] | None = None,
                       user_id: UUID | None = None,
                       limit: Annotated[int, Query(ge=1, le=1000)] = 500) -> dict[str, Any]:
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        rows = await (await conn.execute(
            f"""SELECT {COLUMNS} {FROM} WHERE (%(user)s::uuid IS NULL OR d.user_id = %(user)s)
                ORDER BY u.display_name, d.enrolled_at DESC, d.id LIMIT %(limit)s""",
            {"user": user_id, "limit": 1000 if status else limit})).fetchall()
    out = [render(r) for r in rows if status is None or status_of(r) == status]
    return {"devices": out[:limit]}


@router.get("/devices/{device_id}", operation_id="getDevice")
async def get_device(request: Request, device_id: Annotated[str, Path(max_length=64)],
                     p: Principal = Depends(permit("device.read"))) -> dict[str, Any]:
    did = parse_device_id(device_id)
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        row = await one(conn, did)
        view = render(row)
        view["unsent_session_ids"] = await unsent_ids(conn, did) if row["unsent"] else []
    return view


@router.post("/devices/{device_id}/revoke", operation_id="revokeDevice")
async def revoke_device(request: Request, device_id: Annotated[str, Path(max_length=64)],
                        p: Principal = Depends(permit("device.manage"))) -> dict[str, Any]:
    fresh_sign_in(request, p)
    body: RevokeBody = parse(RevokeBody, await read_json(request, 4 * 1024))
    did = parse_device_id(device_id)
    rid = request.state.request_id
    async with request.app.state.db.as_principal(p, rid) as conn:
        row = await one(conn, did, lock=True)
        if row["revoked_at"] is None:
            await conn.execute(
                "UPDATE app.device SET revoked_at = now(), revoked_by = %s, revoke_reason = %s WHERE id = %s",
                (p.user_id, body.reason, did))
            jkt = await (await conn.execute("SELECT jkt FROM app.device WHERE id = %s", (did,))).fetchone()
            await audit.record(conn, p.org_id, str(p.user_id), "device.revoked", str(did),
                               {"user_id": str(row["user_id"]), "install_id": row["install_id"], "jkt": jkt["jkt"],
                                "reason": body.reason}, rid)
        if body.wipe and row["wipe_requested_at"] is None:
            lost, expected = await unsent_ids(conn, did), row["unsent"]
            if body.unsent_sessions != expected and (expected or body.unsent_sessions is not None):
                raise ApiError(409, "unsent_sessions",
                               f"this phone has {expected} sessions the server hasn't received in full; "
                               "a wipe loses them. Send unsent_sessions with that count to go ahead",
                               extra={"unsent_sessions": expected, "session_ids": lost})
            await order_wipe(conn, request, p, did, lost)
        row = await one(conn, did)
    return render(row)


async def order_wipe(conn, request: Request, p: Principal, did: UUID, lost: list[str]) -> None:
    dev = await (await conn.execute("SELECT install_id, jkt FROM app.device WHERE id = %s", (did,))).fetchone()
    key = await request.app.state.receipt_keys.current(conn, p.org_id)
    now = datetime.now(UTC)
    command = {"cmd": "wipe", "org_id": str(p.org_id), "device_id": str(did), "install_id": dev["install_id"],
               "jkt": dev["jkt"], "issued_at": now.isoformat().replace("+00:00", "Z")}
    await conn.execute(
        """UPDATE app.device SET wipe_jws = %s, wipe_requested_at = %s, wipe_requested_by = %s, wipe_unsent = %s
           WHERE id = %s""", (key.sign_wipe(command), now, p.user_id, lost, did))
    await audit.record(conn, p.org_id, str(p.user_id), "device.wipe_ordered", str(did),
                       {"kid": key.kid, "unsent_sessions": lost}, request.state.request_id)


async def wipe_order(conn, *, jkt: str | None = None, install_id: str | None = None) -> dict[str, Any]:
    """The problem members a refused call from a revoked device gets (`wipe`, `endorsements`) when a wipe
    was ordered for it; {} otherwise. Runs in the caller's org (RLS)."""
    if jkt is None and install_id is None:
        return {}
    row = await (await conn.execute(
        """SELECT wipe_jws FROM app.device WHERE wipe_jws IS NOT NULL
             AND (jkt = %s OR install_id = %s) ORDER BY wipe_requested_at DESC LIMIT 1""",
        (jkt, install_id))).fetchone()
    if row is None:
        return {}
    ends = await (await conn.execute(
        "SELECT endorsement FROM app.receipt_key WHERE endorsement IS NOT NULL ORDER BY version")).fetchall()
    return {"wipe": row["wipe_jws"], "endorsements": [e["endorsement"] for e in ends]}


def revoked(detail: str, order: dict[str, Any]) -> ApiError:
    return ApiError(403, "device_revoked", detail, extra=order)


def _claims(ack: str) -> dict[str, Any]:
    """The acknowledgement's payload before its signature is checked: which org and device to look up."""
    parts = ack.split(".")
    if len(parts) != 3:
        raise ApiError(400, "invalid_ack", "ack is not a compact JWS")
    try:
        claims = json.loads(b64u_decode(parts[1]))
    except (SignatureError, UnicodeDecodeError, json.JSONDecodeError):
        raise ApiError(400, "invalid_ack", "ack payload is not JSON") from None
    if not isinstance(claims, dict) or claims.get("cmd") != "wipe_ack":
        raise ApiError(400, "invalid_ack", "ack is not a wipe acknowledgement")
    return claims


@router.post("/devices/wipe-acks", operation_id="postWipeAck", status_code=204)
async def wipe_ack(request: Request) -> Response:
    """Unauthenticated: the phone has erased its tokens. The device key's signature is the proof."""
    body: AckBody = parse(AckBody, await read_json(request, 12 * 1024))
    claims = _claims(body.ack)
    try:
        org_id, device_id = UUID(str(claims.get("org_id"))), UUID(str(claims.get("device_id")))
    except ValueError:
        raise ApiError(400, "invalid_ack", "ack must name an org and a device") from None
    rid = request.state.request_id
    async with request.app.state.db.tx(org_id=org_id, request_id=rid) as conn:
        row = await (await conn.execute(
            """SELECT public_key, wipe_jws, wipe_confirmed_at FROM app.device
               WHERE org_id = %s AND id = %s""", (org_id, device_id))).fetchone()
        if row is None or row["wipe_jws"] is None:
            raise not_found("no wipe was ordered for this device")
        try:
            verify_jws(device_public_key(bytes(row["public_key"]) if row["public_key"] else None),
                       body.ack, WIPE_ACK_TYP)
        except SignatureError as e:
            raise ApiError(400, "invalid_ack", f"ack signature: {e}") from None
        if claims.get("command_sha256") != hashlib.sha256(row["wipe_jws"].encode()).hexdigest():
            raise ApiError(400, "invalid_ack", "ack is for another command")
        if row["wipe_confirmed_at"] is None:
            await conn.execute("UPDATE app.device SET wipe_confirmed_at = now() WHERE id = %s", (device_id,))
            wiped_at = claims.get("wiped_at")
            await audit.record(conn, org_id, f"device:{device_id}", "device.wipe_confirmed", str(device_id),
                               {"wiped_at": wiped_at if isinstance(wiped_at, str) else None}, rid)
    return Response(status_code=204)
