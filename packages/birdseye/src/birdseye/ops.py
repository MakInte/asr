"""`birdseye backup`, `restore`, `preflight`, `support-bundle` and `licence` (plan 6.1).

preflight checks, each ok / warn / FAIL:
  docker        Docker Engine and the compose plugin answer
  env           /etc/birdseye/birdseye.env has every setting the compose file requires
  bundle        the running release still matches its signed manifest (nothing edited on disk)
  backup-disk   BIRDSEYE_BACKUP_DIR exists, is writable and is not on the disk /srv/birdseye is on
  disk-space    free space on /srv/birdseye and the backup disk
  tls           /srv/birdseye/tls/cert.pem: matches key.pem, names the site, expiry (warn under 30 days)
  backups       the newest base backup is under 26 h old, the object mirror under 2 h, WAL archiving not failing
  leakproof     PostGIS geography_overlaps is LEAKPROOF (with --fix, re-applied)
  licence       the licence state (never fatal: an expired licence shows a banner, it locks nothing out)
  routing-data  the road graph for drive times is there and its OpenStreetMap data under 180 days old (warn)
  routing       the routing service answers (warn: recommendations fall back to straight-line estimates)
  ai-*          on a Mac running the model natively (`birdseye ai install`): it answers, and its GGUF file
                matches the signed models manifest
"""

from __future__ import annotations

import json
import os
import shutil
import tempfile
import time
from dataclasses import dataclass
from datetime import UTC, datetime
from pathlib import Path

from . import ai, apprelease, attestation, imagery, manifest, routing
from .host import LEAKPROOF_CHECK, LEAKPROOF_SQL, Compose, Docker, Layout, OpError, read_env

BASE_MAX_AGE_S, OBJECTS_MAX_AGE_S = 26 * 3600, 2 * 3600
MIN_FREE_GB = 20
CERT_WARN_DAYS = 30


@dataclass
class Check:
    name: str
    level: str        # ok | warn | fail | skip
    detail: str


def running(layout: Layout, docker: Docker) -> Compose:
    if layout.installed_version() is None:
        raise OpError("nothing is installed")
    return Compose(docker, layout, layout.current.resolve())


def _age(path: Path, now: float) -> float | None:
    return now - path.stat().st_mtime if path.is_file() else None


def _hours(s: float) -> str:
    return f"{s / 3600:.1f} h"


# ---- backups ----

def backup_status(layout: Layout, compose: Compose | None, now: float | None = None) -> list[Check]:
    now = time.time() if now is None else now
    bdir = layout.backup_dir()
    out = []
    base = _age(bdir / "base" / "latest.json", now)
    if base is None:
        out.append(Check("base-backup", "fail", f"no base backup in {bdir / 'base'}"))
    else:
        name = json.loads((bdir / "base" / "latest.json").read_text()).get("name")
        out.append(Check("base-backup", "ok" if base <= BASE_MAX_AGE_S else "fail", f"{name}, {_hours(base)} old"))
    objs = _age(bdir / "objects" / "last-sync.json", now)
    out.append(Check("object-mirror", "fail" if objs is None or objs > OBJECTS_MAX_AGE_S else "ok",
                     "never ran" if objs is None else f"last pass {_hours(objs)} ago"))
    if compose is not None:
        code, row = compose("exec", "-T", "db", "psql", "-U", "postgres", "-Atc",
                            "SELECT archived_count, failed_count, coalesce(last_failed_time > last_archived_time, "
                            "last_failed_time IS NOT NULL), last_failed_wal FROM pg_stat_archiver", check=False)
        if code:
            out.append(Check("wal-archive", "skip", "database not reachable"))
        else:
            archived, failed, failing, wal = (row.split("|") + ["", "", "", ""])[:4]
            now_failing = f", now failing at {wal}" if failing == "t" else ""
            out.append(Check("wal-archive", "fail" if failing == "t" else "ok",
                             f"{archived} archived, {failed} failures{now_failing}"))
    return out


