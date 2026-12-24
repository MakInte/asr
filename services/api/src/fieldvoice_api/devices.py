"""Devices: enrolment, push token, location trail (openapi.yaml `devices`)."""

from __future__ import annotations

import asyncio
import base64
import binascii
import hashlib
import logging
from typing import Annotated, Literal
from uuid import UUID

import psycopg
from fastapi import APIRouter, Depends, Header, Path, Request, Response
from fastapi.responses import JSONResponse
from fieldvoice_core.session import TrailPoint, dump
from pydantic import BaseModel, ConfigDict, Field, ValidationError

from . import audit, config, fastpath
from .attestation import StatusUnavailable, Verdict
from .auth import READ, UPLOAD
from .db import Database, Principal
from .deps import db, require
from .digest import parse_repr_digest
from .dpop import b64u
from .problems import ApiError, not_found, unavailable
from .revocation import revoked, wipe_order
from .sessions import ULID_RE, iso, ndjson_lines, read_body, read_json, require_media_type, validation_errors
from .signing import HPKE_ALG

log = logging.getLogger(__name__)
router = APIRouter(tags=["devices"])
DeviceId = Annotated[str, Path(min_length=1, max_length=64)]


class DeviceRegistration(BaseModel):
    model_config = ConfigDict(extra="forbid")  # 11 §3.6 rule 4
    install_id: Annotated[str, Field(min_length=1, max_length=64)]
    platform: Literal["android"]
    manufacturer: Annotated[str, Field(max_length=200)]
    model: Annotated[str, Field(max_length=200)]
    os_sdk: Annotated[int, Field(ge=29)]
    app_version: Annotated[str, Field(max_length=100)]
    public_key_spki: Annotated[str, Field(max_length=4096)]
    attestation_chain: Annotated[list[Annotated[str, Field(max_length=16384)]], Field(max_length=10)] | None = None
    fcm_token: Annotated[str, Field(max_length=4096)] | None = None


class PushTokenRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")
    fcm_token: Annotated[str, Field(min_length=1, max_length=4096)]


async def device_view(conn, request: Request, p: Principal, row) -> dict:
    """With the org's current receipt key, which the phone pins (T5.4, 12 R4), and its current upload key if
    it has one, signed by that receipt key (T5.7): with it, an API 35+ phone turns hardened mode on."""
    keys = request.app.state.receipt_keys
    key = await keys.current(conn, p.org_id)
    view = {"device_id": str(row["id"]), "enrolled_at": iso(row["enrolled_at"]), "receipt_key": key.public()}
    up = await (await conn.execute(
        "SELECT kid, jwk FROM app.upload_key ORDER BY version DESC LIMIT 1")).fetchone()  # RLS: the caller's org
    if up is not None:
        view["upload_key"] = {"kid": up["kid"], "jwk": up["jwk"], "alg": HPKE_ALG,
                              "jws": key.sign_upload_key(up["kid"], up["jwk"]),
                              "endorsements": await keys.endorsements(conn)}
    return view


def check_dpop_key(p: Principal, jkt: str | None) -> None:
    """A DPoP request enrols the key it proved (T5.2): another key would leave the token bound to a key no
    device row holds."""
    if p.jkt is not None and jkt != p.jkt:
        raise ApiError(403, "device_key_mismatch", "public_key_spki is not the key that signed the DPoP proof")


@router.get("/devices/attestation-challenge", operation_id="getAttestationChallenge")
async def attestation_challenge(request: Request):
    """Unauthenticated: the phone makes its device key before it signs in (the key signs the token request's
    DPoP proof), so it fetches the challenge first (10 §6.1 step 1). Stateless and cheap."""
    att = request.app.state.attestor
    return JSONResponse({"challenge": b64u(att.challenges.issue()), "expires_in": att.challenges.ttl},
                        headers={"Cache-Control": "no-store"})


def attestation_refused(v: Verdict, install_id: str) -> ApiError:
    return ApiError(403, "attestation_failed",
                    f"key attestation failed ({v.code}): {v.detail}. An admin can allow this install once with "
                    f"`fieldvoice-admin allow-unattested <org> {install_id} <reason>`.",
                    extra={"reason": v.code, "install_id": install_id})


