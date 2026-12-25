"""Where an installed appliance lives on the utility's server, and how the `birdseye` CLI drives it (plan 6.1).

    /opt/birdseye/releases/<v>/birdseye-<v>/   an unpacked, checked release bundle (manifest.py)
    /opt/birdseye/current, previous           symlinks to the running release and the one before it
    /opt/birdseye/history.jsonl               one line per install, upgrade, rollback and restore
    /etc/birdseye/birdseye.env                the site's settings and secrets (mode 600), made by `install`
    /etc/birdseye/trusted/*.pub               the vendor's release-signing public keys (from the install media)
    /etc/birdseye/keys/                       the running release's keys/ (licence and data-pack trust roots)
    /etc/birdseye/licence.json                the licence (`birdseye licence install`)
    /srv/birdseye/…                           data: pg, objects, tls, caddy, models, unwrap-keys, basemap, routing, imagery, app
    $BIRDSEYE_BACKUP_DIR                      backups, on a second disk or the NAS (plan 6.3)

Every path hangs off `root` (default /) so the tests run the CLI against a temporary directory, and every
docker command goes through `Docker.run`, which tests replace.
"""

from __future__ import annotations

import json
import os
import subprocess
import time
from dataclasses import dataclass
from datetime import UTC, datetime
from pathlib import Path

PROJECT = "birdseye"
DATA_DIRS = ("pg", "objects", "tls", "caddy", "models", "unwrap-keys", "basemap", "routing", "imagery", "app")
# Extensions only the superuser can create, which a release's migrations need (sql/bootstrap.sql makes them on
# a new install). vector: pgvector, for embeddings (Rscribe T7.25); the db image carries it from that release.
EXTENSIONS_SQL = "CREATE EXTENSION IF NOT EXISTS vector"
LEAKPROOF_SQL = "ALTER FUNCTION geography_overlaps(geography, geography) LEAKPROOF"
LEAKPROOF_CHECK = ("SELECT proleakproof FROM pg_proc "
                   "WHERE oid = 'geography_overlaps(geography, geography)'::regprocedure")


class OpError(Exception):
    """A step failed; the message says what and what to do."""


@dataclass(frozen=True)
class Layout:
    root: Path = Path("/")

    @property
    def opt(self) -> Path:
        return self.root / "opt" / "birdseye"

    @property
    def releases(self) -> Path:
        return self.opt / "releases"

    @property
    def current(self) -> Path:
        return self.opt / "current"

    @property
    def previous(self) -> Path:
        return self.opt / "previous"

    @property
    def history(self) -> Path:
        return self.opt / "history.jsonl"

    @property
    def etc(self) -> Path:
        return self.root / "etc" / "birdseye"

    @property
    def env_file(self) -> Path:
        return self.etc / "birdseye.env"

    @property
    def trusted(self) -> Path:
        return self.etc / "trusted"

    @property
    def keys(self) -> Path:
        return self.etc / "keys"

    @property
    def licence(self) -> Path:
        return self.etc / "licence.json"

    @property
    def srv(self) -> Path:
        return self.root / "srv" / "birdseye"

    def release_dir(self, version: str) -> Path:
        return self.releases / version / f"birdseye-{version}"

    def installed_version(self) -> str | None:
        if not self.current.is_symlink():
            return None
        return json.loads((self.current / "manifest.json").read_text())["version"]

    def env(self) -> dict[str, str]:
        return read_env(self.env_file)

    def backup_dir(self) -> Path:
        d = self.env().get("BIRDSEYE_BACKUP_DIR")
        if not d:
            raise OpError(f"BIRDSEYE_BACKUP_DIR is not set in {self.env_file}")
        return self.root / d.lstrip("/") if self.root != Path("/") else Path(d)

    def log(self, event: str, **fields) -> None:
        self.opt.mkdir(parents=True, exist_ok=True)
        line = {"at": datetime.now(UTC).replace(microsecond=0).isoformat(), "event": event, **fields}
        with self.history.open("a") as f:
            f.write(json.dumps(line, sort_keys=True) + "\n")

    def point(self, link: Path, target: Path) -> None:
        """Swaps a symlink atomically (rename over the old one)."""
        tmp = link.with_name(f".{link.name}.tmp")
        tmp.unlink(missing_ok=True)
        tmp.symlink_to(target)
        os.replace(tmp, link)