def backup_now(compose: Compose, say=print) -> None:
    compose("exec", "-T", "backup", "/fieldvoice/backup/base-backup.sh", interactive=True, timeout=4 * 3600)
    compose("exec", "-T", "objects-backup", "fieldvoice-admin", "backup-objects", "/backup/objects",
            interactive=True, timeout=4 * 3600)
    say("base backup and object mirror done")


# ---- restore ----

def restore(layout: Layout, docker: Docker, *, backup: str = "latest", target_time: str | None = None,
            ask=input, say=print, health_timeout: float = 900) -> None:
    """Puts the database and the object store back from the backup disk (plan 6.3). The current data is moved
    aside, not deleted. The object store comes back as of its last mirror pass, whatever the target time."""
    c = running(layout, docker)
    when = f"as of {target_time}" if target_time else "to the newest point in the WAL archive"
    say(f"This stops Rscribe, moves /srv/birdseye/pg and /srv/birdseye/objects aside and restores the database "
        f"from base backup {backup} {when}, and the object store from its last mirror pass.")
    if ask("Type RESTORE to go on: ").strip() != "RESTORE":
        raise OpError("nothing changed")
    t0 = time.monotonic()
    stamp = datetime.now(UTC).strftime("%Y%m%dT%H%M%SZ")
    c("stop")
    for d in ("pg", "objects"):
        p = layout.srv / d
        if p.exists():
            os.replace(p, p.with_name(f"{d}.before-restore-{stamp}"))
        p.mkdir(parents=True)
    args = [backup] + ([target_time] if target_time else [])
    c("run", "--rm", "--no-deps", "--entrypoint", "/fieldvoice/backup/restore-db.sh", "db", *args, interactive=True)
    c("up", "-d", "db")
    for _ in range(int(health_timeout / 5)):
        code, out = c("exec", "-T", "db", "psql", "-U", "postgres", "-Atc", "SELECT NOT pg_is_in_recovery()",
                      check=False)
        if code == 0 and out == "t":
            break
        docker.sleep(5)
    else:
        raise OpError("the database did not finish replaying the WAL archive; see `docker compose logs db`")
    say("database restored")
    c("up", "-d", "s3")
    c("run", "--rm", "--no-deps", "objects-backup", "fieldvoice-admin", "restore-objects", "/backup/objects",
      interactive=True, timeout=8 * 3600)
    say("object store restored")
    c("up", "-d", "--remove-orphans")
    c.psql(LEAKPROOF_SQL, check=False)
    ok, why = c.healthy(timeout=health_timeout)
    took = time.monotonic() - t0
    layout.log("restore", backup=backup, target_time=target_time, ok=ok, seconds=round(took), moved_aside=stamp)
    if not ok:
        raise OpError(f"restored, but Rscribe is not healthy: {why}")
    say(f"Rscribe is back ({took / 60:.0f} min). The old data is in /srv/birdseye/*.before-restore-{stamp}; "
        "delete it once you are satisfied")


# ---- preflight ----