@router.post("/devices", operation_id="registerDevice")
async def register_device(request: Request, p: Principal = Depends(require(READ, enrolment=True)),
                          database: Database = Depends(db),
                          idempotency_key: Annotated[str | None, Header(alias="Idempotency-Key", max_length=64)] = None):
    # Idempotent on install_id, which makes a stored Idempotency-Key ledger unnecessary for this route.
    try:
        reg = DeviceRegistration.model_validate(await read_json(request, 128 * 1024))
    except ValidationError as e:
        raise ApiError(400, "invalid_request", "body is not a valid registration", errors=validation_errors(e)) from e
    try:
        spki = base64.b64decode(reg.public_key_spki, validate=True)
    except (binascii.Error, ValueError) as e:
        raise ApiError(422, "schema_invalid_fields", "public_key_spki must be base64") from e
    rid = request.state.request_id
    async with database.as_principal(p, rid) as conn:
        row = await existing_device(conn, reg.install_id)
        if row is not None:  # a repeat: the attestation was judged when the row was made
            return await confirm_existing(conn, request, p, row)

    # Attestation (T5.3) before the transaction: it may fetch Google's revocation list.
    settings = request.app.state.settings
    try:
        verdict: Verdict = await asyncio.to_thread(request.app.state.attestor.verify, reg.attestation_chain, spki)
    except StatusUnavailable as e:
        raise unavailable(str(e)) from e
    if verdict.ok:
        status = "dev" if verdict.dev_flag else "verified"
    else:
        status = "override" if settings.attestation_required else "failed"
    attestation = {"chain": reg.attestation_chain, "verdict": verdict.summary()} if reg.attestation_chain else \
        {"verdict": verdict.summary()}

    try:
        async with database.as_principal(p, rid) as conn:
            row = await (await conn.execute(
                """INSERT INTO app.device (org_id, user_id, install_id, platform, manufacturer, model, os_sdk,
                       app_version, public_key, attestation, attestation_status, push_token)
                   VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s)
                   ON CONFLICT (org_id, install_id) DO NOTHING RETURNING id, enrolled_at, jkt""",
                (p.org_id, p.user_id, reg.install_id, reg.platform, reg.manufacturer, reg.model, reg.os_sdk,
                 reg.app_version, spki, psycopg.types.json.Jsonb(attestation), status, reg.fcm_token))).fetchone()
            if row is None:  # a concurrent registration of this install won
                return await confirm_existing(conn, request, p, await existing_device(conn, reg.install_id))
            # Raising in either rolls the insert back, and with it the override's use.
            if status == "override":
                await use_override(conn, reg.install_id, row["id"], verdict)
            check_dpop_key(p, row["jkt"])
            await refuse_revoked_key(conn, row["jkt"])
            await audit.record(conn, p.org_id, str(p.user_id), "device.registered", str(row["id"]),
                               {"install_id": reg.install_id, "attestation_status": status, "jkt": row["jkt"]}, rid)
            return JSONResponse(await device_view(conn, request, p, row), status_code=201)
    except RevokedKey as e:
        # After the insert rolled back, so the attempt itself stays on record.
        await audit.record_refusal(database, p, "device.revoked_key_refused", reg.install_id, {"jkt": e.jkt}, rid)
        raise


class RevokedKey(ApiError):
    def __init__(self, jkt: str, order: dict | None = None) -> None:
        super().__init__(403, "device_revoked", "this device key was revoked; reinstall to enrol a new key",
                         extra=order)
        self.jkt = jkt


async def refuse_revoked_key(conn, jkt: str | None) -> None:
    """A key some revoked device holds can't enrol again under a new install_id (raising rolls the insert
    back): revocation is of the key, which whoever kept the old phone's tokens still has."""
    if jkt is None:
        return
    revoked = await (await conn.execute(
        "SELECT 1 FROM app.device WHERE jkt = %s AND revoked_at IS NOT NULL LIMIT 1", (jkt,))).fetchone()
    if revoked is not None:
        raise RevokedKey(jkt, await wipe_order(conn, jkt=jkt))


