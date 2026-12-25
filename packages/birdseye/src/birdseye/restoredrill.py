"""The restore drill (plan 6.3, SRV-OPS-2): lose the database disk and the object store, put both back from the
backup disk with the appliance's own scripts, and measure what was lost (RPO) and how long it took (RTO).

    birdseye-restore-drill [--scale 10] [--write-seconds 300] [--objects 200] [--out evals/backup-drill]

It runs throwaway containers on Docker, not the appliance: a primary Postgres set up as deploy/appliance's
`db` (WAL archiving every 60 s, the same archive-wal.sh, the same 20-backup.sh replication role), the same
`backup` service loop, and a SeaweedFS mirrored with `fieldvoice-admin backup-objects`. The data is synthetic
(pgbench tables plus a marker row committed every second by a client outside the database container) and is
labelled so in the result.

The drill:
  1. starts the primary and the backup service, which takes the first base backup;
  2. writes for --write-seconds (markers plus a light pgbench load), with one object-store mirror pass;
  3. kills the primary and throws its volume away, and throws the object store away (the disaster, t0);
  4. restores: restore-db.sh into a fresh volume, starts Postgres, waits for WAL replay to end and the server
     to promote; makes a fresh SeaweedFS and runs `fieldvoice-admin restore-objects`;
  5. checks the restored data and records:
       RPO = time of the last marker the client saw committed − time of the newest marker restored;
       RTO = time from t0 until both the database and the object store answer with the restored data.

Every container, volume and network it makes is named birdseye-drill-<id>-… and removed at the end.
"""

from __future__ import annotations

import argparse
import json
import platform
import subprocess
import sys
import time
import uuid
from datetime import UTC, datetime
from pathlib import Path

REPO = Path(__file__).resolve().parents[4]
PG_IMAGE = "fieldvoice/db:dev"  # deploy/db.Dockerfile, as `docker compose build db` in deploy/ makes it
S3_IMAGE = "chrislusf/seaweedfs:4.56"
API_IMAGE = "fieldvoice/api:dev"
PGDATA = "/var/lib/postgresql/18/docker"
S3_KEY, S3_SECRET = "drill-key", "drill-secret-0123456789"
RPO_TARGET_S, RTO_TARGET_S = 15 * 60, 4 * 3600

PRIMARY_CMD = ["postgres", "-c", "wal_level=replica", "-c", "archive_mode=on", "-c", "archive_timeout=60",
               "-c", "archive_command=/fieldvoice/backup/archive-wal.sh %p %f"]

MARKER_LOOP = """
psql -q -v ON_ERROR_STOP=1 -c 'CREATE TABLE IF NOT EXISTS drill_marker (id bigserial PRIMARY KEY,
  at timestamptz NOT NULL DEFAULT clock_timestamp())'
while :; do
  psql -At -c 'INSERT INTO drill_marker DEFAULT VALUES RETURNING id, extract(epoch FROM at)' 2>/dev/null \
    | head -n 1 | sed 's/^/committed /'
  sleep 1
done
"""

OBJECTS_PUT = """
import os, sys
from datetime import UTC, datetime, timedelta
from fieldvoice_api.store import ensure_buckets, s3_client
c = s3_client(os.environ["FV_S3_ENDPOINT"], "us-east-1", os.environ["FV_S3_ACCESS_KEY_ID"],
              os.environ["FV_S3_SECRET_ACCESS_KEY"])
ensure_buckets(c, "fv-audio", "fv-evidence")
n = int(sys.argv[1])
for i in range(n):
    c.put_object(Bucket="fv-audio", Key=f"org/drill/s/{i:05d}.opus", Body=os.urandom(64 * 1024))
until = datetime.now(UTC) + timedelta(days=1)
for i in range(5):
    c.put_object(Bucket="fv-evidence", Key=f"audit-anchors/drill/{i}.json", Body=b'{"synthetic": true}',
                 ObjectLockMode="COMPLIANCE", ObjectLockRetainUntilDate=until)
"""

