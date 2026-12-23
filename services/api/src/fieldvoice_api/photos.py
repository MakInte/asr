"""Photos (plan 3.4, APP-PHO-1..4).

`PUT /photos/{photo_id}`: the image bytes, with the phone's signed manifest in two headers:
`Photo-Manifest` (base64url of the manifest JSON) and `Photo-Signature` (the enrolled device key's
detached ES256 JWS, typ `fv-photo+jws`, over the manifest's JCS bytes). The manifest names the photo, its
SHA-256 and size, when and where it was taken and what it is for; the api checks the bytes against it
and stores time and place from it. EXIF in the file is never read.

The bytes are encrypted (sealed.py) before they go to the object store. `GET /photos/{photo_id}/content`
returns them decrypted, after checking the hash.

The place is checked against the device's own location trail around `taken_at` (`trail_check`). A
mismatch is recorded and shown, not refused.

An after photo may pair with a before photo of the same fault (`pair_of`); a drawing is a PNG layer on
top of a photo (`drawing_of`). Fault transitions to `remediated` need an after photo when the org's
`after_photo_required` is on (faults.py).

With the org's `photo_captions` on (T7.28, captions.py), a stored photo is queued for a machine-made caption.
`caption` is null until the model has written one. `GET /photos/search` finds photos by their captions.
"""

from __future__ import annotations

import base64
import binascii
import hashlib
import json
from datetime import UTC, datetime, timedelta
from typing import Annotated, Literal
from uuid import UUID

from fastapi import APIRouter, Depends, Path, Query, Request, Response
from fastapi.responses import JSONResponse
from pydantic import Field, ValidationError

from . import audit, captions, feed, sealed
from .access import permit
from .auth import READ, UPLOAD
from .db import Principal
from .events import emit_both
from .faults import _Closed
from .problems import ApiError, not_found, unavailable
from .sessions import ULID_RE, read_body, validation_errors
from .signing import PHOTO_TYP, SignatureError, verify_manifest

router = APIRouter(tags=["photos"])

PhotoId = Annotated[str, Path(pattern=ULID_RE)]
FLT = r"^flt_[0-9a-f]{32}$"
MAGIC = {"image/jpeg": (b"\xff\xd8\xff",), "image/png": (b"\x89PNG\r\n\x1a\n",), "image/webp": (b"RIFF",)}
TRAIL_WINDOW = timedelta(minutes=10)   # the trail fix nearest in time, within this, is compared
TRAIL_SLACK_M = 100.0                  # plus both fixes' accuracy
FUTURE_SLACK = timedelta(minutes=5)


class PhotoManifest(_Closed):
    v: Literal[1]
    photo_id: Annotated[str, Field(pattern=ULID_RE)]
    device_id: UUID
    sha256: Annotated[str, Field(pattern=r"^[0-9a-f]{64}$")]
    size: Annotated[int, Field(gt=0)]
    content_type: Literal["image/jpeg", "image/png", "image/webp"]
    taken_at_utc_ms: Annotated[int, Field(gt=0)]
    lat: Annotated[float, Field(ge=-90, le=90)]
    lon: Annotated[float, Field(ge=-180, le=180)]
    acc_m: Annotated[float, Field(ge=0, le=100_000)] | None = None
    kind: Literal["before", "after", "during"]
    layer: Literal["photo", "drawing"] = "photo"
    flag_id: Annotated[str, Field(pattern=FLT)] | None = None
    session_id: Annotated[str, Field(pattern=ULID_RE)] | None = None
    pair_of: Annotated[str, Field(pattern=ULID_RE)] | None = None
    drawing_of: Annotated[str, Field(pattern=ULID_RE)] | None = None


COLS = """id, flag_id, session_id, kind, layer, pair_of, drawing_of, object_key, sha256, size, content_type,
          taken_at, ST_X(geom::geometry) AS lon, ST_Y(geom::geometry) AS lat, acc_m, device_id, uploaded_by,
          manifest, manifest_jws, trail_check, trail_distance_m, created_at, content_deleted_at"""


