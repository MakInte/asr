"""The `birdseye` CLI (plan 6.1) against a temporary root and a fake docker: install, upgrade with its
checks and rollback, preflight and backup status. Synthetic bundles; no Docker needed."""

from __future__ import annotations

import datetime as dt
import ipaddress
import json
import os
from pathlib import Path

import pytest
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import NameOID

from birdseye import build, cli, lifecycle, manifest as mf, ops, sig
from birdseye.host import Layout, OpError

COMPOSE = """name: birdseye
services:
  api: {image: "fieldvoice/api:${BIRDSEYE_VERSION:?}", environment: {X: "${FV_DB_APP_PASSWORD:?}"}}
"""


def image_id(version: str) -> str:
    return "sha256:" + version.replace(".", "").ljust(64, "0")


def make_bundle(out: Path, version: str, min_from: str, key: Path) -> Path:
    stage = out / f"birdseye-{version}"
    (stage / "compose").mkdir(parents=True)
    (stage / "compose" / "docker-compose.yml").write_text(COMPOSE)
    (stage / "compose" / "release.env").write_text(f"BIRDSEYE_VERSION={version}\n")
    (stage / "keys").mkdir()
    (stage / "keys" / "licence.jwks").write_text(json.dumps({"keys": [], "release": version}))
    (stage / "images").mkdir()
    (stage / "images" / "api.tar").write_bytes(b"synthetic image " + version.encode())
    mf.write_manifest(stage, {"kind": "release", "version": version, "min_from_version": min_from,
                              "created_at": "2026-12-19T00:00:00+00:00", "schema_head": "0036",
                              "images": {f"fieldvoice/api:{version}": {"id": image_id(version),
                                                                       "file": "images/api.tar"}}}, key)
    tar_path = out / f"{stage.name}.tar"
    build.make_tar(stage, tar_path)
    build.sign_tar(tar_path, key)
    return tar_path


class FakeDocker:
    """Answers what the CLI asks; `healthy` and `migrate_code` say how each release behaves."""

    def __init__(self) -> None:
        self.calls: list[list[str]] = []
        self.loaded: set[str] = set()
        self.healthy = {}           # version -> bool (default True)
        self.migrate_code = 0
        self.wrong_id = False
        self.leakproof = "t"

    def run(self, args, *, check=True, interactive=False, timeout=3600):
        self.calls.append(list(args))
        code, out = self.answer(list(args))
        if check and code:
            raise OpError(f"docker {args[:4]} failed ({code})")
        return code, out

    def sleep(self, s):
        pass

    def release_of(self, args) -> str:
        return Path(args[args.index("-f") + 1]).parents[1].name.removeprefix("birdseye-")

    def answer(self, args):
        if args[0] == "load":
            self.loaded.add(Path(args[2]).read_bytes().decode().rsplit(" ", 1)[1])
            return 0, ""
        if args[:2] == ["image", "inspect"]:
            v = args[-1].rsplit(":", 1)[1]
            return (0, image_id("9.9.9") if self.wrong_id else image_id(v)) if v in self.loaded else (1, "")
        if args[:2] == ["version", "--format"]:
            return 0, "29.1.0"
        if args[:2] == ["compose", "version"]:
            return 0, "2.40.0"
        assert args[0] == "compose"
        rel = self.release_of(args)
        rest = args[args.index("--env-file", args.index("--env-file") + 2) + 2:]
        if rest[:3] == ["run", "--rm", "--no-deps"] and rest[3] == "migrate" and len(rest) == 4:
            return self.migrate_code, ""
        if rest[:3] == ["exec", "-T", "backup"]:
            return 0, '{"name": "20261219T000000Z"}' if rest[3] == "cat" else ""
        if rest[:2] == ["ps", "--format"]:
            h = self.healthy.get(rel, True)
            return 0, "\n".join(json.dumps(r) for r in [
                {"Service": "api", "State": "running", "Health": "healthy" if h else "unhealthy"},
                {"Service": "db", "State": "running", "Health": "healthy"}])
        if rest[:3] == ["exec", "-T", "api"]:
            return (0, "200") if self.healthy.get(rel, True) else (1, "")
        if rest[:3] == ["exec", "-T", "db"] and "psql" in rest:
            sql = rest[-1]
            if "proleakproof" in sql:
                return 0, self.leakproof
            if "pg_stat_archiver" in sql:
                return 0, "120|0|f|"
            return 0, ""
        if rest[:3] == ["exec", "-T", "db"] and "pg_isready" in rest:
            return 0, "accepting connections"
        if "licence-check" in rest:
            return 1, json.dumps({"state": "missing", "banner": {"message": "No licence installed"}})
        return 0, ""

    def compose_calls(self, sub: str) -> list[tuple[str, list[str]]]:
        out = []
        for a in self.calls:
            if a[0] == "compose":
                rest = a[a.index("--env-file", a.index("--env-file") + 2) + 2:]
                if rest[0] == sub:
                    out.append((self.release_of(a), rest))
        return out


