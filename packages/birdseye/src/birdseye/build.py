"""The vendor's side of plan 6.2: make and sign a release bundle or a models artefact. Never run on an appliance.

    birdseye-release keygen RELEASE.key RELEASE.pub
    birdseye-release build --version 1.4.0 --min-from 1.3.0 --key RELEASE.key --out DIST/
                           [--licence-keys licence.jwks] [--datapack-keys datapack.jwks]
                           [--skip-image REF]... [--no-images]
                           [--console DIR [--console-allow-host HOST]...]
    birdseye-release models --version 2026.12.0 --key RELEASE.key --src MODELS_DIR --out DIST/
    birdseye-release verify BUNDLE.tar --keys DIR_OR_PUB --dest DIR

`build` reads the repository it sits in: the appliance compose (deploy/appliance) and every file it mounts,
the api's migrations and bootstrap.sql, services/api/uv.lock for the SBOM, and the images the compose file
names, which must already be in the local Docker (built or pulled beforehand: this is the one place that
may fetch, and it is the vendor's build machine). The Keycloak realm loses the development users, the dev
CLI client and the dev organization on the way in. Output: `birdseye-<version>.tar` and its `.sig`.

`--console DIR` is the built web console (Rscribe plan T7.35 B3; the console is built elsewhere). It goes
in as compose/console, which Caddy serves at /console/. Without it the placeholder in
deploy/appliance/console goes in. The build refuses a console that names a host outside the appliance (an
http(s) URL in its text files), unless each such host is named with `--console-allow-host`: some libraries
carry URLs they never fetch, such as XML namespaces and error-page links. The console's CSP stops any fetch
to another origin anyway. The allowed hosts are recorded in the manifest.
"""

from __future__ import annotations

import json
import os
import re
import shutil
import subprocess
import sys
import tarfile
from datetime import UTC, datetime
from pathlib import Path
from typing import Any

from . import manifest as mf
from . import sbom, sig

REPO = Path(__file__).resolve().parents[4]
DEV_USERS = {"worker", "supervisor"}
DEV_CLIENTS = {"fieldvoice-dev-cli"}

# The console's text files, scanned for outside hosts. A host is inside when it is loopback or a reserved
# test name (as tools/check-egress.py). www.w3.org is always allowed: it appears only in XML namespace names
# (SVG, XLink, MathML), which browsers never fetch.
CONSOLE_TEXT = {".html", ".htm", ".js", ".mjs", ".cjs", ".css", ".json", ".map", ".svg", ".txt",
                ".webmanifest", ".xml"}
CONSOLE_URL = re.compile(r"\bhttps?://([A-Za-z0-9.-]+)")
CONSOLE_LOCAL = re.compile(r"^(localhost|127\.\d+\.\d+\.\d+|0\.0\.0\.0)$"
                           r"|\.(invalid|example|test|local|localhost)$|^example\.(com|org|net)$")
CONSOLE_ALWAYS = frozenset({"www.w3.org"})


def now() -> str:
    return datetime.now(UTC).replace(microsecond=0).isoformat()


#: Images no compose service names that birdseye commands run with `docker run --network none`: the
#: appliance has no registry to pull them from (`birdseye imagery`, Rscribe T7.31).
TOOL_IMAGES = ["ghcr.io/osgeo/gdal:alpine-small-3.10.3", "protomaps/go-pmtiles:v1.28.0"]


def compose_images(compose: Path, version: str) -> list[str]:
    """The image references in a compose file, with ${BIRDSEYE_VERSION…} set and ${X:-default} defaulted."""
    out = []
    for m in re.finditer(r"^\s*image:\s*(\S+)\s*$", compose.read_text(), re.M):
        ref = re.sub(r"\$\{BIRDSEYE_VERSION(:[?-][^}]*)?\}", version, m[1])
        ref = re.sub(r"\$\{[A-Z0-9_]+:-([^}]*)\}", r"\1", ref)
        if "${" in ref:
            raise SystemExit(f"can't resolve image {m[1]} in {compose}")
        out.append(ref)
    return sorted(set(out))