def view(r) -> dict:
    return {"id": r["id"], "flag_id": r["flag_id"], "session_id": r["session_id"], "kind": r["kind"],
            "layer": r["layer"], "pair_of": r["pair_of"], "drawing_of": r["drawing_of"],
            "sha256": bytes(r["sha256"]).hex(), "size": r["size"], "content_type": r["content_type"],
            "taken_at": r["taken_at"].isoformat(), "point": {"type": "Point", "coordinates": [r["lon"], r["lat"]]},
            "acc_m": r["acc_m"], "device_id": str(r["device_id"]), "uploaded_by": str(r["uploaded_by"]),
            "trail_check": r["trail_check"], "trail_distance_m": r["trail_distance_m"],
            "created_at": r["created_at"].isoformat(),
            "content_deleted_at": r["content_deleted_at"].isoformat() if r["content_deleted_at"] else None,
            "caption": captions.view(r.get("caption"))}   # T7.28; rows read through captions.attach


def _header_manifest(request: Request) -> tuple[dict, str]:
    raw, jws = request.headers.get("Photo-Manifest"), request.headers.get("Photo-Signature")
    if not raw or not jws:
        raise ApiError(400, "invalid_request", "Photo-Manifest and Photo-Signature headers are required")
    try:
        manifest = json.loads(base64.urlsafe_b64decode(raw + "=" * (-len(raw) % 4)))
    except (binascii.Error, ValueError, UnicodeDecodeError) as e:
        raise ApiError(400, "invalid_request", "Photo-Manifest is not base64url JSON") from e
    if not isinstance(manifest, dict):
        raise ApiError(400, "invalid_request", "Photo-Manifest is not a JSON object")
    return manifest, jws


async def trail_check(conn, device_id: UUID, taken_at: datetime, lon: float, lat: float,
                      acc_m: float | None) -> tuple[str, float | None]:
    """`match` when the device's trail fix nearest in time (within TRAIL_WINDOW) is within
    TRAIL_SLACK_M plus both accuracies of the manifest's place; `mismatch` otherwise; `no_trail` when
    there's no fix that close in time."""
    row = await (await conn.execute(
        """SELECT ST_Distance(geom, ST_SetSRID(ST_MakePoint(%(lon)s, %(lat)s), 4326)::geography) AS d, accuracy_m
           FROM app.device_trail
           WHERE device_id = %(dev)s AND t_utc BETWEEN %(t)s - %(w)s AND %(t)s + %(w)s
           ORDER BY abs(extract(epoch FROM t_utc - %(t)s)) LIMIT 1""",
        {"lon": lon, "lat": lat, "dev": device_id, "t": taken_at, "w": TRAIL_WINDOW})).fetchone()
    if row is None:
        return "no_trail", None
    slack = TRAIL_SLACK_M + (acc_m or 0) + (row["accuracy_m"] or 0)
    return ("match" if row["d"] <= slack else "mismatch"), round(float(row["d"]), 1)