@pytest.fixture
def site(tmp_path):
    keys = tmp_path / "vendor"
    keys.mkdir()
    sig.keygen(keys / "release.key", keys / "release.pub")
    root = tmp_path / "root"
    layout = Layout(root)
    layout.trusted.mkdir(parents=True)
    (layout.trusted / "vendor.pub").write_bytes((keys / "release.pub").read_bytes())
    dist = tmp_path / "dist"
    dist.mkdir()
    return {"layout": layout, "key": keys / "release.key", "dist": dist, "docker": FakeDocker(), "root": root}


def do_install(site, version="1.3.0"):
    tar_path = make_bundle(site["dist"], version, "1.0.0", site["key"])
    return lifecycle.install(site["layout"], site["docker"], tar_path, site="birdseye.utility.example",
                             backup_dir="/mnt/backup", apps="app:" + "a" * 64, say=lambda *_: None)


def test_install_writes_secrets_unpacks_loads_and_starts(site):
    layout, d = site["layout"], site["docker"]
    assert do_install(site) == "1.3.0"
    env = layout.env()
    assert env["FV_SITE_ADDRESS"] == "birdseye.utility.example" and env["BIRDSEYE_BACKUP_DIR"] == "/mnt/backup"
    assert len(env["FV_DB_APP_PASSWORD"]) >= 24 and env["FV_DB_APP_PASSWORD"] != env["FV_DB_MIGRATE_PASSWORD"]
    assert env["BIRDSEYE_INSTALL_ID"].startswith("ins_")
    assert oct(layout.env_file.stat().st_mode & 0o777) == "0o600"
    assert layout.installed_version() == "1.3.0"
    assert json.loads((layout.keys / "licence.jwks").read_text())["release"] == "1.3.0"
    assert (site["root"] / "mnt/backup/wal").is_dir() and (layout.srv / "pg").is_dir()
    modes = {d: oct((site["root"] / "mnt/backup" / d).stat().st_mode & 0o777) for d in ("wal", "base", "objects")}
    assert modes == {"wal": "0o700", "base": "0o711", "objects": "0o700"}
    assert [r for r, _ in d.compose_calls("up")] == ["1.3.0"]
    assert any("LEAKPROOF" in a[-1] for a in d.calls if a[0] == "compose")
    with pytest.raises(OpError, match="installed already"):
        do_install(site, "1.3.1")


def test_upgrade_snapshots_migrates_then_swaps(site):
    do_install(site)
    layout, d = site["layout"], site["docker"]
    tar_path = make_bundle(site["dist"], "1.4.0", "1.3.0", site["key"])
    assert lifecycle.upgrade(layout, d, tar_path, say=lambda *_: None) == "1.4.0"
    assert layout.installed_version() == "1.4.0" and layout.previous.resolve().name == "birdseye-1.3.0"
    order = [(r, rest[0], rest[2] if len(rest) > 2 else "") for r, rest in
             [(d.release_of(a), a[a.index("--env-file", a.index("--env-file") + 2) + 2:])
              for a in d.calls if a[0] == "compose"]]
    snap = order.index(("1.3.0", "exec", "backup"))
    db_up = order.index(("1.4.0", "up", "--no-deps"))
    ext = next(i for i, a in enumerate(d.calls) if a[0] == "compose" and "CREATE EXTENSION" in a[-1])
    ext = [a for a in d.calls if a[0] == "compose"].index(d.calls[ext])
    mig = next(i for i, o in enumerate(order) if o[:2] == ("1.4.0", "run"))
    up = next(i for i, o in enumerate(order) if o[:2] == ("1.4.0", "up") and i != db_up)
    assert snap < db_up < ext < mig < up, order
    assert [r for r in d.compose_calls("up") if r[0] == "1.4.0"][0][1][-1] == "db"
    assert json.loads((layout.keys / "licence.jwks").read_text())["release"] == "1.4.0"
    last = json.loads(layout.history.read_text().splitlines()[-1])
    assert last["event"] == "upgrade" and last["ok"] and last["snapshot"] == "20261219T000000Z"


