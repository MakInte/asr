"""Field guides (plan 3.6): a versioned list of documents per work function that the phone keeps offline.

* A guide has a title and the work functions it is for (none: everyone). Supervisors and admins make
  them (`POST /guides`) and upload files (`PUT /guides/{gid}/file`); each upload is a new version, kept
  in the object store (sealed.py) and never replaced, so a phone that synced version 3 can still fetch it.
* `GET /guides/manifest` is what the phone syncs: the caller's guides at their current versions, each with
  its SHA-256 and size, and an `etag` over the whole list. With `If-None-Match` equal to it, 304. A
  version bump, a new or retired guide, or a change of work functions changes the etag.
* Retiring a guide (`PATCH`, `retired: true`) drops it from manifests; its files stay.
* Each version's text is indexed for protocol retrieval (`fv:index_guide`, protocols.py, T7.26); its index
  state is in the version's `index` (null until the job has run).
* A new file or a change tells every phone and dashboard of the org with a `guide` event (no ids), so
  phones re-sync the manifest while they have signal.
"""

from __future__ import annotations

import hashlib
from typing import Annotated

from fastapi import APIRouter, Depends, Path, Request, Response
from fastapi.responses import JSONResponse
from pydantic import Field

from . import audit, protocols, sealed
from .events import emit_both
from .access import allows, permit
from .db import Principal
from .digest import jcs
from .faults import _Closed, parse
from .problems import ApiError, not_found, unavailable
from .sessions import read_body, read_json

router = APIRouter(tags=["guides"])

GDE = r"^gde_[0-9a-f]{32}$"
GuideId = Annotated[str, Path(pattern=GDE)]
Version = Annotated[int, Path(ge=1)]
CODE = r"^[a-z][a-z0-9_]{0,47}$"
TYPES = {"application/pdf": (b"%PDF-",), "image/png": (b"\x89PNG\r\n\x1a\n",), "image/jpeg": (b"\xff\xd8\xff",),
         "video/mp4": (), "text/markdown": ()}
MAX_GUIDE_BYTES = 100 * 1024 * 1024


class GuideBody(_Closed):
    title: Annotated[str, Field(min_length=1, max_length=200)]
    work_functions: Annotated[list[Annotated[str, Field(pattern=CODE)]], Field(max_length=50)] = []


class GuidePatch(_Closed):
    title: Annotated[str, Field(min_length=1, max_length=200)] | None = None
    work_functions: Annotated[list[Annotated[str, Field(pattern=CODE)]], Field(max_length=50)] | None = None
    retired: bool | None = None


GUIDE_COLS = "id, title, work_functions, current_version, retired_at, created_at"


async def _versions(conn, gid: str) -> list[dict]:
    rows = await (await conn.execute(
        "SELECT version, sha256, size, content_type, created_by, created_at, indexed_at, index_chunks, index_note "
        "FROM app.guide_version WHERE guide_id = %s ORDER BY version", (gid,))).fetchall()
    return [{"version": r["version"], "sha256": bytes(r["sha256"]).hex(), "size": r["size"],
             "content_type": r["content_type"], "created_by": str(r["created_by"]) if r["created_by"] else None,
             "created_at": r["created_at"].isoformat(),
             "index": None if r["indexed_at"] is None else {
                 "at": r["indexed_at"].isoformat(), "chunks": r["index_chunks"], "note": r["index_note"]}}
            for r in rows]


async def guide_view(conn, g: dict) -> dict:
    return {"id": g["id"], "title": g["title"], "work_functions": sorted(g["work_functions"]),
            "current_version": g["current_version"], "retired": g["retired_at"] is not None,
            "created_at": g["created_at"].isoformat(), "versions": await _versions(conn, g["id"])}


async def _check_functions(conn, codes: list[str]) -> None:
    found = {r["code"] for r in await (await conn.execute(
        "SELECT code FROM app.work_function WHERE code = ANY(%s::text[])", (codes,))).fetchall()}
    missing = sorted(set(codes) - found)
    if missing:
        raise ApiError(422, "unknown_work_function", f"no such work function: {', '.join(missing)}")