async def _linked(conn, p: Principal, m: PhotoManifest) -> None:
    """The fault, Session, before photo and drawn-on photo the manifest names exist and fit."""
    if m.flag_id is None and m.session_id is None:
        raise ApiError(422, "unlinked_photo", "a photo belongs to a fault, a Session or both")
    if m.flag_id and await (await conn.execute("SELECT 1 FROM app.hazard_flag WHERE id = %s",
                                               (m.flag_id,))).fetchone() is None:
        raise ApiError(422, "unknown_flag", "no such fault")
    if m.session_id:
        s = await (await conn.execute("SELECT user_id, device_id FROM app.session WHERE id = %s",
                                      (m.session_id,))).fetchone()
        if s is None or s["user_id"] != p.user_id:
            raise ApiError(422, "unknown_session", "no such Session of yours")
        if s["device_id"] != m.device_id:   # T7.7: taken during the recording, so on the phone that recorded it
            raise ApiError(422, "unknown_session", "the Session was recorded on another device")
    if m.pair_of:
        if m.kind != "after" or m.layer != "photo":
            raise ApiError(422, "invalid_pair", "only an after photo pairs with a before photo")
        b = await (await conn.execute("SELECT kind, layer, flag_id FROM app.photo WHERE id = %s",
                                      (m.pair_of,))).fetchone()
        if b is None or b["kind"] != "before" or b["layer"] != "photo" or b["flag_id"] != m.flag_id or not m.flag_id:
            raise ApiError(422, "invalid_pair", "pair_of must be a before photo of the same fault")
    if (m.layer == "drawing") != (m.drawing_of is not None):
        raise ApiError(422, "invalid_drawing", "a drawing names the photo it's drawn on, and only a drawing does")
    if m.drawing_of:
        if m.content_type != "image/png":
            raise ApiError(422, "invalid_drawing", "a drawing is a PNG")
        b = await (await conn.execute("SELECT layer, flag_id, session_id FROM app.photo WHERE id = %s",
                                      (m.drawing_of,))).fetchone()
        if b is None or b["layer"] != "photo" or (b["flag_id"], b["session_id"]) != (m.flag_id, m.session_id):
            raise ApiError(422, "invalid_drawing", "drawing_of must be a photo of the same fault and Session")


@router.put("/photos/{photo_id}", operation_id="putPhoto")
async def put_photo(photo_id: PhotoId, request: Request,
                    p: Principal = Depends(permit("photo.upload", UPLOAD, READ))):
    """Store a photo (idempotent: the same manifest again answers 200 with the stored photo)."""
    settings = request.app.state.settings
    raw_manifest, jws = _header_manifest(request)
    try:
        m = PhotoManifest.model_validate(raw_manifest)
    except ValidationError as e:
        raise ApiError(422, "schema_invalid_fields", "the photo manifest is not valid",
                       errors=validation_errors(e, "/manifest")) from None
    if m.photo_id != photo_id:
        raise ApiError(422, "manifest_mismatch", "the manifest is for another photo")
    body = await read_body(request, settings.max_photo_bytes)
    if len(body) != m.size or hashlib.sha256(body).hexdigest() != m.sha256:
        raise ApiError(422, "manifest_mismatch", "the bytes don't match the manifest's size and sha256")
    if not body.startswith(MAGIC[m.content_type]) or (m.content_type == "image/webp" and body[8:12] != b"WEBP"):
        raise ApiError(415, "unsupported_media_type", f"the bytes are not {m.content_type}")
    taken_at = datetime.fromtimestamp(m.taken_at_utc_ms / 1000, UTC)
    if taken_at > datetime.now(UTC) + FUTURE_SLACK:
        raise ApiError(422, "manifest_mismatch", "taken_at is in the future")
    if not settings.content_key_secret:
        raise unavailable("photo storage is not configured (FV_CONTENT_KEY_SECRET)")
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        prev = await (await conn.execute(f"SELECT {COLS} FROM app.photo WHERE id = %s", (photo_id,))).fetchone()
        if prev is not None:
            if prev["uploaded_by"] != p.user_id or prev["manifest"] != raw_manifest:   # ECDSA signatures vary
                raise ApiError(409, "photo_exists", "a different photo already has this id")
            (prev,) = await captions.attach(conn, [prev])
            return JSONResponse(view(prev), headers={"Idempotent-Replayed": "true"})
        dev = await (await conn.execute("SELECT user_id, public_key, revoked_at FROM app.device WHERE id = %s",
                                        (m.device_id,))).fetchone()
        if dev is None or dev["user_id"] != p.user_id or dev["revoked_at"] is not None:
            raise ApiError(422, "manifest_signature_invalid", "the manifest names no active device of yours")
        try:
            verify_manifest(bytes(dev["public_key"]) if dev["public_key"] else None, jws, raw_manifest, PHOTO_TYP)
        except SignatureError as e:
            raise ApiError(422, "manifest_signature_invalid", f"Photo-Signature doesn't verify: {e}") from e
        await _linked(conn, p, m)
        check, dist = await trail_check(conn, m.device_id, taken_at, m.lon, m.lat, m.acc_m)
        key = f"photos/{p.org_id}/{photo_id}"
        await request.app.state.store.put(key, sealed.seal(settings.content_key_secret, str(p.org_id), key, body),
                                          "application/octet-stream")
        row = await (await conn.execute(
            f"""INSERT INTO app.photo (org_id, id, flag_id, session_id, kind, layer, pair_of, drawing_of, object_key,
                                       key_version, sha256, size, content_type, taken_at, geom, acc_m, device_id,
                                       uploaded_by, manifest, manifest_jws, trail_check, trail_distance_m)
                VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s,
                        ST_SetSRID(ST_MakePoint(%s, %s), 4326)::geography, %s, %s, %s, %s, %s, %s, %s)
                RETURNING {COLS}""",
            (p.org_id, photo_id, m.flag_id, m.session_id, m.kind, m.layer, m.pair_of, m.drawing_of, key,
             sealed.VERSION, bytes.fromhex(m.sha256), m.size, m.content_type, taken_at, m.lon, m.lat, m.acc_m,
             m.device_id, p.user_id, json.dumps(raw_manifest), jws, check, dist))).fetchone()
        await audit.record(conn, p.org_id, str(p.user_id), "photo.stored", photo_id,
                           {"flag_id": m.flag_id, "kind": m.kind, "layer": m.layer, "trail_check": check},
                           request.state.request_id)
        if m.flag_id:
            await emit_both(conn, p.org_id, "hazard_flag")
        await feed.photo_added(conn, p.org_id, row, p.user_id)   # T7.14
        if m.layer == "photo" and await captions.wanted(conn, p.org_id):   # T7.28
            await captions.enqueue(conn, p.org_id, photo_id)
    return JSONResponse(view(row), status_code=201)


