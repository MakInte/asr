"""`birdseye install` and `birdseye upgrade` (plan 6.1).

upgrade BUNDLE.tar, in order, stopping at the first failure:
  1. check the bundle's signature against /etc/birdseye/trusted, unpack it, check every file (manifest.py);
  2. refuse it unless it upgrades from the installed version (min_from_version);
  3. `docker load` its images and check each image id against the signed manifest;
  4. snapshot Postgres: a base backup now (plan 6.3), so a point-in-time restore to just before the upgrade
     is there whatever happens next;
  5. move `db` to the new release's image (a restart only if it changed) and create the extensions only the
     superuser can (host.EXTENSIONS_SQL: pgvector from the release that brought it). A rollback later puts the
     old image back: the old release never reads a vector column, and the physical backups don't load one;
  5b. migrate with the new release's image while the old release keeps serving: the run is one transaction
     under an advisory lock, and migrations only expand (N-1's code runs on N's schema), so a failed migrate
     changes nothing and the old release never notices a good one;
  6. swap: current → the new release, its keys into /etc/birdseye/keys, `compose up -d`;
  7. re-apply LEAKPROOF on PostGIS's geography_overlaps (a new PostGIS image can reset it; tiles need it);
  8. health check; if it fails, roll back: current → the old release, its keys, `compose up -d`. The database
     stays on the new schema, which the old release runs on (expand-only). The snapshot from step 4 is
     named in the message for the rare case that needs `birdseye restore --target-time`.
"""

from __future__ import annotations

import json
import os
import secrets
import shutil
import uuid
from pathlib import Path

from . import manifest, sig
from .host import DATA_DIRS, EXTENSIONS_SQL, LEAKPROOF_CHECK, LEAKPROOF_SQL, Compose, Docker, Layout, OpError

# The api image's uid (deploy/api.Dockerfile) and the postgres image's: the owners of what each writes.
API_UID, PG_UID = 10001, 999


def trusted_keys(layout: Layout) -> dict:
    if not layout.trusted.is_dir() or not any(layout.trusted.glob("*.pub")):
        raise OpError(f"no release-signing keys in {layout.trusted}: copy the vendor's public key there from "
                      "the install media and check its fingerprint with the vendor")
    return sig.load_trusted(layout.trusted)


def unpack(layout: Layout, bundle: Path, say=print) -> manifest.Verified:
    trusted = trusted_keys(layout)
    # The version is in the file name only as a hint; the signed manifest decides.
    staging = layout.releases / f".incoming-{uuid.uuid4().hex[:8]}"
    try:
        v = manifest.verify_tar(bundle, trusted, staging)
    except manifest.BundleError as e:
        shutil.rmtree(staging, ignore_errors=True)
        raise OpError(f"bundle refused: {e}") from e
    version = v.manifest["version"]
    if v.root.name != f"birdseye-{version}":
        shutil.rmtree(staging, ignore_errors=True)
        raise OpError(f"bundle refused: its top directory is {v.root.name}, not birdseye-{version}")
    dest = layout.releases / version
    if dest.exists():
        if layout.current.is_symlink() and layout.current.resolve() == layout.release_dir(version).resolve():
            shutil.rmtree(staging, ignore_errors=True)
            raise OpError(f"{version} is the running release")
        shutil.rmtree(dest)          # an earlier attempt that never went live
    os.replace(staging, dest)
    say(f"bundle {version} checked (signed by {v.key_id[:16]}…) and unpacked")
    return manifest.Verified(layout.release_dir(version), v.manifest, v.key_id)


def load_images(docker: Docker, v: manifest.Verified, say=print) -> None:
    for ref, img in sorted(v.manifest["images"].items()):
        docker.run(["load", "-i", str(v.root / img["file"])])
        _, got = docker.run(["image", "inspect", "--format", "{{.Id}}", ref])
        if got != img["id"]:
            raise OpError(f"image {ref} loaded as {got}, but the manifest says {img['id']}")
    say(f"{len(v.manifest['images'])} images loaded and checked")


def install_keys(layout: Layout, release: Path) -> None:
    layout.keys.mkdir(parents=True, exist_ok=True)
    for f in sorted((release / "keys").iterdir()):
        tmp = layout.keys / f".{f.name}.tmp"
        shutil.copyfile(f, tmp)
        os.replace(tmp, layout.keys / f.name)