def appliance_realm(realm: dict[str, Any]) -> dict[str, Any]:
    """The development realm without its dev users, dev CLI client and dev organization."""
    r = dict(realm)
    r["users"] = [u for u in realm.get("users", []) if u.get("username") not in DEV_USERS]
    r["clients"] = [c for c in realm.get("clients", []) if c.get("clientId") not in DEV_CLIENTS]
    r["organizations"] = []
    return r


def _copy(src: Path, dst: Path) -> None:
    dst.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(src, dst)


def stage_compose(repo: Path, out: Path) -> None:
    d = repo / "deploy"
    _copy(d / "appliance" / "docker-compose.yml", out / "docker-compose.yml")
    _copy(d / "appliance" / "Caddyfile", out / "Caddyfile")
    _copy(d / "caddy-routes.caddy", out / "caddy-routes.caddy")
    _copy(d / "otel-collector.yaml", out / "otel-collector.yaml")
    for f in sorted((d / "initdb").iterdir()):
        _copy(f, out / "initdb" / f.name)
    for f in sorted((d / "appliance" / "backup").iterdir()):
        _copy(f, out / "backup" / f.name)
    mon = d / "appliance" / "monitoring"                       # plan 6.4
    for f in sorted(p for p in mon.rglob("*") if p.is_file()):
        _copy(f, out / "monitoring" / f.relative_to(mon))
    _copy(repo / "services" / "api" / "sql" / "bootstrap.sql", out / "bootstrap.sql")
    realm = json.loads((d / "keycloak" / "realm-fieldvoice.json").read_text())
    (out / "keycloak").mkdir(parents=True, exist_ok=True)
    (out / "keycloak" / "realm-fieldvoice.json").write_text(json.dumps(appliance_realm(realm), indent=2) + "\n")


def console_hosts(root: Path) -> dict[str, list[str]]:
    """Outside hosts named in the console's text files: host → the files that name it."""
    out: dict[str, set[str]] = {}
    for p in sorted(root.rglob("*")):
        if p.is_file() and p.suffix.lower() in CONSOLE_TEXT:
            for host in CONSOLE_URL.findall(p.read_text(errors="replace")):
                host = host.rstrip(".").lower()
                if host not in CONSOLE_ALWAYS and not CONSOLE_LOCAL.search(host):
                    out.setdefault(host, set()).add(p.relative_to(root).as_posix())
    return {h: sorted(f) for h, f in sorted(out.items())}


def stage_console(src: Path, out: Path, allow: tuple[str, ...] = ()) -> list[str]:
    """Copies the console build to `out` after checking it; returns the allowed outside hosts it names."""
    if not (src / "index.html").is_file():
        raise SystemExit(f"{src} has no index.html: is it the console's build output?")
    if links := [p for p in src.rglob("*") if p.is_symlink()]:
        raise SystemExit(f"the console build has symlinks, which the bundle won't carry: {links[0]}")
    hosts = console_hosts(src)
    allowed = {h.lower() for h in allow}
    if refused := {h: f for h, f in hosts.items() if h not in allowed}:
        lines = "\n".join(f"  {h}: {', '.join(f[:3])}{' …' if len(f) > 3 else ''}" for h, f in refused.items())
        raise SystemExit("the console names hosts outside the appliance:\n" + lines + "\nRemove them from "
                         "the build, or name each one with --console-allow-host if it is never fetched.")
    shutil.copytree(src, out)
    return sorted(set(hosts) & allowed)


def stage_migrations(repo: Path, out: Path) -> str:
    versions = repo / "services" / "api" / "src" / "fieldvoice_api" / "migrations" / "versions"
    names = sorted(p.name for p in versions.glob("[0-9][0-9][0-9][0-9]_*.py"))
    for n in names:
        _copy(versions / n, out / n)
    return names[-1][:4]


def docker(*args: str) -> str:
    return subprocess.run(["docker", *args], check=True, capture_output=True, text=True).stdout.strip()


