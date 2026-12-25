"""Rscribe: install and run the Rscribe server on the utility's own server (plan 6.1). Nothing it does
reaches outside the server: releases come as signed files, never from a registry. The command is `birdseye`,
and `rscribe` is the same command (Rscribe T7.1): paths, the env file and the bundle format keep "birdseye".

  birdseye install BUNDLE.tar --site HOST --backup-dir DIR --apps PKG:SHA256[,…]
                                    first install: check and unpack the bundle, write birdseye.env with fresh
                                    secrets, load the images, start, health check
  birdseye upgrade BUNDLE.tar       check, load, snapshot, migrate, swap, health check, roll back on failure
  birdseye rollback                 back to the release before the running one
  birdseye backup now|status        a base backup and object mirror pass now; or how old the backups are
  birdseye restore [--backup NAME] [--target-time 'YYYY-MM-DD HH:MM:SS+00']
                                    put the database and objects back from the backup disk
  birdseye preflight [--fix]        check the host, the install, TLS, backups, LEAKPROOF and the licence
  birdseye support-bundle OUT.zip [--since 72h] [--yes]
                                    logs, metrics and versions with secrets and personal data stripped;
                                    shows the contents before it writes the file
  birdseye phone-setup [--json]     the server address and certificate code for phones and the device manager
  birdseye licence [status]         the licence state
  birdseye licence install FILE     check a licence file and install it
  birdseye version                  the running release
  birdseye ai install [--model GGUF] [--port N] [--embed-model GGUF] [--embed-port N] [--mmproj F|--no-mmproj]
                                    on a Mac: run the extraction and embedding models natively under
                                    launchd (ai.py)
  birdseye routing import FILE.osm.pbf
                                    build the road graph for drive times from an OpenStreetMap extract
                                    (routing.py); the served graph changes only once the build succeeds
  birdseye routing status           the road graph's source and the age of its data
  birdseye attestation import FILE [--date YYYY-MM-DD]
                                    install Google's attestation revocation list, downloaded elsewhere or
                                    from the utility's mirror (attestation.py); enrolment uses it at once
  birdseye attestation status       how old the installed list is
  birdseye app import APK [--notes TEXT]
                                    offer a phone build to the phones' in-app update check (apprelease.py)
  birdseye app status | remove      the build offered now; stop offering it

BIRDSEYE_ROOT (default /) moves every path, for tests.
"""

from __future__ import annotations

import argparse
import json
import os
import sys
from pathlib import Path

from . import ai, apprelease, attestation, imagery, lifecycle, ops, routing
from .host import Compose, Docker, Layout, OpError


