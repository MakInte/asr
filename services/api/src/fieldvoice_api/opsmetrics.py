"""The appliance's operations metrics for Prometheus (plan 6.4): what the api's OTLP metrics don't cover.

    fieldvoice-admin ops-exporter [--port 9188]

Serves `GET /metrics` in the Prometheus text format, computed at each scrape (Prometheus asks every 30 s):

    fv_queue_jobs{queue,status}                    jobs per queue (safety, notify, ingest, stt, …) and status
    fv_queue_oldest_todo_seconds{queue}            age of the oldest job still waiting, per queue
    fv_pipeline_latency_seconds{stage,engine,quantile}
                                                   STT (`stt`) and LLM (`extract`) wall time, last hour, p50/p95
    fv_pipeline_runs{stage,engine,ok}              runs in the last hour
    fv_pipeline_real_time_factor{stage,engine}     wall time per second of audio, last hour
    fv_backup_base_age_seconds                     since the newest base backup finished (plan 6.3)
    fv_backup_objects_age_seconds                  since the last full object-mirror pass
    fv_wal_archive_failing                         1 when the last WAL archive attempt failed
    fv_wal_archived_total, fv_wal_archive_failed_total
    fv_tls_cert_expiry_seconds                     until the site certificate expires
    fv_licence_days_left, fv_licence_state{state}  plan 6.6 (a banner, never a lock-out)
    fv_disk_free_ratio{path}, fv_disk_free_bytes{path}
    fv_api_healthy                                 the api answers /healthz
    fv_ops_scrape_error{part}                      1 for a part that could not be read this time

No label carries an org, a user, a session or any content. Nothing here is sent anywhere: Prometheus on the
same box pulls it.
"""

from __future__ import annotations

import json
import shutil
import time
import urllib.request
from dataclasses import dataclass, field
from datetime import UTC, datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any

PIPELINE_SQL = """
SELECT stage, engine, ok, count(*) AS runs,
       percentile_cont(0.5) WITHIN GROUP (ORDER BY elapsed_ms) / 1000.0 AS p50,
       percentile_cont(0.95) WITHIN GROUP (ORDER BY elapsed_ms) / 1000.0 AS p95,
       sum(elapsed_ms)::float8 / nullif(sum(audio_ms), 0) AS rtf
FROM app.pipeline_run WHERE created_at > now() - interval '1 hour'
GROUP BY stage, engine, ok ORDER BY 1, 2, 3"""

ARCHIVER_SQL = """SELECT archived_count, failed_count,
       coalesce(last_failed_time > coalesce(last_archived_time, '-infinity'), false) AS failing
FROM pg_stat_archiver"""


@dataclass
class Exposition:
    families: dict[str, tuple[str, str, list[tuple[dict[str, str], float]]]] = field(default_factory=dict)

    def add(self, name: str, help_: str, value: float, labels: dict[str, Any] | None = None, kind: str = "gauge"):
        fam = self.families.setdefault(name, (kind, help_, []))
        fam[2].append(({k: str(v) for k, v in (labels or {}).items()}, float(value)))

    def text(self) -> str:
        out = []
        for name, (kind, help_, samples) in self.families.items():
            out.append(f"# HELP {name} {help_}")
            out.append(f"# TYPE {name} {kind}")
            for labels, value in samples:
                lab = ",".join(f'{k}="{_escape(v)}"' for k, v in sorted(labels.items()))
                out.append(f"{name}{{{lab}}} {_num(value)}" if lab else f"{name} {_num(value)}")
        return "\n".join(out) + "\n"


def _escape(v: str) -> str:
    return v.replace("\\", "\\\\").replace("\n", "\\n").replace('"', '\\"')


def _num(v: float) -> str:
    if v != v:
        return "NaN"
    return repr(int(v)) if v.is_integer() and abs(v) < 2 ** 53 else repr(v)


def database(e: Exposition, url: str) -> None:
    import psycopg
    from psycopg.rows import dict_row

    from .supportbundle import METRICS_SQL

    with psycopg.connect(url, row_factory=dict_row, autocommit=True, connect_timeout=5) as conn:
        with conn.transaction():
            conn.execute("SET LOCAL ROLE fv_owner")
            jobs = conn.execute(METRICS_SQL["jobs"]).fetchall()
            runs = conn.execute(PIPELINE_SQL).fetchall()
        arch = conn.execute(ARCHIVER_SQL).fetchone()
    oldest: dict[str, float] = {}
    for r in jobs:
        e.add("fv_queue_jobs", "Jobs per queue and status", r["n"], {"queue": r["queue"], "status": r["status"]})
        if r["status"] == "todo" and r["oldest_s"] is not None:
            oldest[r["queue"]] = max(0.0, float(r["oldest_s"]))
    for q in sorted({r["queue"] for r in jobs} | {"safety"}):
        e.add("fv_queue_oldest_todo_seconds", "Age of the oldest waiting job", oldest.get(q, 0.0), {"queue": q})
    for r in runs:
        lab = {"stage": r["stage"], "engine": r["engine"]}
        e.add("fv_pipeline_runs", "Pipeline runs in the last hour", r["runs"], {**lab, "ok": str(r["ok"]).lower()})
        if r["ok"]:
            e.add("fv_pipeline_latency_seconds", "Pipeline stage wall time, last hour", r["p50"],
                  {**lab, "quantile": "0.5"})
            e.add("fv_pipeline_latency_seconds", "Pipeline stage wall time, last hour", r["p95"],
                  {**lab, "quantile": "0.95"})
            if r["rtf"] is not None:
                e.add("fv_pipeline_real_time_factor", "Wall time per second of audio, last hour", r["rtf"], lab)
    if arch:
        e.add("fv_wal_archived_total", "WAL segments archived", arch["archived_count"], kind="counter")
        e.add("fv_wal_archive_failed_total", "WAL archive attempts that failed", arch["failed_count"], kind="counter")
        e.add("fv_wal_archive_failing", "1 if the last WAL archive attempt failed", int(arch["failing"]))