def read_env(path: Path) -> dict[str, str]:
    out = {}
    if not path.is_file():
        return out
    for line in path.read_text().splitlines():
        line = line.strip()
        if line and not line.startswith("#") and "=" in line:
            k, v = line.split("=", 1)
            out[k.strip()] = v.strip()
    return out


class Docker:
    """Runs docker. `run` returns (exit code, stdout); with interactive=True the user sees and answers it."""

    def run(self, args: list[str], *, check: bool = True, interactive: bool = False,
            timeout: float = 3600) -> tuple[int, str]:
        if interactive:
            r = subprocess.run(["docker", *args], timeout=timeout)
            out = ""
        else:
            r = subprocess.run(["docker", *args], capture_output=True, text=True, timeout=timeout)
            out = r.stdout.strip()
        if check and r.returncode:
            err = "" if interactive else r.stderr.strip()[-1500:]
            raise OpError(f"docker {' '.join(args[:8])} failed ({r.returncode}): {err}")
        return r.returncode, out

    def sleep(self, seconds: float) -> None:
        time.sleep(seconds)


class Compose:
    """`docker compose` for one release: its compose file, the site's env file and the release's version."""

    def __init__(self, docker: Docker, layout: Layout, release: Path) -> None:
        self.docker, self.layout, self.release = docker, layout, release

    def args(self, *rest: str) -> list[str]:
        c = self.release / "compose"
        return ["compose", "-p", PROJECT, "-f", str(c / "docker-compose.yml"), "--env-file", str(self.layout.env_file),
                "--env-file", str(c / "release.env"), *rest]

    def __call__(self, *rest: str, check: bool = True, interactive: bool = False,
                 timeout: float = 3600) -> tuple[int, str]:
        return self.docker.run(self.args(*rest), check=check, interactive=interactive, timeout=timeout)

    def psql(self, sql: str, check: bool = True) -> str:
        return self("exec", "-T", "db", "psql", "-U", "postgres", "-d", "fieldvoice", "-v", "ON_ERROR_STOP=1",
                    "-Atc", sql, check=check)[1]

    def healthy(self, timeout: float = 300, every: float = 5) -> tuple[bool, str]:
        """Waits for the api to answer /healthz and every long-running service to be up."""
        waited = 0.0
        why = ""
        while True:
            code, out = self("ps", "--format", "json", check=False)
            rows = parse_ps(out) if code == 0 else []
            down = sorted(r["Service"] for r in rows if r.get("State") != "running"
                          and r.get("Service") not in ("migrate",))
            api = [r for r in rows if r.get("Service") == "api"]
            if not api:
                why = "the api container is not there"
            elif down:
                why = f"not running: {', '.join(down)}"
            elif api[0].get("Health") not in ("healthy", ""):
                why = f"api health: {api[0].get('Health')}"
            else:
                probe = ("import urllib.request; "
                         "print(urllib.request.urlopen('http://localhost:8000/healthz', timeout=5).status)")
                code, out = self("exec", "-T", "api", "python", "-c", probe, check=False)
                if code == 0 and out.endswith("200"):
                    return True, "api answers /healthz"
                why = "api does not answer /healthz"
            if waited >= timeout:
                return False, why
            self.docker.sleep(every)
            waited += every


def parse_ps(out: str) -> list[dict]:
    """`docker compose ps --format json` prints one object per line (newer) or one array (older)."""
    out = out.strip()
    if not out:
        return []
    if out.startswith("["):
        return json.loads(out)
    return [json.loads(line) for line in out.splitlines() if line.strip()]