def _tls(layout: Layout, site: str | None, now: datetime) -> Check:
    from cryptography import x509
    from cryptography.hazmat.primitives import serialization

    cert_p, key_p = layout.srv / "tls" / "cert.pem", layout.srv / "tls" / "key.pem"
    if not cert_p.is_file() or not key_p.is_file():
        return Check("tls", "fail", f"no {cert_p} and {key_p}: put the site's certificate and key there")
    try:
        cert = x509.load_pem_x509_certificates(cert_p.read_bytes())[0]
        key = serialization.load_pem_private_key(key_p.read_bytes(), password=None)
    except ValueError as e:
        return Check("tls", "fail", f"can't read the certificate or key: {e}")
    pub = lambda k: k.public_bytes(serialization.Encoding.DER,  # noqa: E731
                                   serialization.PublicFormat.SubjectPublicKeyInfo)
    if pub(cert.public_key()) != pub(key.public_key()):
        return Check("tls", "fail", "cert.pem and key.pem don't match")
    days = (cert.not_valid_after_utc - now).total_seconds() / 86400
    if days <= 0:
        return Check("tls", "fail", f"the certificate expired {-days:.0f} days ago")
    if site:
        try:
            names = cert.extensions.get_extension_for_class(x509.SubjectAlternativeName).value
            dns = names.get_values_for_type(x509.DNSName)
            ips = [str(i) for i in names.get_values_for_type(x509.IPAddress)]
        except x509.ExtensionNotFound:
            dns, ips = [], []
        if site not in dns + ips and not any(d.startswith("*.") and site.split(".", 1)[-1] == d[2:] for d in dns):
            named = ", ".join(dns + ips) or "nothing"
            return Check("tls", "fail", f"the certificate doesn't name {site} (it names {named})")
    level = "warn" if days < CERT_WARN_DAYS else "ok"
    return Check("tls", level, f"expires {cert.not_valid_after_utc.date()} ({days:.0f} days)")


PHONE_APP = "fieldvoice.app.fieldcrew"


def phone_setup(layout: Layout) -> dict:
    """What a phone needs to reach this appliance: its origin and, for the phone's pin, the SHA-256 of the last
    certificate the server sends (cert.pem's last entry: the utility's CA when the file holds the chain). The
    phone checks the chain up to that certificate (apps/android sync/connect/ServerTrust.kt)."""
    from cryptography import x509
    from cryptography.hazmat.primitives import hashes

    site = layout.env().get("FV_SITE_ADDRESS")
    if not site:
        raise OpError("FV_SITE_ADDRESS is not set: run `birdseye install` first")
    cert_p = layout.srv / "tls" / "cert.pem"
    try:
        chain = x509.load_pem_x509_certificates(cert_p.read_bytes())
    except (OSError, ValueError) as e:
        raise OpError(f"can't read {cert_p}: {e}") from e
    top = chain[-1]
    return {"server_url": f"https://{site}", "server_certificate_sha256": top.fingerprint(hashes.SHA256()).hex(),
            "subject": top.subject.rfc4514_string(), "not_after": top.not_valid_after_utc.date().isoformat(),
            "lone": len(chain) == 1}


def phone_setup_text(info: dict) -> str:
    sha = info["server_certificate_sha256"].upper()
    groups = [" ".join(sha[i:i + 4] for i in range(j, j + 32, 4)) for j in (0, 32)]
    lines = [
        f"Server address:    {info['server_url']}",
        f"Certificate code:  {groups[0]}",
        f"                   {groups[1]}",
        f"                   (SHA-256 of {info['subject']}, valid until {info['not_after']})",
        "",
        f"Device manager, managed configuration of {PHONE_APP}:",
        f"  server_url = {info['server_url']}",
        f"  server_certificate_sha256 = {info['server_certificate_sha256']}",
        "",
        "Without a device manager: on the phone, type the server address; if the phone shows a code, it must",
        "match the code above character for character. Leave server_certificate_sha256 empty if the certificate",
        "is from a public CA. Sign-in opens the phone's browser, which must trust the certificate's CA too:",
        "install the CA on the phones with the device manager.",
    ]
    if info["lone"]:
        lines += ["", "Warning: cert.pem holds only the server's own certificate, so phones pin it:",
                  "the code changes every time the certificate is renewed.",
                  "Put the CA certificate after it in cert.pem to pin the CA instead."]
    return "\n".join(lines)


def _free_gb(p: Path) -> float:
    return shutil.disk_usage(p).free / 2 ** 30