S3_PING = """
import os
from fieldvoice_api.store import s3_client
s3_client(os.environ["FV_S3_ENDPOINT"], "us-east-1", os.environ["FV_S3_ACCESS_KEY_ID"],
          os.environ["FV_S3_SECRET_ACCESS_KEY"]).list_buckets()
print("ok")
"""

OBJECTS_COUNT = """
import json, os
from fieldvoice_api.store import s3_client
c = s3_client(os.environ["FV_S3_ENDPOINT"], "us-east-1", os.environ["FV_S3_ACCESS_KEY_ID"],
              os.environ["FV_S3_SECRET_ACCESS_KEY"])
out = {}
for b in ("fv-audio", "fv-evidence"):
    keys = [o for p in c.get_paginator("list_objects_v2").paginate(Bucket=b) for o in p.get("Contents", [])]
    out[b] = {"objects": len(keys), "bytes": sum(o["Size"] for o in keys)}
print(json.dumps(out))
"""


def sh(*args: str, check: bool = True, timeout: float = 3600) -> str:
    r = subprocess.run(list(args), capture_output=True, text=True, timeout=timeout)
    if check and r.returncode:
        raise RuntimeError(f"{' '.join(args[:6])}… failed ({r.returncode}): {r.stderr.strip()[-2000:]}")
    return r.stdout.strip()