async def existing_device(conn, install_id: str):
    return await (await conn.execute(
        "SELECT id, user_id, install_id, enrolled_at, revoked_at, jkt FROM app.device WHERE install_id = %s",
        (install_id,))).fetchone()


async def confirm_existing(conn, request: Request, p: Principal, row) -> JSONResponse:
    if row["user_id"] != p.user_id:
        raise ApiError(403, "device_not_owned", "this install is enrolled to another user")
    if row["revoked_at"] is not None:
        raise revoked("this install was revoked; reinstall to enrol again",
                      await wipe_order(conn, install_id=row["install_id"], jkt=row["jkt"]))
    check_dpop_key(p, row["jkt"])
    return JSONResponse(await device_view(conn, request, p, row), status_code=200)


async def use_override(conn, install_id: str, device_id: UUID, verdict: Verdict) -> None:
    """10 §6.5: no valid attestation, so the enrolment needs an unused admin override for this install."""
    o = await (await conn.execute(
        """UPDATE app.attestation_override SET used_at = now(), device_id = %s
           WHERE install_id = %s AND used_at IS NULL RETURNING reason, granted_by""",
        (device_id, install_id))).fetchone()
    if o is None:
        raise attestation_refused(verdict, install_id)
    log.warning("device %s enrolled without a valid attestation (%s: %s) under the override by %s: %s",
                device_id, verdict.code, verdict.detail, o["granted_by"], o["reason"])


async def own_device_or_404(conn, p: Principal, device_id: str) -> UUID:
    try:
        did = UUID(device_id)
    except ValueError:
        raise not_found("no such device") from None
    row = await (await conn.execute(
        "SELECT id FROM app.device WHERE id = %s AND user_id = %s AND revoked_at IS NULL", (did, p.user_id))).fetchone()
    if row is None:
        raise not_found("no such device")
    return did


@router.put("/devices/{id}/push-token", operation_id="putPushToken")
async def put_push_token(id: DeviceId, request: Request, p: Principal = Depends(require(READ)),
                         database: Database = Depends(db)):
    try:
        body = PushTokenRequest.model_validate(await read_json(request, 16 * 1024))
    except ValidationError as e:
        raise ApiError(400, "invalid_request", "body is not a valid push token", errors=validation_errors(e)) from e
    async with database.as_principal(p, request.state.request_id) as conn:
        did = await own_device_or_404(conn, p, id)
        await conn.execute("UPDATE app.device SET push_token = %s WHERE id = %s", (body.fcm_token, did))
    return Response(status_code=204)