def save_images(refs: list[str], out: Path) -> dict[str, dict[str, str]]:
    out.mkdir(parents=True, exist_ok=True)
    images = {}
    for ref in refs:
        try:
            image_id = docker("image", "inspect", "--format", "{{.Id}}", ref)
        except subprocess.CalledProcessError as e:
            raise SystemExit(f"{ref} is not in the local Docker: build or pull it first") from e
        name = re.sub(r"[^A-Za-z0-9._-]+", "_", ref) + ".tar"
        docker("image", "save", "-o", str(out / name), ref)
        images[ref] = {"id": image_id, "file": f"images/{name}"}
    return images


def make_tar(stage: Path, tar_path: Path) -> None:
    """Uncompressed (image layers are compressed already), sorted, owner root, times kept."""
    def clean(ti: tarfile.TarInfo) -> tarfile.TarInfo:
        ti.uid = ti.gid = 0
        ti.uname = ti.gname = "root"
        return ti

    with tarfile.open(tar_path, "w", format=tarfile.PAX_FORMAT) as t:
        t.add(stage, arcname=stage.name, filter=clean, recursive=False)
        for p in sorted(stage.rglob("*")):
            t.add(p, arcname=f"{stage.name}/{p.relative_to(stage).as_posix()}", filter=clean, recursive=False)


def sign_tar(tar_path: Path, key: Path) -> Path:
    s = tar_path.with_name(tar_path.name + ".sig")
    s.write_text(sig.sign_file(key, tar_path) + "\n")
    return s


def build(version: str, min_from: str, key: Path, out: Path, *, repo: Path = REPO, images: list[str] | None = None,
          licence_keys: Path | None = None, datapack_keys: Path | None = None,
          skip: tuple[str, ...] = (), console: Path | None = None,
          console_allow: tuple[str, ...] = ()) -> tuple[Path, dict[str, Any]]:
    """Stages, signs and tars a release. `images` None: every image the appliance compose names, and the
    TOOL_IMAGES the birdseye commands run.
    `console` None: the placeholder console in deploy/appliance/console."""
    mf.parse_version(version)
    stage = out / f"birdseye-{version}"
    if stage.exists() or (out / f"{stage.name}.tar").exists():
        raise SystemExit(f"{stage} or its tar exists already")
    stage_compose(repo, stage / "compose")
    console_named = stage_console(console or repo / "deploy" / "appliance" / "console", stage / "compose" / "console",
                                  console_allow)
    (stage / "compose" / "release.env").write_text(f"BIRDSEYE_VERSION={version}\n")
    head = stage_migrations(repo, stage / "migrations")
    for src, name in ((licence_keys, "licence.jwks"), (datapack_keys, "datapack.jwks")):
        if src:
            _copy(src, stage / "keys" / name)
    refs = (compose_images(stage / "compose" / "docker-compose.yml", version) + TOOL_IMAGES
            if images is None else images)
    saved = save_images([r for r in refs if r not in skip], stage / "images")
    created = now()
    doc = sbom.document("release", version, created, sbom.python_components(repo / "services" / "api" / "uv.lock")
                        + sbom.image_components(saved))
    (stage / "sbom.cdx.json").write_text(json.dumps(doc, indent=2) + "\n")
    m = mf.write_manifest(stage, {"kind": "release", "version": version, "min_from_version": min_from,
                                  "created_at": created, "schema_head": head, "images": saved,
                                  "skipped_images": sorted(set(refs) & set(skip)),
                                  "console": {"placeholder": console is None, "allowed_hosts": console_named}}, key)
    tar_path = out / f"{stage.name}.tar"
    make_tar(stage, tar_path)
    sign_tar(tar_path, key)
    shutil.rmtree(stage)
    return tar_path, m