def test_upgrade_adds_a_secret_a_new_release_needs_and_keeps_the_others(site):
    do_install(site)
    layout = site["layout"]
    before = layout.env()
    text = layout.env_file.read_text()
    layout.env_file.write_text("".join(ln + "\n" for ln in text.splitlines()
                                       if not ln.startswith("FV_GRAFANA_ADMIN_PASSWORD=")))
    assert lifecycle.upgrade(layout, site["docker"], make_bundle(site["dist"], "1.4.0", "1.3.0", site["key"]),
                             say=lambda *_: None) == "1.4.0"
    after = layout.env()
    assert len(after["FV_GRAFANA_ADMIN_PASSWORD"]) >= 24
    assert {k: v for k, v in after.items() if k != "FV_GRAFANA_ADMIN_PASSWORD"} == \
        {k: v for k, v in before.items() if k != "FV_GRAFANA_ADMIN_PASSWORD"}
    assert oct(layout.env_file.stat().st_mode & 0o777) == "0o600"
    assert lifecycle.add_new_secrets(layout, say=lambda *_: None) == []


def test_a_failed_migration_leaves_the_old_release_running(site):
    do_install(site)
    layout, d = site["layout"], site["docker"]
    d.migrate_code = 1
    with pytest.raises(OpError, match="still running unchanged"):
        lifecycle.upgrade(layout, d, make_bundle(site["dist"], "1.4.0", "1.3.0", site["key"]), say=lambda *_: None)
    assert layout.installed_version() == "1.3.0"
    # never swapped; only db moved to the new image, which the old release runs on (a superset of the old one)
    assert [(r, rest[-1]) for r, rest in d.compose_calls("up")] == [("1.3.0", "--remove-orphans"), ("1.4.0", "db")]
    assert json.loads((layout.keys / "licence.jwks").read_text())["release"] == "1.3.0"


def test_an_unhealthy_upgrade_rolls_back(site):
    do_install(site)
    layout, d = site["layout"], site["docker"]
    d.healthy["1.4.0"] = False
    with pytest.raises(OpError, match="rolled back"):
        lifecycle.upgrade(layout, d, make_bundle(site["dist"], "1.4.0", "1.3.0", site["key"]), say=lambda *_: None)
    assert layout.installed_version() == "1.3.0"
    assert [r for r, rest in d.compose_calls("up") if rest[-1] != "db"] == ["1.3.0", "1.4.0", "1.3.0"]
    assert json.loads((layout.keys / "licence.jwks").read_text())["release"] == "1.3.0"
    events = [json.loads(x) for x in layout.history.read_text().splitlines()]
    assert [e["event"] for e in events] == ["install", "rollback", "upgrade"]
    assert events[-1]["rolled_back"] and events[-1]["snapshot"]