@router.put("/devices/{id}/trail/{batch_id}", operation_id="putTrailBatch")
async def put_trail_batch(
    id: DeviceId, batch_id: Annotated[str, Path(pattern=ULID_RE)], request: Request,
    repr_digest_header: Annotated[str | None, Header(alias="Repr-Digest")] = None,
    p: Principal = Depends(require(UPLOAD, READ)), database: Database = Depends(db),
):
    declared = parse_repr_digest(repr_digest_header)
    require_media_type(request, "application/x-ndjson")
    rid = request.state.request_id
    async with database.as_principal(p, rid) as conn:
        did = await own_device_or_404(conn, p, id)
        await check_batch_allowed(conn, p, did, batch_id)
        dup = await (await conn.execute(
            "SELECT sha256, n_points FROM app.trail_batch WHERE device_id = %s AND batch_id = %s",
            (did, batch_id))).fetchone()
    if dup is not None:
        return batch_dup_or_conflict(batch_id, bytes(dup["sha256"]), declared, dup["n_points"])

    body = await read_body(request, request.app.state.settings.max_ndjson_bytes)
    actual = hashlib.sha256(body).digest()
    if actual != declared:
        raise ApiError(422, "digest_mismatch", "body does not match Repr-Digest")
    points, errors = [], []
    for n, obj in ndjson_lines(body):
        try:
            points.append(TrailPoint.model_validate(obj))
        except ValidationError as e:
            errors += validation_errors(e, prefix=f"/{n}")
    if errors:
        raise ApiError(422, "schema_invalid_fields", "points do not match trail-point.schema.json", errors=errors)

    async with database.as_principal(p, rid) as conn:
        did = await own_device_or_404(conn, p, id)
        stored = 0
        for pt in points:  # deduplicated on (device, boot, t_mono_ns)
            cur = await conn.execute(
                """INSERT INTO app.device_trail (org_id, device_id, boot, t_mono_ns, t_utc, geom, accuracy_m,
                       speed_mps, bearing_deg, alt_m, provider, tier, cum_dist_m, payload)
                   VALUES (%s, %s, %s, %s, to_timestamp(%s / 1000.0),
                           ST_SetSRID(ST_MakePoint(%s, %s), 4326)::geography, %s, %s, %s, %s, %s, %s, %s, %s)
                   ON CONFLICT DO NOTHING""",
                (p.org_id, did, pt.boot, pt.t_mono_ns, pt.fix_utc_ms, pt.lon, pt.lat, pt.acc_m, pt.speed_mps,
                 pt.bearing_deg, pt.alt_m, pt.provider, pt.tier, pt.cum_dist_m, psycopg.types.json.Jsonb(dump(pt))))
            stored += cur.rowcount
        if stored:
            await fastpath.place_late(conn, did)
        ins = await (await conn.execute(
            """INSERT INTO app.trail_batch (org_id, device_id, batch_id, sha256, n_points)
               VALUES (%s, %s, %s, %s, %s) ON CONFLICT DO NOTHING RETURNING n_points""",
            (p.org_id, did, batch_id, actual, stored))).fetchone()
        if ins is None:  # a racing PUT of the same batch won; its rows and ours are the same points
            dup = await (await conn.execute(
                "SELECT sha256, n_points FROM app.trail_batch WHERE device_id = %s AND batch_id = %s",
                (did, batch_id))).fetchone()
            return batch_dup_or_conflict(batch_id, bytes(dup["sha256"]), actual, dup["n_points"])
    return JSONResponse({"status": "stored", "batch_id": batch_id, "points": stored}, status_code=201)


# ---- which trail batches the server takes (SEC-29) ----------------------------------------------

CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"


def lead_batch_id(session_id: str) -> str:
    """The batch id of an urgent session's lead-in (the minutes before the hint, sent right after the open):
    the session's ULID time, then 80 bits of SHA-256("fv-trail-lead:" + id). The phone derives the same."""
    n = int.from_bytes(hashlib.sha256(b"fv-trail-lead:" + session_id.encode()).digest()[:10], "big")
    return session_id[:10] + "".join(CROCKFORD[(n >> (75 - 5 * i)) & 31] for i in range(16))


async def batch_kind(conn, device_id: UUID, batch_id: str) -> str:
    """`report`: the batch id is a session of this device (its sealed slice). `lead`: the lead-in of an
    urgent session of this device. `shift`: anything else, a slice sent during a shift."""
    if await (await conn.execute("SELECT 1 FROM app.session WHERE id = %s AND device_id = %s",
                                 (batch_id, device_id))).fetchone():
        return "report"
    rows = await (await conn.execute(
        "SELECT id FROM app.session WHERE device_id = %s AND urgent_hint AND left(id, 10) = %s",
        (device_id, batch_id[:10]))).fetchall()
    return "lead" if any(lead_batch_id(r["id"]) == batch_id for r in rows) else "shift"


async def check_batch_allowed(conn, p: Principal, device_id: UUID, batch_id: str) -> None:
    """SEC-29: the trail leaves the phone with a report (its slice, or an urgent session's lead-in). A batch
    sent during a shift is taken only when the org turned `shift_trail_upload` on for this worker."""
    if await batch_kind(conn, device_id, batch_id) != "shift":
        return
    eff = await config.effective_for(conn, p, device_id)
    if not eff.settings["shift_trail_upload"]:
        raise ApiError(403, "trail_upload_off",
                       "this organization takes the trail only with reports (shift_trail_upload is off)")


def batch_dup_or_conflict(batch_id: str, stored: bytes, sent: bytes, n_points: int) -> JSONResponse:
    if stored != sent:
        raise ApiError(409, "chunk_digest_mismatch", "this batch id is already stored with another digest")
    return JSONResponse({"status": "duplicate", "batch_id": batch_id, "points": n_points}, status_code=200)