def parser(prog: str = "birdseye") -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(prog=prog, description=__doc__.split("\n\n")[0],
                                formatter_class=argparse.RawDescriptionHelpFormatter,
                                epilog=__doc__.split("\n\n", 1)[1])
    sub = p.add_subparsers(dest="cmd", required=True)
    i = sub.add_parser("install")
    i.add_argument("bundle", type=Path)
    i.add_argument("--site", required=True, help="the host name (or IP) phones and browsers use")
    i.add_argument("--backup-dir", required=True, help="a second disk or NAS mount, not the /srv/birdseye disk")
    i.add_argument("--apps", required=True, help="the phone apps' package:signing-cert-sha256 list")
    u = sub.add_parser("upgrade")
    u.add_argument("bundle", type=Path)
    sub.add_parser("rollback")
    b = sub.add_parser("backup")
    b.add_argument("what", choices=["now", "status"])
    r = sub.add_parser("restore")
    r.add_argument("--backup", default="latest")
    r.add_argument("--target-time")
    f = sub.add_parser("preflight")
    f.add_argument("--fix", action="store_true", help="re-apply LEAKPROOF on geography_overlaps")
    s = sub.add_parser("support-bundle")
    s.add_argument("out", type=Path)
    s.add_argument("--since", default="72h")
    s.add_argument("--yes", action="store_true")
    ps = sub.add_parser("phone-setup")
    ps.add_argument("--json", action="store_true", help="only the managed configuration's two values")
    lc = sub.add_parser("licence")
    lc.add_argument("action", nargs="?", default="status", choices=["status", "install"])
    lc.add_argument("file", nargs="?", type=Path)
    sub.add_parser("version")
    a = sub.add_parser("ai")
    a.add_argument("action", choices=["install"])
    a.add_argument("--model", type=Path, help="the GGUF file (default: the models artefact's Qwen3-VL-30B-A3B Q4_K_M)")
    a.add_argument("--port", type=int, default=ai.DEFAULT_PORT)
    a.add_argument("--server", type=Path, help="llama-server (default: Homebrew's)")
    a.add_argument("--embed-model", type=Path,
                   help="the embedding GGUF (default: the models artefact's Qwen3-Embedding-0.6B Q8_0, if there)")
    a.add_argument("--embed-port", type=int, default=ai.DEFAULT_EMBED_PORT)
    a.add_argument("--mmproj", type=Path, help="the vision projector for photo captions (default: mmproj*.gguf "
                                               "next to the model)")
    a.add_argument("--no-mmproj", dest="vision", action="store_false", help="serve no vision projector")
    rt = sub.add_parser("routing")
    rt.add_argument("action", choices=["import", "status"])
    rt.add_argument("file", nargs="?", type=Path, help="an .osm.pbf extract, e.g. a Geofabrik state file")
    rt.add_argument("--data-dir", type=Path, help="where the graphs go (default /srv/birdseye/routing; the "
                                                  "development stack uses deploy/routing-data)")
    rt.add_argument("--image", default=routing.IMAGE)
    at = sub.add_parser("attestation", help="the attestation revocation list (Rscribe T8.12)")
    at.add_argument("action", choices=["import", "status"])
    at.add_argument("file", nargs="?", type=Path, help=f"the JSON from {attestation.SOURCE}")
    at.add_argument("--date", help="when it was downloaded, YYYY-MM-DD (default: the file's modification time)")
    im = sub.add_parser("imagery", help="aerial imagery layers (Rscribe T7.31)")
    im.add_argument("action", choices=["import", "fetch", "list", "remove"])
    im.add_argument("target", nargs="?", help="import: a GeoTIFF or a directory of them; remove: a layer id")
    im.add_argument("--attribution", help="import: who made the imagery, as the map credits it (required)")
    im.add_argument("--title", help="the layer's name on the map (default: Aerial imagery DATE)")
    im.add_argument("--date", help="the capture date, YYYY-MM-DD (import: when the file names carry none)")
    im.add_argument("--bbox", help="W,S,E,N in degrees: import crops to it; fetch needs it")
    im.add_argument("--max-zoom", type=int, help="import: cap the zoom; fetch: the deepest zoom (at most 16)")
    im.add_argument("--min-zoom", type=int, default=8, help="fetch: the shallowest zoom (default 8)")
    im.add_argument("--data-dir", type=Path, help="where the layers go (default /srv/birdseye/imagery; the "
                                                  "development stack uses deploy/imagery-data)")
    im.add_argument("--gdal-image", default=imagery.GDAL_IMAGE)
    im.add_argument("--pmtiles-image", default=imagery.PMTILES_IMAGE)
    ap = sub.add_parser("app", help="the phone build the in-app update check offers (Rscribe T8.11)")
    ap.add_argument("action", choices=["import", "status", "remove"])
    ap.add_argument("apk", nargs="?", type=Path, help="import: the release APK (output-metadata.json beside it "
                                                     "gives the version)")
    ap.add_argument("--version-code", type=int, help="import: when no output-metadata.json is beside the APK")
    ap.add_argument("--version-name")
    ap.add_argument("--notes", help="import: what changed, shown on the phones")
    ap.add_argument("--allow-older", action="store_true", help="import: replace a newer build")
    ap.add_argument("--data-dir", type=Path, help="default /srv/birdseye/app; the development stack uses "
                                                 "deploy/app-data")
    return p