def test_upgrade_refuses_bad_bundles(site, tmp_path):
    do_install(site)
    layout, d = site["layout"], site["docker"]
    q = lambda *_: None  # noqa: E731
    with pytest.raises(OpError, match="upgrades from 1.3.5"):
        lifecycle.upgrade(layout, d, make_bundle(site["dist"], "1.5.0", "1.3.5", site["key"]), say=q)
    with pytest.raises(OpError, match="not newer"):
        lifecycle.upgrade(layout, d, make_bundle(site["dist"], "1.2.0", "1.0.0", site["key"]), say=q)
    other = tmp_path / "other"
    other.mkdir()
    sig.keygen(other / "k", other / "k.pub")
    with pytest.raises(OpError, match="bundle refused"):
        lifecycle.upgrade(layout, d, make_bundle(other, "1.4.0", "1.3.0", other / "k"), say=q)
    d.wrong_id = True
    with pytest.raises(OpError, match="manifest says"):
        lifecycle.upgrade(layout, d, make_bundle(site["dist"], "1.4.1", "1.3.0", site["key"]), say=q)
    assert layout.installed_version() == "1.3.0" and not d.compose_calls("run")
    assert not [p for p in layout.releases.iterdir() if p.name.startswith(".incoming")]


def test_rollback_command_goes_back_one_release(site):
    do_install(site)
    layout, d = site["layout"], site["docker"]
    lifecycle.upgrade(layout, d, make_bundle(site["dist"], "1.4.0", "1.3.0", site["key"]), say=lambda *_: None)
    assert cli.run(["rollback"], layout, d) == 0
    assert layout.installed_version() == "1.3.0"


def cert(tmp: Path, names: list[str], days: int) -> None:
    key = ec.generate_private_key(ec.SECP256R1())
    now = dt.datetime.now(dt.UTC)
    sans = [x509.IPAddress(ipaddress.ip_address(n)) if n[0].isdigit() else x509.DNSName(n) for n in names]
    c = (x509.CertificateBuilder().subject_name(x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, names[0])]))
         .issuer_name(x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "synthetic CA")]))
         .public_key(key.public_key()).serial_number(1).not_valid_before(now - dt.timedelta(days=1))
         .not_valid_after(now + dt.timedelta(days=days))
         .add_extension(x509.SubjectAlternativeName(sans), critical=False).sign(key, hashes.SHA256()))
    tmp.mkdir(parents=True, exist_ok=True)
    (tmp / "cert.pem").write_bytes(c.public_bytes(serialization.Encoding.PEM))
    (tmp / "key.pem").write_bytes(key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                                                    serialization.NoEncryption()))


def checks(site, **kw) -> dict[str, ops.Check]:
    return {c.name: c for c in ops.preflight(site["layout"], site["docker"], **kw)}


def test_preflight_checks_tls_backups_bundle_and_leakproof(site):
    do_install(site)
    layout, d = site["layout"], site["docker"]
    c = checks(site)
    assert c["docker"].level == "ok" and c["env"].level == "ok" and c["bundle"].level == "ok"
    assert c["tls"].level == "fail" and "no " in c["tls"].detail
    # The temp dir is one disk: the backup disk check must refuse it.
    assert c["backup-disk"].level == "fail" and "same disk" in c["backup-disk"].detail
    assert c["base-backup"].level == "fail" and c["object-mirror"].level == "fail"
    assert c["wal-archive"].level == "ok" and c["leakproof"].level == "ok"
    assert c["licence"].level == "warn" and "missing" in c["licence"].detail

    cert(layout.srv / "tls", ["birdseye.utility.example"], days=20)
    assert checks(site)["tls"].level == "warn"
    cert(layout.srv / "tls", ["other.example"], days=200)
    assert "doesn't name" in checks(site)["tls"].detail
    cert(layout.srv / "tls", ["birdseye.utility.example", "10.0.0.5"], days=200)
    assert checks(site)["tls"].level == "ok"

    backup = site["root"] / "mnt/backup"
    (backup / "base/latest.json").write_text('{"name": "20261219T000000Z"}')
    (backup / "objects/last-sync.json").write_text("{}")
    c = checks(site)
    assert c["base-backup"].level == "ok" and c["object-mirror"].level == "ok"
    old = (dt.datetime.now(dt.UTC) - dt.timedelta(hours=30)).timestamp()
    os.utime(backup / "base/latest.json", (old, old))
    assert checks(site)["base-backup"].level == "fail"

    d.leakproof = "f"
    assert checks(site)["leakproof"].level == "fail"
    checks(site, fix=True)
    assert any(a[-1].startswith("ALTER FUNCTION geography_overlaps") for a in d.calls if a[0] == "compose")

    (layout.current / "compose" / "docker-compose.yml").write_text(COMPOSE + "# edited\n")
    assert checks(site)["bundle"].level == "fail"
    text, code = ops.report(ops.preflight(layout, d))
    assert code == 1 and "FAIL  bundle" in text