def preflight(layout: Layout, docker: Docker, *, fix: bool = False, now: datetime | None = None) -> list[Check]:
    now = now or datetime.now(UTC)
    out: list[Check] = []
    code, ver = docker.run(["version", "--format", "{{.Server.Version}}"], check=False)
    code2, cver = docker.run(["compose", "version", "--short"], check=False)
    out.append(Check("docker", "ok" if code == 0 and code2 == 0 else "fail",
                     f"engine {ver}, compose {cver}" if code == 0 and code2 == 0 else "docker or its compose plugin "
                     "does not answer"))
    env = layout.env()
    installed = layout.installed_version()
    compose = None
    if not env:
        out.append(Check("env", "fail", f"no {layout.env_file}"))
    elif installed:
        import re

        text = (layout.current / "compose" / "docker-compose.yml").read_text()
        need = set(re.findall(r"\$\{([A-Z0-9_]+):\?\}", text))
        need -= set(read_env(layout.current / "compose" / "release.env"))
        missing = sorted(k for k in need if not env.get(k))
        out.append(Check("env", "fail" if missing else "ok",
                         f"missing: {', '.join(missing)}" if missing else f"{len(need)} required settings set"))
        try:
            from .lifecycle import trusted_keys

            manifest.verify_dir(layout.current.resolve(), trusted_keys(layout))
            out.append(Check("bundle", "ok", f"{installed} matches its signed manifest"))
        except (manifest.BundleError, OpError) as e:
            out.append(Check("bundle", "fail", str(e)))
        compose = Compose(docker, layout, layout.current.resolve())
    else:
        out.append(Check("env", "ok", "present (nothing installed yet)"))
    # The backup disk.
    try:
        bdir = layout.backup_dir()
    except OpError as e:
        bdir = None
        out.append(Check("backup-disk", "fail", str(e)))
    srv = layout.srv if layout.srv.exists() else layout.srv.parent if layout.srv.parent.exists() else layout.root
    if bdir is not None:
        if not bdir.is_dir():
            out.append(Check("backup-disk", "fail", f"{bdir} does not exist (is the disk or NAS mounted?)"))
            bdir = None
        elif not os.access(bdir, os.W_OK):
            out.append(Check("backup-disk", "fail", f"{bdir} is not writable"))
        elif bdir.stat().st_dev == srv.stat().st_dev:
            out.append(Check("backup-disk", "fail", f"{bdir} is on the same disk as {srv}: a disk failure would take "
                                                    "the data and its backups together"))
        else:
            out.append(Check("backup-disk", "ok", f"{bdir}, a separate disk"))
    for label, p in (("data", srv), ("backup", bdir)):
        if p is not None:
            gb = _free_gb(p)
            out.append(Check(f"disk-space-{label}", "warn" if gb < MIN_FREE_GB else "ok", f"{gb:.0f} GiB free on {p}"))
    out.append(_tls(layout, env.get("FV_SITE_ADDRESS"), now))
    if bdir is not None and installed:
        out.extend(backup_status(layout, compose, now.timestamp()))
    if compose is not None:
        code, _ = compose("exec", "-T", "db", "pg_isready", "-U", "postgres", check=False)
        if code:
            out.append(Check("leakproof", "skip", "database not running"))
        else:
            if fix:
                compose.psql(LEAKPROOF_SQL, check=False)
            lp = compose.psql(LEAKPROOF_CHECK, check=False)
            out.append(Check("leakproof", "ok" if lp == "t" else "fail",
                             "geography_overlaps is LEAKPROOF" if lp == "t" else
                             "geography_overlaps is not LEAKPROOF: map tiles can't use their index under RLS; run "
                             "`birdseye preflight --fix`"))
        out.append(licence_check(compose))
    out.extend(Check(*c) for c in routing.checks(layout, compose, now=now))
    out.extend(Check(*c) for c in ai.checks(layout))
    out.extend(Check(*c) for c in imagery.checks(layout))
    out.extend(Check(*c) for c in apprelease.checks(layout))
    out.extend(Check(*c) for c in attestation.checks(layout, now=now))
    return out