def build_models(version: str, key: Path, src: Path, out: Path, *, repo: Path = REPO) -> tuple[Path, dict[str, Any]]:
    """A models artefact: every directory under `src` (stt/…, llm/…) as models/…, signed like a release,
    with the models' licence and attribution notice (deploy/appliance/MODEL-NOTICES.md) as models/NOTICE.md:
    CC-BY-4.0 weights (Parakeet) must carry their attribution wherever they are copied (T7.4)."""
    mf.parse_version(version)
    stage = out / f"birdseye-models-{version}"
    if stage.exists():
        raise SystemExit(f"{stage} exists already")
    shutil.copytree(src, stage / "models", copy_function=_link_or_copy)
    _copy(repo / "deploy" / "appliance" / "MODEL-NOTICES.md", stage / "models" / "NOTICE.md")
    created = now()
    files = mf.file_table(stage / "models")
    models = {}
    for group in sorted(p for p in (stage / "models").iterdir() if p.is_dir()):
        for d in sorted(p for p in group.iterdir() if p.is_dir()):
            prefix = f"{group.name}/{d.name}/"
            models[f"{group.name}/{d.name}"] = sbom.table_digest({k: v for k, v in files.items()
                                                                  if k.startswith(prefix)})
    doc = sbom.document("models", version, created, sbom.model_components(models))
    (stage / "sbom.cdx.json").write_text(json.dumps(doc, indent=2) + "\n")
    m = mf.write_manifest(stage, {"kind": "models", "version": version, "created_at": created,
                                  "models": sorted(models)}, key)
    tar_path = out / f"{stage.name}.tar"
    make_tar(stage, tar_path)
    sign_tar(tar_path, key)
    shutil.rmtree(stage)
    return tar_path, m


def _link_or_copy(src: str, dst: str) -> None:
    try:
        os.link(src, dst)
    except OSError:
        shutil.copy2(src, dst)


def main(argv: list[str] | None = None) -> int:
    import argparse

    ap = argparse.ArgumentParser(prog="birdseye-release", description=__doc__.split("\n\n")[0])
    sub = ap.add_subparsers(dest="cmd", required=True)
    k = sub.add_parser("keygen")
    k.add_argument("private")
    k.add_argument("public")
    b = sub.add_parser("build")
    b.add_argument("--version", required=True)
    b.add_argument("--min-from", required=True)
    b.add_argument("--key", required=True, type=Path)
    b.add_argument("--out", required=True, type=Path)
    b.add_argument("--licence-keys", type=Path)
    b.add_argument("--datapack-keys", type=Path)
    b.add_argument("--skip-image", action="append", default=[])
    b.add_argument("--no-images", action="store_true")
    b.add_argument("--console", type=Path, help="the built web console (its index.html at the top)")
    b.add_argument("--console-allow-host", action="append", default=[],
                   help="a host the console names but never fetches; repeat for each")
    m = sub.add_parser("models")
    m.add_argument("--version", required=True)
    m.add_argument("--key", required=True, type=Path)
    m.add_argument("--src", required=True, type=Path)
    m.add_argument("--out", required=True, type=Path)
    v = sub.add_parser("verify")
    v.add_argument("bundle", type=Path)
    v.add_argument("--keys", required=True)
    v.add_argument("--dest", required=True, type=Path)
    a = ap.parse_args(argv)
    if a.cmd == "keygen":
        print(sig.keygen(a.private, a.public))
    elif a.cmd == "build":
        a.out.mkdir(parents=True, exist_ok=True)
        tar_path, man = build(a.version, a.min_from, a.key, a.out, images=[] if a.no_images else None,
                              licence_keys=a.licence_keys, datapack_keys=a.datapack_keys,
                              skip=tuple(a.skip_image), console=a.console,
                              console_allow=tuple(a.console_allow_host))
        print(json.dumps({"bundle": str(tar_path), "version": man["version"], "images": sorted(man["images"]),
                          "files": len(man["files"])}, indent=2))
    elif a.cmd == "models":
        a.out.mkdir(parents=True, exist_ok=True)
        tar_path, man = build_models(a.version, a.key, a.src, a.out)
        print(json.dumps({"bundle": str(tar_path), "models": man["models"]}, indent=2))
    else:
        try:
            got = mf.verify_tar(a.bundle, sig.load_trusted(a.keys), a.dest)
        except mf.BundleError as e:
            print(f"refused: {e}", file=sys.stderr)
            return 1
        print(json.dumps({"ok": True, "kind": got.manifest["kind"], "version": got.manifest["version"],
                          "key_id": got.key_id, "path": str(got.root)}, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
