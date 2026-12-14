"""Devices: enrolment, push token, location trail (openapi.yaml `devices`)."""

from __future__ import annotations

import base64
import binascii
import hashlib
from typing import Annotated, Literal
from uuid import UUID

import psycopg
from fastapi import APIRouter, Depends, Header, Path, Request, Response
from fastapi.responses import JSONResponse
from fieldvoice_core.session import TrailPoint, dump
from pydantic import BaseModel, ConfigDict, Field, ValidationError

from .auth import READ, UPLOAD
from .db import Database, Principal
from .deps import db, require
from .digest import parse_repr_digest
from .problems import ApiError, not_found
from .sessions import ULID_RE, iso, ndjson_lines, read_body, read_json, require_media_type, validation_errors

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


def device_view(row) -> dict:
    return {"device_id": str(row["id"]), "enrolled_at": iso(row["enrolled_at"])}


def check_dpop_key(p: Principal, jkt: str | None) -> None:
    """A DPoP request enrols the key it proved (T5.2): another key would leave the token bound to a key no
    device row holds."""
    if p.jkt is not None and jkt != p.jkt:
        raise ApiError(403, "device_key_mismatch", "public_key_spki is not the key that signed the DPoP proof")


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
    attestation = psycopg.types.json.Jsonb({"chain": reg.attestation_chain}) if reg.attestation_chain else None
    async with database.as_principal(p, request.state.request_id) as conn:
        row = await (await conn.execute(
            """INSERT INTO app.device (org_id, user_id, install_id, platform, manufacturer, model, os_sdk,
                   app_version, public_key, attestation, push_token)
               VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s)
               ON CONFLICT (org_id, install_id) DO NOTHING RETURNING id, enrolled_at, jkt""",
            (p.org_id, p.user_id, reg.install_id, reg.platform, reg.manufacturer, reg.model, reg.os_sdk,
             reg.app_version, spki, attestation, reg.fcm_token))).fetchone()
        if row is not None:
            check_dpop_key(p, row["jkt"])  # raising here rolls the insert back
            return JSONResponse(device_view(row), status_code=201)
        row = await (await conn.execute(
            "SELECT id, user_id, enrolled_at, revoked_at, jkt FROM app.device WHERE install_id = %s",
            (reg.install_id,))).fetchone()
    if row["user_id"] != p.user_id:
        raise ApiError(403, "device_not_owned", "this install is enrolled to another user")
    if row["revoked_at"] is not None:
        raise ApiError(403, "device_revoked", "this install was revoked; reinstall to enrol again")
    check_dpop_key(p, row["jkt"])
    return JSONResponse(device_view(row), status_code=200)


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


def batch_dup_or_conflict(batch_id: str, stored: bytes, sent: bytes, n_points: int) -> JSONResponse:
    if stored != sent:
        raise ApiError(409, "chunk_digest_mismatch", "this batch id is already stored with another digest")
    return JSONResponse({"status": "duplicate", "batch_id": batch_id, "points": n_points}, status_code=200)