async def _guide(conn, gid: str, lock: bool = False) -> dict:
    row = await (await conn.execute(f"SELECT {GUIDE_COLS} FROM app.guide WHERE id = %s" + (" FOR UPDATE" if lock else ""),
                                    (gid,))).fetchone()
    if row is None:
        raise not_found("no such guide")
    return row


@router.post("/guides", operation_id="createGuide")
async def create_guide(request: Request, p: Principal = Depends(permit("guide.manage"))):
    body: GuideBody = parse(GuideBody, await read_json(request, 8192))
    codes = sorted(set(body.work_functions))
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        await _check_functions(conn, codes)
        row = await (await conn.execute(
            f"INSERT INTO app.guide (org_id, title, work_functions) VALUES (%s, %s, %s) RETURNING {GUIDE_COLS}",
            (p.org_id, body.title, codes))).fetchone()
        await audit.record(conn, p.org_id, str(p.user_id), "guide.created", row["id"], {"work_functions": codes},
                           request.state.request_id)
        out = await guide_view(conn, row)
    return JSONResponse(out, status_code=201)


@router.put("/guides/{gid}/file", operation_id="putGuideFile")
async def put_guide_file(gid: GuideId, request: Request, p: Principal = Depends(permit("guide.manage"))):
    """A new version of the guide's file; the previous versions stay."""
    settings = request.app.state.settings
    ctype = (request.headers.get("content-type") or "").split(";")[0].strip().lower()
    if ctype not in TYPES:
        raise ApiError(415, "unsupported_media_type", f"a guide is one of {', '.join(sorted(TYPES))}")
    data = await read_body(request, MAX_GUIDE_BYTES)
    if not data:
        raise ApiError(400, "invalid_request", "the file is empty")
    if TYPES[ctype] and not data.startswith(TYPES[ctype]):
        raise ApiError(415, "unsupported_media_type", f"the bytes are not {ctype}")
    if not settings.content_key_secret:
        raise unavailable("file storage is not configured (FV_CONTENT_KEY_SECRET)")
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        g = await _guide(conn, gid, lock=True)
        version = (g["current_version"] or 0) + 1
        key = f"guides/{p.org_id}/{gid}/{version}"
        await request.app.state.store.put(key, sealed.seal(settings.content_key_secret, str(p.org_id), key, data),
                                          "application/octet-stream")
        await conn.execute(
            """INSERT INTO app.guide_version (org_id, guide_id, version, object_key, sha256, size, content_type,
                                              created_by) VALUES (%s, %s, %s, %s, %s, %s, %s, %s)""",
            (p.org_id, gid, version, key, hashlib.sha256(data).digest(), len(data), ctype, p.user_id))
        g = await (await conn.execute(f"UPDATE app.guide SET current_version = %s WHERE id = %s RETURNING {GUIDE_COLS}",
                                      (version, gid))).fetchone()
        await audit.record(conn, p.org_id, str(p.user_id), "guide.version_added", gid,
                           {"version": version, "size": len(data)}, request.state.request_id)
        await protocols.enqueue_index(conn, p.org_id, gid, version)   # T7.26: its text, for retrieval
        out = await guide_view(conn, g)
        await emit_both(conn, p.org_id, "guide")
    return JSONResponse(out, status_code=201)