async def _visible(conn, photo_id: str) -> dict:
    """The photo, if the caller may see it: RLS on photos, and the fault or Session it belongs to visible
    to them too (territories, own Sessions)."""
    row = await (await conn.execute(
        f"""SELECT {COLS} FROM app.photo ph
            WHERE id = %s AND (flag_id IS NULL OR EXISTS (SELECT 1 FROM app.hazard_flag f WHERE f.id = ph.flag_id))
              AND (flag_id IS NOT NULL OR EXISTS (SELECT 1 FROM app.session s WHERE s.id = ph.session_id))""",
        (photo_id,))).fetchone()
    if row is None:
        raise not_found("no such photo")
    return row


@router.get("/photos", operation_id="listPhotos")
async def list_photos(request: Request, p: Principal = Depends(permit("photo.read")),
                      flag_id: Annotated[str | None, Query(pattern=FLT)] = None,
                      session_id: Annotated[str | None, Query(pattern=ULID_RE)] = None):
    """A fault's or a Session's photos, oldest first, drawings after the photo they're on."""
    if (flag_id is None) == (session_id is None):
        raise ApiError(422, "invalid_request", "give flag_id or session_id")
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        parent = (await (await conn.execute("SELECT 1 FROM app.hazard_flag WHERE id = %s", (flag_id,))).fetchone()
                  if flag_id else
                  await (await conn.execute("SELECT 1 FROM app.session WHERE id = %s", (session_id,))).fetchone())
        if parent is None:
            raise not_found("no such fault" if flag_id else "no such Session")
        rows = await (await conn.execute(
            f"SELECT {COLS} FROM app.photo WHERE " + ("flag_id = %s" if flag_id else "session_id = %s")
            + " ORDER BY coalesce(drawing_of, id), layer DESC, taken_at", (flag_id or session_id,))).fetchall()
        rows = await captions.attach(conn, rows)
    return {"photos": [view(r) for r in rows]}


