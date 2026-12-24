"""`birdseye app import|status|remove` (Rscribe T8.11): the phone build the in-app update check offers."""

from __future__ import annotations

import hashlib
import json
import zipfile
from datetime import UTC, datetime

import pytest

from birdseye import apprelease, cli
from birdseye.host import Layout, OpError


@pytest.fixture
def layout(tmp_path):
    return Layout(tmp_path / "root")


def apk(path, *, code=7, name="0.2.0", app_id=apprelease.APP_ID, metadata=True, body=b"dex", v1=True,
        output_file=None):
    path.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(path, "w") as z:
        z.writestr("AndroidManifest.xml", b"\x03\x00\x08\x00")
        z.writestr("classes.dex", body)
        if v1:
            z.writestr("META-INF/CERT.RSA", b"sig")
    if metadata:
        (path.parent / "output-metadata.json").write_text(json.dumps({
            "version": 3, "applicationId": app_id, "variantName": "release",
            "elements": [{"type": "SINGLE", "versionCode": code, "versionName": name,
                          "outputFile": output_file or path.name}]}))
    return path


def v2_signed(path):
    """What apksigner does, in outline: a signing block between the entries and the central directory."""
    data = path.read_bytes()
    with zipfile.ZipFile(path) as z:
        cd = z.start_dir
    block = b"\x00" * 8 + b"\x00" * 16 + b"\x00" * 8 + b"APK Sig Block 42"
    eocd = data.rfind(b"PK\x05\x06")
    tail = bytearray(data[eocd:])
    tail[16:20] = (cd + len(block)).to_bytes(4, "little")  # the central directory moved by the block
    path.write_bytes(data[:cd] + block + data[cd:eocd] + bytes(tail))
    return path


def test_import_takes_the_version_from_gradle_and_publishes_atomically(layout, tmp_path):
    src = apk(tmp_path / "out" / "app-fieldcrew-release.apk")
    meta = apprelease.import_apk(layout, src, notes="Map fixes", now=datetime(2026, 12, 23, 18, tzinfo=UTC),
                                 say=lambda *_: None)
    root = layout.srv / "app"
    assert meta == {"version_code": 7, "version_name": "0.2.0",
                    "sha256": hashlib.sha256(src.read_bytes()).hexdigest(), "size": src.stat().st_size,
                    "file": "rscribe-7.apk", "published_at": "2026-12-23T18:00:00Z", "notes": "Map fixes"}
    assert json.loads((root / "release.json").read_text()) == meta
    assert (root / "rscribe-7.apk").read_bytes() == src.read_bytes()
    assert sorted(p.name for p in root.iterdir()) == ["release.json", "rscribe-7.apk"]

    newer = apk(tmp_path / "out2" / "app-fieldcrew-release.apk", code=8, name="0.2.1", body=b"dex2")
    apprelease.import_apk(layout, newer, say=lambda *_: None)
    assert sorted(p.name for p in root.iterdir()) == ["release.json", "rscribe-8.apk"], "only one build is kept"
    assert apprelease.checks(layout) == [("app", "ok", "phones are offered 0.2.1 (code 8, published "
                                          f"{apprelease.read_release(root)['published_at']})")]


def test_import_refuses_what_phones_could_not_take(layout, tmp_path):
    with pytest.raises(OpError, match="not an APK"):
        (tmp_path / "x.apk").write_bytes(b"not a zip")
        apprelease.import_apk(layout, tmp_path / "x.apk", version_code=3)
    with pytest.raises(OpError, match="--version-code"):
        apprelease.import_apk(layout, apk(tmp_path / "bare" / "a.apk", metadata=False))
    with pytest.raises(OpError, match="not the Rscribe phone app"):
        apprelease.import_apk(layout, apk(tmp_path / "other" / "a.apk", app_id="com.example"))
    with pytest.raises(OpError, match="output-metadata.json says 7"):
        apprelease.import_apk(layout, apk(tmp_path / "m" / "a.apk"), version_code=9)

    apprelease.import_apk(layout, apk(tmp_path / "n" / "a.apk", code=9), say=lambda *_: None)
    with pytest.raises(OpError, match="older than the one offered now"):
        apprelease.import_apk(layout, apk(tmp_path / "o" / "a.apk", code=8))
    apprelease.import_apk(layout, apk(tmp_path / "o" / "a.apk", code=8), allow_older=True, say=lambda *_: None)
    assert apprelease.read_release(layout.srv / "app")["version_code"] == 8


def test_a_bare_apk_takes_the_version_from_flags(layout, tmp_path):
    meta = apprelease.import_apk(layout, apk(tmp_path / "a.apk", metadata=False), version_code=12,
                                 version_name="1.0.0", say=lambda *_: None)
    assert (meta["version_code"], meta["version_name"], meta["notes"]) == (12, "1.0.0", None)


def test_cli_import_status_remove_and_a_broken_release(layout, tmp_path, capsys):
    src = apk(tmp_path / "out" / "app-fieldcrew-release.apk")
    data = tmp_path / "app-data"
    assert cli.run(["app", "import", str(src), "--data-dir", str(data), "--notes", "Fixes"], layout, None) == 0
    assert "phones will be offered Rscribe 0.2.0 (code 7" in capsys.readouterr().out
    assert cli.run(["app", "status", "--data-dir", str(data)], layout, None) == 0
    assert json.loads(capsys.readouterr().out)["notes"] == "Fixes"
    assert cli.run(["app", "remove", "--data-dir", str(data)], layout, None) == 0
    assert list(data.iterdir()) == []

    assert apprelease.checks(layout)[0][1] == "ok"
    apprelease.import_apk(layout, src, say=lambda *_: None)
    (layout.srv / "app" / "rscribe-7.apk").write_bytes(b"cut short")
    assert apprelease.checks(layout)[0][1] == "warn"


def test_only_a_signed_build_is_offered_and_the_signed_copy_of_ci_s_build_keeps_its_version(layout, tmp_path):
    unsigned = apk(tmp_path / "ci" / "app-fieldcrew-release-unsigned.apk", v1=False)
    with pytest.raises(OpError, match="not signed"):
        apprelease.import_apk(layout, unsigned, say=lambda *_: None)
    # apksigner --out app-fieldcrew-release.apk, beside CI's output-metadata.json
    signed = apk(tmp_path / "ci" / "app-fieldcrew-release.apk", v1=False, code=9, name="0.3.0",
                 output_file="app-fieldcrew-release-unsigned.apk")
    v2_signed(signed)
    meta = apprelease.import_apk(layout, signed, say=lambda *_: None)
    assert (meta["version_code"], meta["version_name"]) == (9, "0.3.0")
