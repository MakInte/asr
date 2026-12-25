"""`birdseye app import APK` and `app status` (Rscribe T8.11): the phone build the in-app update check offers.

    /srv/birdseye/app/
        release.json      {"version_code", "version_name", "sha256", "size", "file", "published_at", "notes"}
        rscribe-<code>.apk

The api serves them read-only (`GET /app/release`, `GET /app/release.apk`); phones offer the download when the
code is above their own. The version comes from the `output-metadata.json` Gradle writes next to the APK (the
CI artifact carries it), or from `--version-code` and `--version-name` when the APK came on its own. The
application id must be the Rscribe phone app's. Android refuses an update signed by another key, so this
command can't put a different app on the phones; it can only offer one that Android will then refuse.
Only one build is kept: the import replaces the last one, and an older code is refused unless `--allow-older`
(phones never downgrade, so an older build would only be offered and fail).
"""

from __future__ import annotations

import hashlib
import json
import os
import zipfile
from datetime import UTC, datetime
from pathlib import Path

from .host import Layout, OpError

APP_ID = "fieldvoice.app.fieldcrew"


def app_dir(layout: Layout) -> Path:
    return layout.srv / "app"


def read_release(root: Path) -> dict | None:
    try:
        meta = json.loads((root / "release.json").read_text())
    except (OSError, ValueError):
        return None
    return meta if isinstance(meta, dict) else None


def version_of(apk: Path) -> tuple[int, str] | None:
    """versionCode and versionName from Gradle's output-metadata.json beside the APK, if it names this APK."""
    try:
        meta = json.loads((apk.parent / "output-metadata.json").read_text())
    except (OSError, ValueError):
        return None
    if meta.get("applicationId") not in (None, APP_ID):
        raise OpError(f"{apk.parent / 'output-metadata.json'}: application {meta.get('applicationId')}, "
                      f"not the Rscribe phone app ({APP_ID})")
    for el in meta.get("elements") or []:
        # CI's build is unsigned; the copy signed beside it drops "-unsigned" from the name (apksigner --out).
        out = str(el.get("outputFile") or "")
        if apk.name in (out, out.replace("-unsigned", "")) and isinstance(el.get("versionCode"), int):
            return el["versionCode"], str(el.get("versionName") or el["versionCode"])
    return None


def signed(apk: Path, names: set[str]) -> bool:
    """An APK Signature Scheme v2+ block just before the central directory, or a v1 (JAR) signature."""
    if any(n.startswith("META-INF/") and n.rsplit(".", 1)[-1] in ("RSA", "EC", "DSA") for n in names):
        return True
    with zipfile.ZipFile(apk) as z:
        cd = z.start_dir  # type: ignore[attr-defined]  # where the central directory begins
    if cd < 16:
        return False
    with apk.open("rb") as f:
        f.seek(cd - 16)
        return f.read(16) == b"APK Sig Block 42"


def import_apk(layout: Layout, apk: Path, *, version_code: int | None = None, version_name: str | None = None,
               notes: str | None = None, allow_older: bool = False, data_dir: Path | None = None,
               now: datetime | None = None, say=print) -> dict:
    if not apk.is_file():
        raise OpError(f"{apk}: no such file")
    try:
        with zipfile.ZipFile(apk) as z:
            names = set(z.namelist())
    except zipfile.BadZipFile:
        raise OpError(f"{apk}: not an APK (not a zip)") from None
    if "AndroidManifest.xml" not in names or not any(n.startswith("META-INF/") or n == "classes.dex"
                                                     for n in names):
        raise OpError(f"{apk}: not an APK (no AndroidManifest.xml)")
    if not signed(apk, names):
        raise OpError(f"{apk}: not signed, so no phone can install it: sign it with the release key first "
                      "(apksigner sign --ks KEYSTORE --out app-fieldcrew-release.apk app-fieldcrew-release-unsigned.apk)")
    found = version_of(apk)
    if found is None and version_code is None:
        raise OpError(f"no output-metadata.json names {apk.name}: give --version-code and --version-name")
    code = version_code if version_code is not None else found[0]
    name = version_name or (found[1] if found else str(code))
    if found is not None and version_code is not None and found[0] != version_code:
        raise OpError(f"--version-code {version_code}, but output-metadata.json says {found[0]}")
    if not 0 < code < 2_100_000_000:
        raise OpError("the version code must be a positive integer")
    if len(name) > 64:
        raise OpError("the version name is at most 64 characters")
    if notes is not None and len(notes) > 2000:
        raise OpError("the notes are at most 2000 characters")

    root = data_dir or app_dir(layout)
    root.mkdir(parents=True, exist_ok=True)
    old = read_release(root)
    if old and isinstance(old.get("version_code"), int) and code < old["version_code"] and not allow_older:
        raise OpError(f"version code {code} is older than the one offered now ({old['version_code']}); "
                      "phones never downgrade. --allow-older replaces it anyway")

    digest = hashlib.sha256()
    target = root / f"rscribe-{code}.apk"
    part = root / f".{target.name}.part"
    with apk.open("rb") as src, part.open("wb") as dst:
        for block in iter(lambda: src.read(1 << 20), b""):
            digest.update(block)
            dst.write(block)
        dst.flush()
        os.fsync(dst.fileno())
    os.chmod(part, 0o644)
    os.replace(part, target)
    meta = {"version_code": code, "version_name": name, "sha256": digest.hexdigest(), "size": target.stat().st_size,
            "file": target.name,
            "published_at": (now or datetime.now(UTC)).strftime("%Y-%m-%dT%H:%M:%SZ"), "notes": notes or None}
    tmp = root / ".release.json.part"
    tmp.write_text(json.dumps(meta, indent=2) + "\n")
    os.chmod(tmp, 0o644)
    os.replace(tmp, root / "release.json")   # the api reads release.json, so the APK is in place first
    for stale in root.glob("rscribe-*.apk"):
        if stale != target:
            stale.unlink()
    if data_dir is None:
        layout.log("app-import", version_code=code, version_name=name, sha256=meta["sha256"])
    say(f"phones will be offered Rscribe {name} (code {code}, {meta['size'] / 2**20:.1f} MB, "
        f"sha256 {meta['sha256'][:16]}…)")
    return meta


def remove(layout: Layout, *, data_dir: Path | None = None, say=print) -> None:
    root = data_dir or app_dir(layout)
    if not (root / "release.json").exists():
        raise OpError("no phone build is offered")
    (root / "release.json").unlink()
    for apk in root.glob("rscribe-*.apk"):
        apk.unlink()
    if data_dir is None:
        layout.log("app-remove")
    say("phones are no longer offered an update")


def checks(layout: Layout) -> list[tuple[str, str, str]]:
    """app: optional; the build phones are offered."""
    root = app_dir(layout)
    meta = read_release(root)
    if meta is None:
        return [("app", "ok", "no phone build offered (optional): birdseye app import APK")]
    apk = root / str(meta.get("file", ""))
    if not apk.is_file() or apk.stat().st_size != meta.get("size"):
        return [("app", "warn", f"release.json names {meta.get('file')}, which is missing or the wrong size: "
                                "phones see no update; import it again")]
    return [("app", "ok", f"phones are offered {meta.get('version_name')} (code {meta.get('version_code')}, "
                          f"published {meta.get('published_at')})")]