def report(checks: list[Check]) -> tuple[str, int]:
    width = max(len(c.name) for c in checks)
    lines = [f"{c.level.upper():5} {c.name:{width}}  {c.detail}" for c in checks]
    fails = sum(c.level == "fail" for c in checks)
    lines.append("preflight: " + (f"{fails} problem(s)" if fails else "ok"))
    return "\n".join(lines), 1 if fails else 0


# ---- licence ----

def licence_check(compose: Compose, file: str | None = None) -> Check:
    args = ["run", "--rm", "--no-deps", "-T"]
    if file:
        args += ["-v", f"{file}:/tmp/candidate-licence.json:ro"]
    args += ["migrate", "fieldvoice-admin", "licence-check"] + (["/tmp/candidate-licence.json"] if file else [])
    code, out = compose(*args, check=False)
    try:
        st = json.loads(out[out.index("{"):])
    except ValueError:
        return Check("licence", "warn", "could not read the licence state")
    banner = (st.get("banner") or {}).get("message") or st.get("reason") or st["state"]
    level = {"valid": "ok", "expiring": "warn"}.get(st["state"], "warn")
    return Check("licence", level, f"{st['state']}: {banner}")


def licence_install(layout: Layout, docker: Docker, file: Path, say=print) -> Check:
    c = running(layout, docker)
    chk = licence_check(c, str(file.resolve()))
    if chk.level != "ok" and not chk.detail.startswith("expiring"):
        raise OpError(f"licence refused: {chk.detail}")
    tmp = layout.licence.with_name(".licence.json.tmp")
    shutil.copyfile(file, tmp)
    os.chmod(tmp, 0o644)
    os.replace(tmp, layout.licence)
    layout.log("licence", ok=True, state=chk.detail.split(":")[0])
    say(f"licence installed ({chk.detail}); the dashboard picks it up within a minute")
    return chk


# ---- support bundle ----

def support_bundle(layout: Layout, docker: Docker, out: Path, *, since: str = "72h", yes: bool = False,
                   say=print) -> None:
    """Collects every service's logs, then lets `fieldvoice-admin support-bundle` (plan 6.5) strip them and
    show what it will write before it writes anything."""
    c = running(layout, docker)
    out = out.resolve()
    if out.exists():
        raise OpError(f"{out} exists")
    with tempfile.TemporaryDirectory(prefix="birdseye-support-") as tmp:
        logs, dest = Path(tmp) / "logs", Path(tmp) / "out"
        logs.mkdir()
        dest.mkdir()
        os.chmod(dest, 0o777)          # the api image writes as uid 10001
        _, services = c("config", "--services")
        for svc in services.split():
            _, text = c("logs", "--no-color", "--no-log-prefix", "--since", since, svc, check=False)
            (logs / f"{svc}.log").write_text(text + "\n")
        os.chmod(logs, 0o755)
        for f in logs.iterdir():
            os.chmod(f, 0o644)
        manifest_path = layout.current.resolve() / "manifest.json"
        code, _ = c("run", "--rm", "--no-deps", "-v", f"{logs}:/support/logs:ro", "-v", f"{dest}:/support/out",
                    "-v", f"{manifest_path}:/support/manifest.json:ro",
                    "-v", f"{layout.env_file}:/support/birdseye.env:ro",
                    "-e", "BIRDSEYE_RELEASE_MANIFEST=/support/manifest.json",
                    "migrate", "fieldvoice-admin", "support-bundle", "/support/out/bundle.zip",
                    "--logs", "/support/logs",
                    "--env", "/support/birdseye.env", *(["--yes"] if yes else []),
                    check=False, interactive=True)
        made = dest / "bundle.zip"
        if code or not made.is_file():
            raise OpError("no support bundle written")
        shutil.copyfile(made, out)
    say(f"wrote {out}: nothing in it leaves this server unless you send it")