class Drill:
    def __init__(self, args) -> None:
        self.args = args
        self.id = uuid.uuid4().hex[:6]
        self.made: list[tuple[str, str]] = []
        self.log: list[str] = []
        self.started = datetime.now(UTC).replace(microsecond=0).isoformat()
        self.net = self.name("net")
        self.backup_vol = self.name("backup")

    def name(self, part: str) -> str:
        return f"birdseye-drill-{self.id}-{part}"

    def say(self, msg: str) -> None:
        line = f"{datetime.now(UTC).strftime('%H:%M:%S')} {msg}"
        self.log.append(line)
        print(line, flush=True)

    # ---- docker plumbing ----

    def volume(self, part: str) -> str:
        n = self.name(part)
        sh("docker", "volume", "create", n)
        self.made.append(("volume", n))
        return n

    def run(self, part: str, image: str, *cmd: str, env: dict | None = None, mounts: tuple = (),
            entrypoint: str | None = None, user: str | None = None) -> str:
        n = self.name(part)
        args = ["docker", "run", "-d", "--name", n, "--network", self.net, "--network-alias", part]
        for k, v in (env or {}).items():
            args += ["-e", f"{k}={v}"]
        for m in mounts:
            args += ["-v", m]
        if entrypoint is not None:
            args += ["--entrypoint", entrypoint]
        if user:
            args += ["--user", user]
        sh(*args, image, *cmd)
        self.made.append(("container", n))
        return n

    def oneoff(self, image: str, *cmd: str, env: dict | None = None, mounts: tuple = (),
               entrypoint: str | None = None, timeout: float = 3600) -> str:
        args = ["docker", "run", "--rm", "--network", self.net]
        for k, v in (env or {}).items():
            args += ["-e", f"{k}={v}"]
        for m in mounts:
            args += ["-v", m]
        if entrypoint is not None:
            args += ["--entrypoint", entrypoint]
        return sh(*args, image, *cmd, timeout=timeout)

    def psql(self, container: str, sql: str) -> str:
        return sh("docker", "exec", container, "psql", "-U", "postgres", "-d", "postgres", "-Atc", sql)

    def wait(self, what: str, probe, timeout: float = 1800, every: float = 1.0):
        deadline = time.monotonic() + timeout
        while True:
            try:
                out = probe()
                if out:
                    return out
            except Exception:  # noqa: BLE001 - not ready yet
                if time.monotonic() > deadline:
                    raise
            if time.monotonic() > deadline:
                raise TimeoutError(f"timed out waiting for {what}")
            time.sleep(every)

    def cleanup(self) -> None:
        for kind, n in reversed(self.made):
            sh("docker", kind, "rm", "-f", n, check=False, timeout=120)
        sh("docker", "network", "rm", self.net, check=False, timeout=60)

    # ---- the pieces ----

    def scripts(self) -> tuple[str, ...]:
        backup = REPO / "deploy" / "appliance" / "backup"
        return (f"{backup}:/fieldvoice/backup:ro",)

    def start_db(self, part: str, vol: str, init: bool) -> str:
        mounts = (f"{vol}:/var/lib/postgresql", f"{self.backup_vol}:/backup", *self.scripts())
        if init:
            mounts += (f"{REPO / 'deploy' / 'initdb' / '20-backup.sh'}:/docker-entrypoint-initdb.d/20-backup.sh:ro",)
        c = self.run(part, PG_IMAGE, *PRIMARY_CMD, mounts=mounts,
                     env={"POSTGRES_PASSWORD": "drill", "FV_DB_BACKUP_PASSWORD": "drill-backup"})
        self.wait(f"{part} to accept connections",
                  lambda: sh("docker", "exec", c, "pg_isready", "-U", "postgres", "-h", "127.0.0.1", check=False)
                  .endswith("accepting connections") and self.psql(c, "SELECT 1") == "1")
        return c

    def s3(self, part: str) -> tuple[str, dict]:
        vol = self.volume(f"{part}-data")
        creds = [{"accessKey": S3_KEY, "secretKey": S3_SECRET}]
        cfg = json.dumps({"identities": [{"name": "fv-api", "credentials": creds,
                                          "actions": ["Admin", "Read", "Write", "List", "Tagging"]}]})
        c = self.run(part, S3_IMAGE, "-c",
                     'printf "%s" "$S3_CONFIG" > /tmp/s3.json && exec /entrypoint.sh server -dir=/data -s3 '
                     "-s3.config=/tmp/s3.json -master.telemetry=false -master.volumeSizeLimitMB=64",
                     entrypoint="sh", env={"S3_CONFIG": cfg, "GOMEMLIMIT": "256MiB"}, mounts=(f"{vol}:/data",))
        env = {"FV_STORE": "s3", "FV_S3_ENDPOINT": f"http://{part}:8333", "FV_S3_ACCESS_KEY_ID": S3_KEY,
               "FV_S3_SECRET_ACCESS_KEY": S3_SECRET, "FV_S3_BUCKET": "fv-audio",
               "FV_S3_EVIDENCE_BUCKET": "fv-evidence", "PYTHONPATH": "/drill-src"}
        self.wait(f"{part} S3", lambda: self.api(S3_PING, env) == "ok", timeout=180, every=2)
        return c, env

    def api(self, code: str, env: dict, *argv: str) -> str:
        src = REPO / "services" / "api" / "src"
        return self.oneoff(API_IMAGE, "-c", code, *argv, env=env, entrypoint="python",
                           mounts=(f"{src}:/drill-src:ro", f"{self.backup_vol}:/backup"))

    def admin(self, env: dict, *argv: str) -> str:
        src = REPO / "services" / "api" / "src"
        return self.oneoff(API_IMAGE, "-c", "import sys; from fieldvoice_api.admin import main; sys.exit(main())",
                           *argv, env=env, entrypoint="python",
                           mounts=(f"{src}:/drill-src:ro", f"{self.backup_vol}:/backup"))

    # ---- the drill ----

    def go(self) -> dict:
        a = self.args
        sh("docker", "network", "create", self.net)
        self.volume("backup")
        pg1 = self.volume("pg1")
        primary = self.start_db("db", pg1, init=True)
        self.say(f"primary up; pgbench -i -s {a.scale} (synthetic data)")
        sh("docker", "exec", primary, "pgbench", "-U", "postgres", "-i", "-q", "-s", str(a.scale), "postgres")
        self.say("backup service up: it makes /backup/wal and /backup/base and takes the first base backup")
        self.run("backup", PG_IMAGE, mounts=(f"{self.backup_vol}:/backup", *self.scripts()),
                 entrypoint="/fieldvoice/backup/backup-loop.sh",
                 env={"PGHOST": "db", "PGPASSWORD": "drill-backup", "FV_BASE_BACKUP_EVERY": "86400"})
        base = json.loads(self.wait("the first base backup", lambda: sh(
            "docker", "exec", self.name("backup"), "cat", "/backup/base/latest.json", check=False), every=5))
        self.say(f"base backup {base['name']} ({base['kbytes']} kB), WAL from {base['start_wal']}")

        s3, s3env = self.s3("s3")
        self.api(OBJECTS_PUT, s3env, str(a.objects))
        before_objects = json.loads(self.api(OBJECTS_COUNT, s3env))
        self.say(f"object store: {before_objects} (synthetic)")

        client = self.run("markers", PG_IMAGE, "-c", MARKER_LOOP, entrypoint="sh",
                          env={"PGHOST": "db", "PGUSER": "postgres", "PGPASSWORD": "drill", "PGDATABASE": "postgres"})
        sh("docker", "exec", "-d", primary, "pgbench", "-U", "postgres", "-c", "2", "-R", "20", "-T",
           str(a.write_seconds + 600), "postgres")
        self.say(f"writing for {a.write_seconds} s: a marker every second plus pgbench at 20 tps")
        time.sleep(a.write_seconds / 2)
        mirror = json.loads(self.admin(s3env, "backup-objects", "/backup/objects"))
        self.say(f"object mirror pass: {json.dumps(mirror['buckets'])}")
        time.sleep(a.write_seconds / 2)

        # ---- the disaster ----
        sh("docker", "kill", primary)
        t0 = time.monotonic()
        t0_wall = datetime.now(UTC)
        sh("docker", "kill", s3)
        sh("docker", "stop", "-t", "2", client)
        committed = [ln.split()[1].split("|") for ln in sh("docker", "logs", client).splitlines()
                     if ln.startswith("committed ")]
        last_id, last_at = int(committed[-1][0]), float(committed[-1][1])
        archived = sh("docker", "exec", self.name("backup"), "sh", "-c", "ls /backup/wal | wc -l")
        self.say(f"DISASTER: primary and object store killed, their volumes discarded; last committed marker "
                 f"{last_id}; {archived} WAL files on the backup disk")
        sh("docker", "rm", "-f", primary, s3)
        sh("docker", "volume", "rm", pg1, self.name("s3-data"))

        # ---- the restore ----
        pg2 = self.volume("pg2")
        self.oneoff(PG_IMAGE, "latest", entrypoint="/fieldvoice/backup/restore-db.sh",
                    mounts=(f"{pg2}:/var/lib/postgresql", f"{self.backup_vol}:/backup", *self.scripts()))
        t_unpacked = time.monotonic() - t0
        self.say(f"restore-db.sh unpacked the base backup ({t_unpacked:.0f} s); replaying WAL")
        restored = self.start_db("db2", pg2, init=False)
        self.wait("WAL replay to end and promote",
                  lambda: self.psql(restored, "SELECT NOT pg_is_in_recovery()") == "t", every=2)
        t_db = time.monotonic() - t0
        got_id, got_at = self.psql(restored, "SELECT max(id), extract(epoch FROM max(at)) FROM drill_marker").split("|")
        got_id, got_at = int(got_id), float(got_at)
        gaps = int(self.psql(restored, "SELECT count(*) FROM generate_series(1, (SELECT max(id) FROM drill_marker)) g "
                                       "WHERE NOT EXISTS (SELECT 1 FROM drill_marker WHERE id = g)"))
        accounts = int(self.psql(restored, "SELECT count(*) FROM pgbench_accounts"))
        self.say(f"database back ({t_db:.0f} s): newest marker {got_id} of {last_id}, {gaps} gaps, "
                 f"{accounts} pgbench accounts")

        _, s3benv = self.s3("s3b")
        counts = json.loads(self.admin(s3benv, "restore-objects", "/backup/objects"))
        after_objects = json.loads(self.api(OBJECTS_COUNT, s3benv))
        t_all = time.monotonic() - t0
        self.say(f"object store back ({t_all:.0f} s): {after_objects}")

        rpo = last_at - got_at
        result = {
            "drill": "plan 6.3 restore drill (SRV-OPS-2)",
            "data": "synthetic: pgbench tables and a marker row per second; random 64 KiB objects",
            "started_at": self.started,
            "disaster_at": t0_wall.replace(microsecond=0).isoformat(),
            "machine": machine(),
            "settings": {"pgbench_scale": a.scale, "write_seconds": a.write_seconds, "objects": a.objects,
                         "archive_timeout_s": 60, "base_backup": base},
            "database": {"last_committed_marker": last_id, "newest_restored_marker": got_id,
                         "markers_lost": last_id - got_id, "gaps": gaps, "pgbench_accounts": accounts,
                         "wal_files_archived": int(archived),
                         "restore_unpack_s": round(t_unpacked, 1), "restore_ready_s": round(t_db, 1)},
            "objects": {"before": before_objects, "mirrored": mirror["buckets"], "restored": counts,
                        "after": after_objects},
            "rpo_s": round(rpo, 1), "rto_s": round(t_all, 1),
            "targets": {"rpo_s": RPO_TARGET_S, "rto_s": RTO_TARGET_S},
            "pass": rpo <= RPO_TARGET_S and t_all <= RTO_TARGET_S and gaps == 0
                    and after_objects == mirror_totals(mirror),
            "log": self.log,
        }
        return result