@router.patch("/guides/{gid}", operation_id="updateGuide")
async def update_guide(gid: GuideId, request: Request, p: Principal = Depends(permit("guide.manage"))):
    body: GuidePatch = parse(GuidePatch, await read_json(request, 8192))
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        g = await _guide(conn, gid, lock=True)
        codes = sorted(set(body.work_functions)) if body.work_functions is not None else g["work_functions"]
        if body.work_functions is not None:
            await _check_functions(conn, codes)
        retired = {None: g["retired_at"] is not None, True: True, False: False}[body.retired]
        g = await (await conn.execute(
            f"""UPDATE app.guide SET title = %s, work_functions = %s,
                    retired_at = CASE WHEN %s THEN coalesce(retired_at, now()) END
                WHERE id = %s RETURNING {GUIDE_COLS}""",
            (body.title or g["title"], codes, retired, gid))).fetchone()
        await audit.record(conn, p.org_id, str(p.user_id), "guide.changed", gid,
                           body.model_dump(exclude_none=True), request.state.request_id)
        out = await guide_view(conn, g)
        await emit_both(conn, p.org_id, "guide")
        return out


@router.get("/guides", operation_id="listGuides")
async def list_guides(request: Request, p: Principal = Depends(permit("guide.manage"))):
    """Every guide with every version, retired ones too (the setup tool's list)."""
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        rows = await (await conn.execute(f"SELECT {GUIDE_COLS} FROM app.guide ORDER BY title, id")).fetchall()
        return {"guides": [await guide_view(conn, g) for g in rows]}


@router.get("/guides/manifest", operation_id="getGuideManifest")
async def guide_manifest(request: Request, p: Principal = Depends(permit("guide.read"))):
    """The caller's guides at their current versions: those for every work function and those for one of
    theirs. Managers and auditors see every guide."""
    mine = request.state.access.work_functions
    every = allows(p.roles, "guide.manage") or "auditor" in p.roles
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        rows = await (await conn.execute(
            """SELECT g.id, g.title, g.work_functions, v.version, v.sha256, v.size, v.content_type
               FROM app.guide g JOIN app.guide_version v ON v.guide_id = g.id AND v.version = g.current_version
               WHERE g.retired_at IS NULL AND (%s OR g.work_functions = '{}' OR g.work_functions && %s::text[])
               ORDER BY g.title, g.id""", (every, sorted(mine)))).fetchall()
    guides = [{"id": r["id"], "title": r["title"], "work_functions": sorted(r["work_functions"]),
               "version": r["version"], "sha256": bytes(r["sha256"]).hex(), "size": r["size"],
               "content_type": r["content_type"],
               "href": f"/api/v1/guides/{r['id']}/versions/{r['version']}/content"} for r in rows]
    etag = '"' + hashlib.sha256(jcs(guides)).hexdigest()[:32] + '"'
    if request.headers.get("if-none-match") == etag:
        return Response(status_code=304, headers={"ETag": etag})
    return JSONResponse({"guides": guides, "etag": etag}, headers={"ETag": etag, "Cache-Control": "private, no-cache"})


@router.get("/guides/{gid}/versions/{version}/content", operation_id="getGuideContent")
async def guide_content(gid: GuideId, version: Version, request: Request, p: Principal = Depends(permit("guide.read"))):
    settings = request.app.state.settings
    if not settings.content_key_secret:
        raise unavailable("file storage is not configured (FV_CONTENT_KEY_SECRET)")
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        g = await _guide(conn, gid)
        every = allows(p.roles, "guide.manage") or "auditor" in p.roles
        if not every and g["work_functions"] and not set(g["work_functions"]) & request.state.access.work_functions:
            raise not_found("no such guide")
        v = await (await conn.execute("SELECT object_key, sha256, content_type FROM app.guide_version "
                                      "WHERE guide_id = %s AND version = %s", (gid, version))).fetchone()
    if v is None:
        raise not_found("no such version")
    data = sealed.unseal(settings.content_key_secret, str(p.org_id), v["object_key"],
                         await request.app.state.store.get(v["object_key"]))
    if hashlib.sha256(data).digest() != bytes(v["sha256"]):
        raise ApiError(500, "integrity_error", "the stored guide doesn't match its hash")
    return Response(data, media_type=v["content_type"],
                    headers={"ETag": f'"{bytes(v["sha256"]).hex()}"', "Cache-Control": "private, max-age=31536000, immutable"})
