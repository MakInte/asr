"""Release bundles and model artefacts (plan 6.2): what is in them and how the appliance checks them.

A release is one uncompressed tar, `birdseye-<version>.tar`, with a detached `birdseye-<version>.tar.sig`
(sig.py) so it is checked before anything is unpacked. Inside, under `birdseye-<version>/`:

    manifest.json        what follows; signed again on its own (manifest.json.sig) so an unpacked bundle can
    manifest.json.sig    be re-checked at any time (`birdseye preflight`)
    images/*.tar         `docker save` of every image the compose file names
    compose/             the appliance compose file and everything it mounts
    migrations/          the schema migrations the api image carries, for review (the image runs them)
    keys/                trust roots the api reads: licence.jwks, datapack.jwks
    sbom.cdx.json        CycloneDX 1.6

manifest.json:

    {"format": 1, "product": "birdseye", "kind": "release", "version": "1.4.0",
     "min_from_version": "1.3.0", "created_at": "…", "schema_head": "0036",
     "images": {"fieldvoice/api:1.4.0": {"id": "sha256:…", "file": "images/fieldvoice_api_1.4.0.tar"}, …},
     "files": {"compose/docker-compose.yml": {"sha256": "…", "bytes": n}, …}}

`files` covers every file but the manifest and its signature; a file that isn't listed, or doesn't match,
fails the check. `min_from_version` is the oldest installed version this release upgrades from: releases
between are needed first (each one's migrations are expand/contract, so version N-1's code runs on N's
schema; tests/test_migration_rules.py in the api enforces it).

Model weights are a separate artefact of the same shape (`kind: "models"`, `models/…`, no images), so a
release doesn't carry gigabytes of weights each time.
"""

from __future__ import annotations

import hashlib
import json
import re
import tarfile
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from . import sig

FORMAT = 1
VERSION = re.compile(r"^(\d+)\.(\d+)\.(\d+)$")
KINDS = ("release", "models")
TOP = ("manifest.json", "manifest.json.sig")


class BundleError(Exception):
    """The bundle is unsigned, altered or malformed: nothing from it is used."""


def parse_version(v: str) -> tuple[int, int, int]:
    m = VERSION.match(v or "")
    if not m:
        raise BundleError(f"not a version: {v!r} (MAJOR.MINOR.PATCH)")
    return int(m[1]), int(m[2]), int(m[3])


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            h.update(block)
    return h.hexdigest()


def file_table(root: Path) -> dict[str, dict[str, Any]]:
    return {p.relative_to(root).as_posix(): {"sha256": sha256_file(p), "bytes": p.stat().st_size}
            for p in sorted(root.rglob("*")) if p.is_file() and p.relative_to(root).as_posix() not in TOP}


def check_manifest(m: Any) -> None:
    if not isinstance(m, dict) or m.get("format") != FORMAT or m.get("product") != "birdseye":
        raise BundleError("not an Rscribe bundle manifest (format 1)")
    if m.get("kind") not in KINDS:
        raise BundleError(f"kind must be one of {', '.join(KINDS)}")
    parse_version(m.get("version", ""))
    if m["kind"] == "release":
        if parse_version(m.get("min_from_version", "")) > parse_version(m["version"]):
            raise BundleError("min_from_version is newer than version")
        if not isinstance(m.get("images"), dict):
            raise BundleError("a release lists its images")
    if not isinstance(m.get("files"), dict) or not m["files"]:
        raise BundleError("the manifest lists no files")
    for name in m["files"]:
        p = Path(name)
        if p.is_absolute() or ".." in p.parts or name in TOP:
            raise BundleError(f"bad file name in the manifest: {name}")


def write_manifest(root: Path, manifest: dict[str, Any], key: str | Path) -> dict[str, Any]:
    """Fills in `files`, writes manifest.json and its signature. Returns the manifest."""
    manifest = {**manifest, "format": FORMAT, "product": "birdseye", "files": file_table(root)}
    check_manifest(manifest)
    raw = (json.dumps(manifest, indent=2, sort_keys=True) + "\n").encode()
    (root / "manifest.json").write_bytes(raw)
    (root / "manifest.json.sig").write_text(sig.sign_blob(key, raw) + "\n")
    return manifest


@dataclass(frozen=True)
class Verified:
    root: Path
    manifest: dict[str, Any]
    key_id: str


def verify_dir(root: Path, trusted: dict) -> Verified:
    """Checks an unpacked bundle: the manifest's signature, then every file against it, and nothing extra."""
    try:
        raw = (root / "manifest.json").read_bytes()
        signature = (root / "manifest.json.sig").read_text()
    except OSError as e:
        raise BundleError("no manifest.json and manifest.json.sig") from e
    try:
        kid = sig.verify_blob(trusted, raw, signature)
    except sig.BadSignature as e:
        raise BundleError(f"manifest.json: {e}") from e
    m = json.loads(raw)
    check_manifest(m)
    have = {p.relative_to(root).as_posix() for p in root.rglob("*") if p.is_file() or p.is_symlink()}
    extra = have - set(m["files"]) - set(TOP)
    if extra:
        raise BundleError(f"files the manifest doesn't list: {', '.join(sorted(extra)[:5])}")
    for name, want in m["files"].items():
        p = root / name
        if p.is_symlink() or not p.is_file():
            raise BundleError(f"missing: {name}")
        if p.stat().st_size != want["bytes"] or sha256_file(p) != want["sha256"]:
            raise BundleError(f"altered: {name}")
    if m["kind"] == "release":
        for ref, img in m["images"].items():
            if img.get("file") not in m["files"] or not re.fullmatch(r"sha256:[0-9a-f]{64}", img.get("id", "")):
                raise BundleError(f"image {ref}: no file or id in the manifest")
    return Verified(root, m, kid)


def verify_tar(tar_path: Path, trusted: dict, dest: Path) -> Verified:
    """Checks the tar's detached signature, unpacks it into `dest` (data-only filter: no links out, no
    devices, no absolute paths) and checks the unpacked tree. `dest` must be empty or absent."""
    sig_path = tar_path.with_name(tar_path.name + ".sig")
    if not sig_path.is_file():
        raise BundleError(f"no signature {sig_path.name} next to the bundle")
    try:
        sig.verify_file(trusted, tar_path, sig_path.read_text())
    except sig.BadSignature as e:
        raise BundleError(f"{tar_path.name}: {e}") from e
    dest.mkdir(parents=True, exist_ok=True)
    if any(dest.iterdir()):
        raise BundleError(f"{dest} is not empty")
    with tarfile.open(tar_path) as t:
        tops = {Path(n).parts[0] for n in t.getnames() if n not in (".", "")}
        if len(tops) != 1:
            raise BundleError("a bundle tar holds one top directory")
        t.extractall(dest, filter="data")
    return verify_dir(dest / tops.pop(), trusted)


def check_upgrade(installed: str | None, m: dict[str, Any]) -> None:
    """Refuses a release the installed version can't go to directly; None = a fresh install."""
    if m["kind"] != "release":
        raise BundleError("that is a models artefact, not a release")
    if installed is None:
        return
    have, to = parse_version(installed), parse_version(m["version"])
    if to <= have:
        raise BundleError(f"{m['version']} is not newer than the installed {installed}")
    if have < parse_version(m["min_from_version"]):
        raise BundleError(f"{m['version']} upgrades from {m['min_from_version']} or later; "
                          f"{installed} is installed: install the releases between first")
