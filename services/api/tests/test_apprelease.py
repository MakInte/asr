"""The phone app's release for the in-app update check (Rscribe T8.11): served read-only from FV_APP_RELEASE_DIR."""

from __future__ import annotations

import hashlib
import json

from fastapi.testclient import TestClient

from fieldvoice_api.auth import StaticKeySource
from fieldvoice_api.main import create_app

from .conftest import Caller, jwks, make_settings
from .test_operations import org_w  # noqa: F401  (fixture)
from .test_reports import conforms

APK = b"PK\x03\x04" + bytes(range(256)) * 40


def release(root, *, apk=APK, **over) -> dict:
    root.mkdir(parents=True, exist_ok=True)
    meta = {"version_code": 7, "version_name": "0.2.0", "sha256": hashlib.sha256(apk).hexdigest(),
            "size": len(apk), "file": "rscribe-7.apk", "published_at": "2026-12-23T18:00:00Z", "notes": "Map fixes"}
    meta.update(over)
    (root / "rscribe-7.apk").write_bytes(apk)
    (root / "release.json").write_text(json.dumps(meta))
    return meta


def test_a_phone_sees_the_newest_build_and_downloads_it(pg, store, org_w, tmp_path):  # noqa: F811
    meta = release(tmp_path / "app")
    app = create_app(make_settings(pg, app_release_dir=str(tmp_path / "app")), store=store,
                     keys=StaticKeySource(jwks()))
    with TestClient(app) as c:
        worker = Caller(c, "W")
        body = c.get("/api/v1/app/release", headers=worker.read).json()
        conforms(body, "AppRelease")
        assert body == {k: meta[k] for k in ("version_code", "version_name", "sha256", "size", "published_at",
                                             "notes")}
        apk = c.get("/api/v1/app/release.apk", headers=worker.read)
        assert apk.status_code == 200 and apk.content == APK
        assert apk.headers["content-type"] == "application/vnd.android.package-archive"
        assert apk.headers["x-content-sha256"] == meta["sha256"]
        part = c.get("/api/v1/app/release.apk", headers={**worker.read, "Range": "bytes=4-7"})
        assert (part.status_code, part.content) == (206, APK[4:8])
        assert c.get("/api/v1/app/release").status_code == 401
        assert c.get("/api/v1/app/release.apk").status_code == 401


def test_a_missing_or_half_copied_release_is_no_release(pg, store, org_w, tmp_path):  # noqa: F811
    cases = {
        "none": None,
        "missing dir": tmp_path / "nothing",
        "short apk": ("size", len(APK) + 1),
        "bad sha": ("sha256", "XYZ"),
        "path in name": ("file", "../rscribe-7.apk"),
        "zero code": ("version_code", 0),
        "bool code": ("version_code", True),
    }
    for name, case in cases.items():
        root = None
        if isinstance(case, tuple):
            root = tmp_path / name.replace(" ", "-")
            release(root, **{case[0]: case[1]})
        elif case is not None:
            root = case
        app = create_app(make_settings(pg, app_release_dir=str(root) if root else None), store=store,
                         keys=StaticKeySource(jwks()))
        with TestClient(app) as c:
            worker = Caller(c, "W")
            r = c.get("/api/v1/app/release", headers=worker.read)
            assert (r.status_code, r.json()["code"]) == (404, "no_release"), name
            assert c.get("/api/v1/app/release.apk", headers=worker.read).status_code == 404, name