def leakproof(compose: Compose, fix: bool) -> bool:
    """True if geography_overlaps is LEAKPROOF (after re-applying it, with fix)."""
    if fix:
        compose.psql(LEAKPROOF_SQL)
    return compose.psql(LEAKPROOF_CHECK) == "t"


# ---- install ----

def generated_secrets() -> dict[str, str]:
    """Every secret the appliance makes for itself. A release that adds one gets it at upgrade."""
    pw = lambda: secrets.token_urlsafe(24)       # noqa: E731
    hexs = lambda: secrets.token_hex(32)         # noqa: E731
    return {
        "FV_DB_SUPERUSER_PASSWORD": pw(), "FV_DB_MIGRATE_PASSWORD": pw(), "FV_DB_APP_PASSWORD": pw(),
        "FV_DB_BACKUP_PASSWORD": pw(), "KC_DB_PASSWORD": pw(), "KC_ADMIN_PASSWORD": pw(),
        "FV_DPOP_NONCE_SECRET": hexs(), "FV_RECEIPT_KEY_SECRET": hexs(), "FV_CONTENT_KEY_SECRET": hexs(),
        "FV_KC_GUESTS_SECRET": hexs(), "FV_UNWRAP_TOKEN": hexs(),
        "FV_S3_ACCESS_KEY_ID": f"fv{secrets.token_hex(12)}", "FV_S3_SECRET_ACCESS_KEY": hexs(),
        "FV_GRAFANA_ADMIN_PASSWORD": pw(),      # plan 6.4: Grafana's `admin`, at /grafana/ on the site address
    }


def new_env(site: str, backup_dir: str, apps: str, install_id: str | None = None) -> dict[str, str]:
    return {
        "FV_SITE_ADDRESS": site,
        "BIRDSEYE_BACKUP_DIR": backup_dir,
        "BIRDSEYE_INSTALL_ID": install_id or f"ins_{secrets.token_hex(10)}",
        "FV_ATTESTATION_APPS": apps,
        **generated_secrets(),
    }


def add_new_secrets(layout: Layout, say=print) -> list[str]:
    """Appends the secrets this version makes that birdseye.env doesn't have yet; never changes one."""
    env = layout.env()
    new = {k: v for k, v in generated_secrets().items() if k not in env}
    if new:
        with layout.env_file.open("a") as f:
            f.write("".join(f"{k}={v}\n" for k, v in new.items()))
        say(f"added to {layout.env_file}: {', '.join(new)}")
    return list(new)


def write_env(path: Path, env: dict[str, str]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    body = ("# Rscribe site settings and secrets, written by `birdseye install`. Keep a copy offline: the\n"
            "# receipt and content keys can't be changed without breaking pinned phones and stored photos.\n"
            + "".join(f"{k}={v}\n" for k, v in env.items()))
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, "w") as f:
        f.write(body)


def make_dirs(layout: Layout, backup: Path) -> None:
    owners = {"pg": None, "objects": None, "unwrap-keys": API_UID}
    for d in DATA_DIRS:
        p = layout.srv / d
        p.mkdir(parents=True, exist_ok=True)
        if os.geteuid() == 0 and owners.get(d):
            os.chown(p, owners[d], owners[d])
    # base is 0711: the ops exporter (uid 10001) reads base/latest.json by name for the backup-age alarm.
    for d, uid, mode in (("wal", PG_UID, 0o700), ("base", PG_UID, 0o711), ("objects", API_UID, 0o700)):
        p = backup / d
        p.mkdir(parents=True, exist_ok=True)
        if os.geteuid() == 0:
            os.chown(p, uid, uid)
        os.chmod(p, mode)


def install(layout: Layout, docker: Docker, bundle: Path, *, site: str, backup_dir: str, apps: str,
            health_timeout: float = 600, say=print) -> str:
    if layout.installed_version():
        raise OpError(f"{layout.installed_version()} is installed already: use `birdseye upgrade`")
    v = unpack(layout, bundle, say)
    try:
        manifest.check_upgrade(None, v.manifest)
    except manifest.BundleError as e:
        raise OpError(str(e)) from e
    if layout.env_file.exists():
        say(f"keeping the existing {layout.env_file}")
    else:
        write_env(layout.env_file, new_env(site, backup_dir, apps))
        say(f"wrote {layout.env_file} with fresh secrets (mode 600)")
    make_dirs(layout, layout.backup_dir())
    load_images(docker, v, say)
    install_keys(layout, v.root)
    layout.point(layout.current, v.root)
    compose = Compose(docker, layout, v.root)
    compose("up", "-d", "--remove-orphans")
    ok, why = compose.healthy(timeout=health_timeout)
    if not ok:
        layout.log("install", version=v.manifest["version"], ok=False, why=why)
        raise OpError(f"installed {v.manifest['version']} but it is not healthy: {why}. "
                      f"`birdseye support-bundle` collects what support needs")
    if not leakproof(compose, fix=True):
        raise OpError("geography_overlaps is still not LEAKPROOF after ALTER FUNCTION: map tiles will be slow")
    layout.log("install", version=v.manifest["version"], ok=True)
    say(f"Rscribe {v.manifest['version']} is up at https://{site}/")
    return v.manifest["version"]


