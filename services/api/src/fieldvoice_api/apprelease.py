"""The phone app's release on this appliance (Rscribe T8.11, T6.7): the in-app "update available" check.

    GET /app/release        the newest phone build the appliance holds: version code and name, SHA-256, size
    GET /app/release.apk    that build

There is no store and no outside download. The utility (or the vendor's CI artifact, copied in) puts a build
on the appliance with `birdseye app import APK`, which writes `FV_APP_RELEASE_DIR` (`/srv/birdseye/app`,
mounted read-only here):

    release.json    {"version_code": 7, "version_name": "0.2.0", "sha256": "<hex>", "size": n,
                     "file": "rscribe-7.apk", "published_at": "<UTC ISO>", "notes": "…" | null}
    rscribe-7.apk

The phone compares `version_code` with its own and offers the download. It checks the SHA-256 before handing
the file to Android's package installer, and Android itself refuses an update signed by another key, so a
release file on the appliance can't put someone else's app on the phones. A device manager that installs the
app (T8.10) can ignore all this. A `release.json` that doesn't read, or whose APK is missing or a different
size, is treated as no release, so a half-copied build is never offered.
"""

from __future__ import annotations

import json
import re
from pathlib import Path

from fastapi import APIRouter, Depends, Request
from fastapi.responses import FileResponse

from .auth import READ
from .db import Principal
from .deps import require
from .problems import ApiError

router = APIRouter(tags=["devices"])

FILE_RE = re.compile(r"^rscribe-\d{1,10}\.apk$")
SHA_RE = re.compile(r"^[0-9a-f]{64}$")
APK = "application/vnd.android.package-archive"
FIELDS = ("version_code", "version_name", "sha256", "size", "published_at", "notes")


def current(root: str | None) -> dict | None:
    """The release in `root`, or None when there is none or it doesn't check out."""
    if not root:
        return None
    try:
        meta = json.loads((Path(root) / "release.json").read_text())
    except (OSError, ValueError):
        return None
    if not isinstance(meta, dict):
        return None
    vc, name, sha, size, file = (meta.get(k) for k in ("version_code", "version_name", "sha256", "size", "file"))
    if not (isinstance(vc, int) and not isinstance(vc, bool) and 0 < vc < 2_100_000_000):
        return None
    if not (isinstance(name, str) and 0 < len(name) <= 64 and isinstance(sha, str) and SHA_RE.match(sha)):
        return None
    if not (isinstance(size, int) and size > 0 and isinstance(file, str) and FILE_RE.match(file)):
        return None
    apk = Path(root) / file
    try:
        if not apk.is_file() or apk.stat().st_size != size:
            return None
    except OSError:
        return None
    notes = meta.get("notes")
    out = {k: meta.get(k) for k in FIELDS}
    out["notes"] = notes if isinstance(notes, str) and notes else None
    out["published_at"] = meta.get("published_at") if isinstance(meta.get("published_at"), str) else None
    out["path"] = str(apk)
    return out


def _none() -> ApiError:
    return ApiError(404, "no_release", "no phone app build is on this server (birdseye app import)")


@router.get("/app/release", operation_id="getAppRelease")
async def get_app_release(request: Request, p: Principal = Depends(require(READ))) -> dict:
    found = current(request.app.state.settings.app_release_dir)
    if found is None:
        raise _none()
    return {k: found[k] for k in FIELDS}


@router.get("/app/release.apk", operation_id="getAppReleaseApk")
async def get_app_release_apk(request: Request, p: Principal = Depends(require(READ))) -> FileResponse:
    found = current(request.app.state.settings.app_release_dir)
    if found is None:
        raise _none()
    # The file name carries the version code, so a new build is a new name; the phone resumes with Range.
    return FileResponse(found["path"], media_type=APK, filename=Path(found["path"]).name,
                        headers={"Cache-Control": "private, no-cache", "X-Content-SHA256": found["sha256"]})