def mirror_totals(mirror: dict) -> dict:
    return {b: {"objects": v["objects"], "bytes": v["bytes"]} for b, v in mirror["buckets"].items()}


def machine() -> dict:
    info = json.loads(sh("docker", "info", "--format", "{{json .}}"))
    return {"host": f"{platform.system()} {platform.release()} {platform.machine()}",
            "docker": f"{info.get('OperatingSystem')}, {info.get('NCPU')} CPUs, "
                      f"{round(info.get('MemTotal', 0) / 2**30, 1)} GiB",
            "images": {"postgres": PG_IMAGE, "s3": S3_IMAGE, "api": API_IMAGE},
            "postgres_arch": sh("docker", "image", "inspect", "--format", "{{.Architecture}}", PG_IMAGE)}


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(prog="birdseye-restore-drill", description=__doc__.split("\n\n")[0])
    p.add_argument("--scale", type=int, default=10, help="pgbench scale (10 ≈ 150 MB)")
    p.add_argument("--write-seconds", type=int, default=300)
    p.add_argument("--objects", type=int, default=200)
    p.add_argument("--out", type=Path, help="directory for the result JSON")
    p.add_argument("--keep", action="store_true", help="leave the containers and volumes for inspection")
    a = p.parse_args(argv)
    d = Drill(a)
    try:
        result = d.go()
    finally:
        if not a.keep:
            d.cleanup()
    text = json.dumps(result, indent=2) + "\n"
    if a.out:
        a.out.mkdir(parents=True, exist_ok=True)
        path = a.out / f"{result['disaster_at'][:10]}-{d.id}.json"
        path.write_text(text)
        print(f"wrote {path}")
    print(f"RPO {result['rpo_s']} s (target {RPO_TARGET_S}), RTO {result['rto_s']} s (target {RTO_TARGET_S}): "
          f"{'PASS' if result['pass'] else 'FAIL'}")
    return 0 if result["pass"] else 1


if __name__ == "__main__":
    sys.exit(main())