def ca_chain(tmp: Path, site_name: str) -> str:
    """A synthetic utility CA and a server certificate it signed; cert.pem holds both. Returns the CA's SHA-256."""
    now = dt.datetime.now(dt.UTC)
    ca_key, key = ec.generate_private_key(ec.SECP256R1()), ec.generate_private_key(ec.SECP256R1())
    ca_name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "Synthetic Utility Root CA")])
    ca = (x509.CertificateBuilder().subject_name(ca_name).issuer_name(ca_name).public_key(ca_key.public_key())
          .serial_number(1).not_valid_before(now - dt.timedelta(days=1)).not_valid_after(now + dt.timedelta(days=3650))
          .add_extension(x509.BasicConstraints(ca=True, path_length=None), critical=True).sign(ca_key, hashes.SHA256()))
    leaf = (x509.CertificateBuilder().subject_name(x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, site_name)]))
            .issuer_name(ca_name).public_key(key.public_key()).serial_number(2)
            .not_valid_before(now - dt.timedelta(days=1)).not_valid_after(now + dt.timedelta(days=200))
            .add_extension(x509.SubjectAlternativeName([x509.DNSName(site_name)]), critical=False)
            .sign(ca_key, hashes.SHA256()))
    tmp.mkdir(parents=True, exist_ok=True)
    (tmp / "cert.pem").write_bytes(b"".join(c.public_bytes(serialization.Encoding.PEM) for c in (leaf, ca)))
    (tmp / "key.pem").write_bytes(key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                                                    serialization.NoEncryption()))
    return ca.fingerprint(hashes.SHA256()).hex()


def test_phone_setup_prints_the_address_and_the_code_of_the_last_certificate_sent(site, capsys):
    do_install(site)
    layout, d = site["layout"], site["docker"]
    with pytest.raises(OpError, match="cert.pem"):
        cli.run(["phone-setup"], layout, d)
    sha = ca_chain(layout.srv / "tls", "birdseye.utility.example")
    assert cli.run(["phone-setup"], layout, d) == 0
    out = capsys.readouterr().out
    assert "https://birdseye.utility.example" in out
    grouped = " ".join(sha.upper()[i:i + 4] for i in range(0, 32, 4))
    assert grouped in out and "Synthetic Utility Root CA" in out
    assert f"server_certificate_sha256 = {sha}" in out

    assert cli.run(["phone-setup", "--json"], layout, d) == 0
    j = json.loads(capsys.readouterr().out)
    assert j == {"server_url": "https://birdseye.utility.example", "server_certificate_sha256": sha}


def test_phone_setup_warns_when_the_pinned_certificate_is_the_servers_own(site, capsys):
    do_install(site)
    layout = site["layout"]
    cert(layout.srv / "tls", ["birdseye.utility.example"], days=200)  # a lone certificate: the phone pins it
    assert cli.run(["phone-setup"], layout, site["docker"]) == 0
    assert "changes every time the certificate is renewed" in capsys.readouterr().out


def test_the_rscribe_alias_is_the_same_command_under_the_products_name(monkeypatch, capsys):
    """Rscribe T7.1: `rscribe` runs the same CLI; its help and errors name Rscribe, and the files keep `birdseye`."""
    import tomllib

    from birdseye import cli

    scripts = tomllib.loads((Path(__file__).parents[1] / "pyproject.toml").read_text())["project"]["scripts"]
    assert scripts["rscribe"] == scripts["birdseye"] == "birdseye.cli:main"
    assert cli.parser("rscribe").format_usage().startswith("usage: rscribe")
    monkeypatch.setattr("sys.argv", ["/usr/local/bin/rscribe"])
    monkeypatch.setattr(cli, "run", lambda *a, **k: (_ for _ in ()).throw(cli.OpError("no bundle")))
    assert cli.main([]) == 1
    assert capsys.readouterr().err == "rscribe: no bundle\n"