@router.get("/sessions/{sid}/photos", operation_id="listSessionPhotos")
async def list_session_photos(sid: Annotated[str, Path(pattern=ULID_RE)], request: Request,
                              p: Principal = Depends(permit("photo.read"))):
    """The photos taken during a Session's recording (T7.7), each with its own signed fix and trail check."""
    return await list_photos(request, p, session_id=sid)


SEARCH_SQL = f"""
SELECT {COLS}, c.rank FROM app.photo ph
JOIN (SELECT photo_id, ts_rank(search, q) AS rank FROM app.photo_caption, websearch_to_tsquery('english', %(q)s) q
      WHERE search @@ q) c ON c.photo_id = ph.id
WHERE ph.content_deleted_at IS NULL
  AND (ph.flag_id IS NULL OR EXISTS (SELECT 1 FROM app.hazard_flag f WHERE f.id = ph.flag_id))
  AND (ph.flag_id IS NOT NULL OR EXISTS (SELECT 1 FROM app.session s WHERE s.id = ph.session_id))
ORDER BY rank DESC, ph.taken_at DESC LIMIT %(limit)s"""


@router.get("/photos/search", operation_id="searchPhotos")
async def search_photos(request: Request, q: Annotated[str, Query(min_length=2, max_length=200)],
                        p: Principal = Depends(permit("photo.read")),
                        limit: Annotated[int, Query(ge=1, le=100)] = 20):
    """Photos whose machine-made caption or tags match `q` (T7.28; Postgres web-search syntax: words,
    "a phrase", -not), best match first. Only photos the caller may see, with their files still stored."""
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        rows = await (await conn.execute(SEARCH_SQL, {"q": q, "limit": limit})).fetchall()
        rows = await captions.attach(conn, rows)
    return {"photos": [view(r) for r in rows]}


@router.get("/photos/{photo_id}", operation_id="getPhoto")
async def get_photo(photo_id: PhotoId, request: Request, p: Principal = Depends(permit("photo.read"))):
    """The photo's details, with the signed manifest it was stored under."""
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        (row,) = await captions.attach(conn, [await _visible(conn, photo_id)])
    return {**view(row), "manifest": row["manifest"], "manifest_jws": row["manifest_jws"]}


@router.get("/photos/{photo_id}/content", operation_id="getPhotoContent")
async def get_photo_content(photo_id: PhotoId, request: Request, p: Principal = Depends(permit("photo.read"))):
    settings = request.app.state.settings
    if not settings.content_key_secret:
        raise unavailable("photo storage is not configured (FV_CONTENT_KEY_SECRET)")
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        row = await _visible(conn, photo_id)
    if row["content_deleted_at"] is not None:
        raise ApiError(410, "gone", f"the photo's file was deleted under the retention rule on "
                                    f"{row['content_deleted_at']:%Y-%m-%d}")
    try:
        data = sealed.unseal(settings.content_key_secret, str(p.org_id), row["object_key"],
                             await request.app.state.store.get(row["object_key"]))
    except (KeyError, FileNotFoundError):
        raise ApiError(410, "gone", "the photo's file is no longer stored") from None
    except sealed.SealError as e:
        raise ApiError(500, "integrity_error", f"the stored photo doesn't open: {e}") from None
    if hashlib.sha256(data).digest() != bytes(row["sha256"]):
        raise ApiError(500, "integrity_error", "the stored photo doesn't match its hash")
    return Response(data, media_type=row["content_type"],
                    headers={"Cache-Control": "private, no-store", "ETag": f'"{bytes(row["sha256"]).hex()}"'})