def _age(path: Path, key: str, now: float) -> float | None:
    """Seconds since the time in the JSON file's `key`, else since the file was written."""
    if not path.is_file():
        return None
    try:
        at = json.loads(path.read_text()).get(key)
        if at:
            return now - datetime.fromisoformat(at.replace("Z", "+00:00")).timestamp()
    except (ValueError, AttributeError):
        pass
    return now - path.stat().st_mtime


def backups(e: Exposition, backup_dir: Path, now: float) -> None:
    # A missing file reports as "very old" so the alert fires on a backup that never ran.
    never = 10 * 365 * 86400.0
    base = _age(backup_dir / "base" / "latest.json", "finished_at", now)
    objs = _age(backup_dir / "objects" / "last-sync.json", "finished_at", now)
    e.add("fv_backup_base_age_seconds", "Since the newest base backup finished", never if base is None else base)
    e.add("fv_backup_objects_age_seconds", "Since the last object-mirror pass", never if objs is None else objs)


def tls(e: Exposition, cert_path: Path, now: float) -> None:
    from cryptography import x509

    cert = x509.load_pem_x509_certificates(cert_path.read_bytes())[0]
    e.add("fv_tls_cert_expiry_seconds", "Until the site certificate expires",
          cert.not_valid_after_utc.timestamp() - now)


def licence(e: Exposition, settings: Any) -> None:
    from . import licence as lic

    st = lic.current(settings)
    r = st.render()
    for state in ("valid", "expiring", "expired", "missing", "invalid", "other_install"):
        e.add("fv_licence_state", "The licence state (1 for the current one)", int(st.state == state),
              {"state": state})
    if r.get("days_left") is not None:
        e.add("fv_licence_days_left", "Days until the licence expires", r["days_left"])


def disks(e: Exposition, paths: list[Path]) -> None:
    for p in paths:
        u = shutil.disk_usage(p)
        e.add("fv_disk_free_bytes", "Free bytes", u.free, {"path": str(p)})
        e.add("fv_disk_free_ratio", "Free share of the disk", u.free / u.total if u.total else 0.0, {"path": str(p)})


def api_health(e: Exposition, url: str) -> None:
    try:
        with urllib.request.urlopen(url, timeout=5) as r:
            ok = r.status == 200
    except OSError:
        ok = False
    e.add("fv_api_healthy", "The api answers /healthz", int(ok))


@dataclass
class Sources:
    db_url: str | None = None
    backup_dir: Path | None = None
    cert: Path | None = None
    disks: list[Path] = field(default_factory=list)
    health_url: str | None = None
    settings: Any = None


def collect(src: Sources, now: float | None = None) -> str:
    now = time.time() if now is None else now
    e = Exposition()
    parts = [("database", lambda: src.db_url and database(e, src.db_url)),
             ("backups", lambda: src.backup_dir and backups(e, src.backup_dir, now)),
             ("tls", lambda: src.cert and tls(e, src.cert, now)),
             ("licence", lambda: src.settings is not None and licence(e, src.settings)),
             ("disks", lambda: disks(e, src.disks)),
             ("api", lambda: src.health_url and api_health(e, src.health_url))]
    for part, fn in parts:
        try:
            fn()
            failed = 0
        except Exception:  # noqa: BLE001 - one broken part must not hide the others; the gauge alarms
            failed = 1
        e.add("fv_ops_scrape_error", "1 if this part could not be read", failed, {"part": part})
    return e.text()


def server(src: Sources, port: int, host: str = "0.0.0.0") -> ThreadingHTTPServer:
    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):  # noqa: N802 - http.server's name
            if self.path not in ("/metrics", "/metrics/"):
                self.send_error(404)
                return
            body = collect(src).encode()
            self.send_response(200)
            self.send_header("Content-Type", "text/plain; version=0.0.4; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, *args):
            pass

    return ThreadingHTTPServer((host, port), Handler)


def serve(src: Sources, port: int) -> None:
    server(src, port).serve_forever()


def from_env() -> Sources:
    import os

    from .settings import Settings

    def path(var: str, default: str) -> Path | None:
        p = Path(os.environ.get(var, default))
        return p if p.exists() else None

    return Sources(db_url=os.environ.get("FV_MIGRATE_DATABASE_URL"),
                   backup_dir=path("FV_OPS_BACKUP_DIR", "/backup"),
                   cert=path("FV_OPS_TLS_CERT", "/tls/cert.pem"),
                   disks=[p for p in (path("FV_OPS_DATA_DIR", "/srv/birdseye"), path("FV_OPS_BACKUP_DIR", "/backup"))
                          if p is not None],
                   health_url=os.environ.get("FV_OPS_HEALTH_URL", "http://api:8000/healthz"),
                   settings=Settings())