# ---- upgrade ----

def snapshot(compose: Compose, say=print) -> str:
    compose("exec", "-T", "backup", "/fieldvoice/backup/base-backup.sh", timeout=4 * 3600)
    meta = json.loads(compose("exec", "-T", "backup", "cat", "/backup/base/latest.json")[1])
    say(f"snapshot: base backup {meta['name']}")
    return meta["name"]


def upgrade(layout: Layout, docker: Docker, bundle: Path, *, health_timeout: float = 600,
            say=print) -> str:
    installed = layout.installed_version()
    if installed is None:
        raise OpError("nothing is installed: use `birdseye install`")
    old = layout.current.resolve()
    v = unpack(layout, bundle, say)
    to = v.manifest["version"]
    try:
        manifest.check_upgrade(installed, v.manifest)
    except manifest.BundleError as e:
        raise OpError(str(e)) from e
    load_images(docker, v, say)
    add_new_secrets(layout, say)
    old_c, new_c = Compose(docker, layout, old), Compose(docker, layout, v.root)
    snap = snapshot(old_c, say)
    # The new release's db image (a no-op when it is the same) and the extensions its migrations need, which
    # fv_migrate can't create. The database restarts if the image changed; the old release reconnects.
    say("database: the release's image and extensions")
    new_c("up", "-d", "--no-deps", "--wait", "db", timeout=900)
    new_c.psql(EXTENSIONS_SQL)
    say(f"migrating the schema to {v.manifest['schema_head']} with {to}'s image; {installed} keeps serving")
    code, _ = new_c("run", "--rm", "--no-deps", "migrate", check=False, interactive=True, timeout=4 * 3600)
    if code:
        layout.log("upgrade", **{"from": installed, "to": to, "ok": False, "step": "migrate", "snapshot": snap})
        raise OpError(f"the migration to {to} failed and was rolled back by Postgres; {installed} is still "
                      f"running unchanged. `birdseye support-bundle` collects what support needs")
    install_keys(layout, v.root)
    layout.point(layout.previous, old)
    layout.point(layout.current, v.root)
    new_c("up", "-d", "--remove-orphans")
    try:
        leaky = not leakproof(new_c, fix=True)
    except OpError:
        leaky = True
    ok, why = new_c.healthy(timeout=health_timeout)
    if ok and not leaky:
        layout.log("upgrade", **{"from": installed, "to": to, "ok": True, "snapshot": snap})
        say(f"upgraded {installed} → {to}")
        return to
    why = why if not ok else "geography_overlaps is not LEAKPROOF"
    say(f"{to} is not healthy ({why}): rolling back to {installed}")
    rollback(layout, docker, old, say=say, health_timeout=health_timeout)
    layout.log("upgrade", **{"from": installed, "to": to, "ok": False, "step": "health", "why": why,
                             "snapshot": snap, "rolled_back": True})
    raise OpError(f"upgrade to {to} rolled back ({why}); {installed} is running on the new schema, which it "
                  f"supports. Base backup {snap} is from just before the upgrade")


def rollback(layout: Layout, docker: Docker, to: Path, *, say=print, health_timeout: float = 600) -> None:
    install_keys(layout, to)
    layout.point(layout.current, to)
    c = Compose(docker, layout, to)
    c("up", "-d", "--remove-orphans")
    leakproof(c, fix=True)
    ok, why = c.healthy(timeout=health_timeout)
    version = json.loads((to / "manifest.json").read_text())["version"]
    layout.log("rollback", to=version, ok=ok, why=None if ok else why)
    if not ok:
        raise OpError(f"rolled back to {version}, but it is not healthy either: {why}")
    say(f"rolled back to {version}")