def run(argv: list[str], layout: Layout, docker: Docker, ask=input, prog: str = "birdseye") -> int:
    a = parser(prog).parse_args(argv)
    if a.cmd == "install":
        lifecycle.install(layout, docker, a.bundle, site=a.site, backup_dir=a.backup_dir, apps=a.apps)
    elif a.cmd == "upgrade":
        lifecycle.upgrade(layout, docker, a.bundle)
    elif a.cmd == "rollback":
        if not layout.previous.is_symlink():
            raise OpError("no earlier release to roll back to")
        lifecycle.rollback(layout, docker, layout.previous.resolve())
    elif a.cmd == "backup":
        c = ops.running(layout, docker)
        if a.what == "now":
            ops.backup_now(c)
        else:
            text, code = ops.report(ops.backup_status(layout, c))
            print(text.rsplit("\n", 1)[0])
            return code
    elif a.cmd == "restore":
        ops.restore(layout, docker, backup=a.backup, target_time=a.target_time, ask=ask)
    elif a.cmd == "preflight":
        text, code = ops.report(ops.preflight(layout, docker, fix=a.fix))
        print(text)
        return code
    elif a.cmd == "support-bundle":
        ops.support_bundle(layout, docker, a.out, since=a.since, yes=a.yes)
    elif a.cmd == "phone-setup":
        info = ops.phone_setup(layout)
        if a.json:
            print(json.dumps({k: info[k] for k in ("server_url", "server_certificate_sha256")}))
        else:
            print(ops.phone_setup_text(info))
    elif a.cmd == "licence":
        if a.action == "install":
            if not a.file:
                raise OpError("birdseye licence install FILE")
            ops.licence_install(layout, docker, a.file)
        else:
            chk = ops.licence_check(ops.running(layout, docker))
            print(chk.detail)
    elif a.cmd == "ai":
        def restart() -> None:
            if layout.installed_version():
                Compose(docker, layout, layout.current.resolve())("up", "-d", "--remove-orphans", interactive=True)

        ai.install(layout, model=a.model, port=a.port, server=a.server, restart=restart,
                   embed_model=a.embed_model, embed_port=a.embed_port, mmproj=a.mmproj, vision=a.vision)
    elif a.cmd == "routing":
        if a.action == "import":
            if not a.file:
                raise OpError("birdseye routing import FILE.osm.pbf")
            installed = layout.installed_version() is not None and a.data_dir is None

            def restart_routing() -> None:
                Compose(docker, layout, layout.current.resolve())("up", "-d", "--force-recreate", "routing")

            routing.import_pbf(layout, docker, a.file, data_dir=a.data_dir, image=a.image,
                               restart=restart_routing if installed else None)
        else:
            compose = ops.running(layout, docker) if layout.installed_version() else None
            text, code = ops.report([ops.Check(*c) for c in routing.checks(layout, compose)])
            print(text.rsplit("\n", 1)[0])
            return code
    elif a.cmd == "attestation":
        if a.action == "import":
            if not a.file:
                raise OpError("birdseye attestation import FILE")
            attestation.import_status(layout, a.file, listed=imagery.parse_date(a.date) if a.date else None)
        else:
            text, code = ops.report([ops.Check(*c) for c in attestation.checks(layout)])
            print(text.rsplit("\n", 1)[0])
            return code
    elif a.cmd == "imagery":
        root = a.data_dir or imagery.imagery_dir(layout)
        bbox = imagery.parse_bbox(a.bbox) if a.bbox else None
        when = imagery.parse_date(a.date) if a.date else None
        if a.action == "import":
            if not a.target:
                raise OpError("birdseye imagery import DIR --attribution TEXT")
            imagery.import_dir(layout, docker, Path(a.target), attribution=a.attribution or "", title=a.title,
                               captured=when, bbox=bbox, max_zoom=a.max_zoom, data_dir=a.data_dir,
                               gdal_image=a.gdal_image, pmtiles_image=a.pmtiles_image)
        elif a.action == "fetch":
            if bbox is None:
                raise OpError("birdseye imagery fetch --bbox W,S,E,N")
            imagery.fetch(layout, docker, bbox, min_zoom=a.min_zoom,
                          max_zoom=imagery.USGS_MAX_ZOOM if a.max_zoom is None else a.max_zoom, title=a.title,
                          captured=when, data_dir=a.data_dir, pmtiles_image=a.pmtiles_image)
        elif a.action == "remove":
            if not a.target:
                raise OpError("birdseye imagery remove LAYER_ID")
            imagery.remove(layout, a.target, data_dir=a.data_dir)
        else:
            for m in imagery.layers(root):
                print(f"{m['id']}  captured {m.get('captured') or 'unknown':10}  z{m['minzoom']}-{m['maxzoom']}  "
                      f"{m.get('bytes', 0) / 2**20:8.1f} MB  {m['title']}  ({m['attribution']})")
    elif a.cmd == "app":
        if a.action == "import":
            if not a.apk:
                raise OpError("birdseye app import APK")
            apprelease.import_apk(layout, a.apk, version_code=a.version_code, version_name=a.version_name,
                                  notes=a.notes, allow_older=a.allow_older, data_dir=a.data_dir)
        elif a.action == "remove":
            apprelease.remove(layout, data_dir=a.data_dir)
        else:
            meta = apprelease.read_release(a.data_dir or apprelease.app_dir(layout))
            print(json.dumps(meta, indent=2) if meta else "no phone build offered")
    elif a.cmd == "version":
        prev = layout.previous / "manifest.json"
        previous = json.loads(prev.read_text())["version"] if layout.previous.is_symlink() else None
        print(json.dumps({"product": "Rscribe", "installed": layout.installed_version(), "previous": previous}))
    return 0


def main(argv: list[str] | None = None) -> int:
    layout = Layout(Path(os.environ.get("BIRDSEYE_ROOT", "/")))
    prog = "rscribe" if Path(sys.argv[0]).name == "rscribe" else "birdseye"
    try:
        return run(sys.argv[1:] if argv is None else argv, layout, Docker(), prog=prog)
    except OpError as e:
        print(f"{prog}: {e}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
