"""The support bundle (plan 6.5): what a vendor engineer needs to diagnose an appliance, with nobody's data in it.

`fieldvoice-admin support-bundle OUT.zip` (and `birdseye support-bundle`) collects

* `versions.json`: Python packages, the release manifest's version, Postgres, PostGIS, the schema revision
  and whether PostGIS `geography_overlaps` is still LEAKPROOF (tiles.py needs it);
* `config.json`: the process settings with every secret replaced by `"[set]"` (or null when unset) and the
  password taken out of every URL; `env/<name>` the same for Compose env files;
* `metrics.json`: counts only: job queue depth and the oldest waiting job per queue, sessions by state over
  the last day, the speech pipeline's per-stage figures, database size;
* `logs/<name>.log`: the last `MAX_LOG_LINES` lines of each log file given, scrubbed.

**Redaction.** Every field the appliance knows is tagged (`FIELD_TAGS`); a field tagged `pii`, `location` or
`audio_ref` is dropped wherever it appears in a JSON value (config, metrics, JSON log lines). Plain-text log
lines can't be read by field, so `TEXT_RULES` replace what those tags cover by pattern: e-mail addresses,
phone numbers, bearer tokens and JWTs, coordinate pairs and WKT, object-store keys of audio, photos and
imports. `MANIFEST.json` lists every file with its SHA-256 and how many values each tag dropped.

Nothing is written until the operator has seen the contents: the CLI prints `preview()` and asks, unless
`--yes`. Nothing is sent anywhere; the operator hands the file over.
"""

from __future__ import annotations

import hashlib
import io
import json
import platform
import re
import zipfile
from collections import Counter
from dataclasses import dataclass, field
from datetime import UTC, datetime
from importlib import metadata
from pathlib import Path
from typing import Any
from urllib.parse import urlsplit, urlunsplit

DROP = ("pii", "location", "audio_ref")
MAX_LOG_LINES = 20_000
PACKAGES = ("fieldvoice-api", "fieldvoice-core", "fastapi", "uvicorn", "psycopg", "procrastinate", "sherpa-onnx",
            "pyogrio", "cryptography", "opentelemetry-sdk")

_PII = ("display_name", "name_of_person", "email", "phone", "username", "preferred_username", "kc_sub", "sub",
        "user_id", "created_by", "decided_by", "requested_by", "granted_by", "filed_by", "author", "actor",
        "reporter", "transcript", "text", "say", "utterance", "note", "notes", "reason", "comment", "description",
        "ip", "client_ip", "remote_addr", "x_forwarded_for", "user_agent", "fcm_token", "push_token", "cast",
        "cast_users", "members")
_LOCATION = ("lat", "lon", "lng", "latitude", "longitude", "point", "geom", "geometry", "location", "position",
             "coordinates", "bbox", "accuracy_m", "trail", "polygon", "address")
_AUDIO = ("audio_ref", "object_key", "chunk_key", "audio_key", "s3_key", "clip", "audio_url", "events_key")

#: Field name (lower case) → its tags. A field not listed has none.
FIELD_TAGS: dict[str, frozenset[str]] = {
    **{k: frozenset({"pii"}) for k in _PII},
    **{k: frozenset({"location"}) for k in _LOCATION},
    **{k: frozenset({"audio_ref"}) for k in _AUDIO},
}

#: For plain text: (tag, pattern, replacement).
TEXT_RULES: list[tuple[str, re.Pattern[str], str]] = [
    ("pii", re.compile(r"\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}\b"), "[email]"),
    ("pii", re.compile(r"(?i)\bbearer\s+[A-Za-z0-9._~+/=-]+"), "Bearer [token]"),
    ("pii", re.compile(r"\beyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]*"), "[jwt]"),
    ("pii", re.compile(r"(?<![\w.])(?:\+?1[ .-]?)?\(?\d{3}\)?[ .-]\d{3}[ .-]\d{4}(?![\w.])"), "[phone]"),
    ("pii", re.compile(r"\b(?:\d{1,3}\.){3}\d{1,3}\b"), "[ip]"),
    ("location", re.compile(r"(?i)\b(?:MULTI)?(?:POINT|LINESTRING|POLYGON)\s*Z?\s*\([-\d.,\s()]*\)"), "[geometry]"),
    ("location", re.compile(r"-?\d{1,3}\.\d{3,}\s*[, ]\s*-?\d{1,3}\.\d{3,}"), "[coordinates]"),
    ("audio_ref", re.compile(r"\bs3://\S+"), "[object]"),
    ("audio_ref", re.compile(r"\b(?:org/[0-9a-f-]{36}/s|photos/[0-9a-f-]{36}|imports/[0-9a-f-]{36})/\S+"),
     "[object]"),
]

_SECRET = re.compile(r"(?i)(secret|password|passwd|token|credential|private|(^|_)key$|access_key|api_key)")
_SECRET_OK = {"licence_keys_file", "datapack_keys_file", "tsa_key_file", "s3_access_key_id"}


def tags_of(key: str) -> frozenset[str]:
    return FIELD_TAGS.get(key.lower(), frozenset())


def strip(value: Any, counts: Counter, drop: tuple[str, ...] = DROP) -> Any:
    """`value` without the fields tagged with any of `drop`, at any depth; strings are scrubbed as text."""
    if isinstance(value, dict):
        out = {}
        for k, v in value.items():
            hit = tags_of(str(k)) & set(drop)
            if hit:
                counts.update(hit)
                continue
            out[k] = strip(v, counts, drop)
        return out
    if isinstance(value, list):
        return [strip(v, counts, drop) for v in value]
    if isinstance(value, str):
        return scrub_text(value, counts, drop)
    return value


def scrub_text(s: str, counts: Counter, drop: tuple[str, ...] = DROP) -> str:
    for tag, rx, repl in TEXT_RULES:
        if tag in drop:
            s, n = rx.subn(repl, s)
            if n:
                counts[tag] += n
    return s


def scrub_line(line: str, counts: Counter) -> str:
    """A log line: a JSON object is stripped by field (Docker's json-file lines too); anything else as text."""
    body = line.rstrip("\n")
    if body.lstrip().startswith("{"):
        try:
            obj = json.loads(body)
        except ValueError:
            obj = None
        if isinstance(obj, dict):
            return json.dumps(strip(obj, counts), separators=(",", ":"), ensure_ascii=False)
    return scrub_text(body, counts)


def _is_secret(name: str) -> bool:
    return name.lower() not in _SECRET_OK and bool(_SECRET.search(name))


def _url_without_password(v: str) -> str:
    try:
        u = urlsplit(v)
    except ValueError:
        return v
    if u.password is None:
        return v
    host = u.hostname or ""
    netloc = f"{u.username}:[removed]@{host}" + (f":{u.port}" if u.port else "")
    return urlunsplit((u.scheme, netloc, u.path, u.query, u.fragment))


def strip_config(cfg: dict[str, Any]) -> dict[str, Any]:
    """Settings without secrets: a secret's value becomes "[set]" (null if unset); URLs lose their password."""
    out: dict[str, Any] = {}
    for k, v in sorted(cfg.items()):
        if _is_secret(k):
            out[k] = "[set]" if v not in (None, "") else None
        elif isinstance(v, str) and "://" in v:
            out[k] = _url_without_password(v)
        else:
            out[k] = v
    return out


def strip_env(text: str) -> str:
    """A KEY=VALUE env file with every secret's value removed and URL passwords taken out."""
    lines = []
    for line in text.splitlines():
        m = re.match(r"^\s*(export\s+)?([A-Za-z_][A-Za-z0-9_]*)\s*=(.*)$", line)
        if not m:
            lines.append(line if line.strip().startswith("#") or not line.strip() else "[removed]")
            continue
        name, value = m.group(2), m.group(3).strip()
        if _is_secret(name):
            value = "[set]" if value.strip("'\"") else ""
        elif "://" in value:
            value = _url_without_password(value.strip("'\""))
        lines.append(f"{name}={value}")
    return "\n".join(lines) + "\n"


@dataclass
class Bundle:
    files: dict[str, bytes] = field(default_factory=dict)
    dropped: Counter = field(default_factory=Counter)
    notes: list[str] = field(default_factory=list)

    def add_json(self, name: str, value: Any) -> None:
        self.files[name] = (json.dumps(strip(value, self.dropped), indent=2, sort_keys=True, default=str)
                            + "\n").encode()

    def manifest(self) -> dict[str, Any]:
        return {"bundle": "birdseye-support", "version": 1,
                "created_at": datetime.now(UTC).replace(microsecond=0).isoformat(),
                "dropped_tags": list(DROP), "dropped": {t: self.dropped.get(t, 0) for t in DROP},
                "notes": self.notes,
                "files": {n: {"bytes": len(b), "sha256": hashlib.sha256(b).hexdigest()}
                          for n, b in sorted(self.files.items())}}


def versions(db: dict[str, Any] | None, release_manifest: str | None) -> dict[str, Any]:
    pkgs = {}
    for name in PACKAGES:
        try:
            pkgs[name] = metadata.version(name)
        except metadata.PackageNotFoundError:
            pkgs[name] = None
    release = None
    if release_manifest and Path(release_manifest).is_file():
        m = json.loads(Path(release_manifest).read_text())
        release = {k: m.get(k) for k in ("version", "min_from_version", "created_at")}
    return {"python": platform.python_version(), "platform": platform.platform(), "packages": pkgs,
            "release": release, "database": db}


DB_SQL = {
    "server_version": "SELECT current_setting('server_version') AS v",
    "postgis": "SELECT postgis_lib_version() AS v",
    "schema_revision": "SELECT version_num AS v FROM app.alembic_version",
    "geography_overlaps_leakproof": """SELECT bool_and(p.proleakproof) AS v FROM pg_proc p
                                       WHERE p.proname = 'geography_overlaps'""",
    "database_bytes": "SELECT pg_database_size(current_database()) AS v",
}

METRICS_SQL = {
    "jobs": """SELECT j.queue_name AS queue, j.status::text AS status, count(*) AS n,
                      extract(epoch FROM now() - min(coalesce(j.scheduled_at, d.at))
                                                   FILTER (WHERE j.status = 'todo')) AS oldest_s
               FROM jobs.procrastinate_jobs j
               LEFT JOIN LATERAL (SELECT min(e.at) AS at FROM jobs.procrastinate_events e
                                  WHERE e.job_id = j.id AND e.type = 'deferred') d ON true
               GROUP BY 1, 2 ORDER BY 1, 2""",
    "sessions_last_day": """SELECT state, count(*) AS n FROM app.session
                            WHERE created_at > now() - interval '1 day' GROUP BY 1 ORDER BY 1""",
}


def from_database(url: str) -> tuple[dict[str, Any], dict[str, Any]]:
    """(database versions, metrics) as the owner role; counts and settings only, never rows."""
    import psycopg
    from psycopg.rows import dict_row

    from .admin import PIPELINE_STATS_SQL

    db: dict[str, Any] = {}
    metrics: dict[str, Any] = {}
    with psycopg.connect(url, row_factory=dict_row, autocommit=True) as conn:
        for k, sql in DB_SQL.items():
            try:
                with conn.transaction():
                    row = conn.execute(sql).fetchone()
                db[k] = row["v"] if row else None
            except psycopg.Error as e:
                db[k] = f"unavailable: {type(e).__name__}"
        with conn.transaction():
            conn.execute("SET LOCAL ROLE fv_owner")
            for k, sql in METRICS_SQL.items():
                metrics[k] = [{kk: (float(vv) if kk == "oldest_s" and vv is not None else vv)
                               for kk, vv in r.items()} for r in conn.execute(sql).fetchall()]
            stats = conn.execute(PIPELINE_STATS_SQL, {"hours": 24, "org": None}).fetchall()
        metrics["pipeline_last_day"] = [
            {k: (float(v) if k in ("real_time_factor", "audio_h") and v is not None else v)
             for k, v in r.items() if k not in ("first", "last")} for r in stats]
    return db, metrics


def collect(settings: Any, *, db_url: str | None = None, logs: dict[str, Path] | None = None,
            env_files: dict[str, Path] | None = None, release_manifest: str | None = None) -> Bundle:
    b = Bundle()
    db = metrics = None
    if db_url:
        try:
            db, metrics = from_database(db_url)
        except Exception as e:  # noqa: BLE001 - a support bundle is most needed when the database is broken
            b.notes.append(f"database unreachable: {type(e).__name__}: {str(e).splitlines()[0][:200]}")
    else:
        b.notes.append("no database URL (FV_MIGRATE_DATABASE_URL): versions and metrics leave the database out")
    b.add_json("versions.json", versions(db, release_manifest))
    b.add_json("config.json", strip_config(settings.model_dump()))
    if metrics is not None:
        b.add_json("metrics.json", metrics)
    for name, path in sorted((env_files or {}).items()):
        b.files[f"env/{name}"] = strip_env(Path(path).read_text()).encode()
    for name, path in sorted((logs or {}).items()):
        lines = Path(path).read_text(errors="replace").splitlines()
        if len(lines) > MAX_LOG_LINES:
            b.notes.append(f"logs/{name}.log: the last {MAX_LOG_LINES} of {len(lines)} lines")
            lines = lines[-MAX_LOG_LINES:]
        b.files[f"logs/{name}.log"] = ("\n".join(scrub_line(x, b.dropped) for x in lines) + "\n").encode()
    return b


def preview(b: Bundle, head: int = 15) -> str:
    """What the operator sees before anything is written: every file, its size, and its contents (logs: the
    first `head` lines; `--print` shows all of them)."""
    m = b.manifest()
    out = ["Support bundle contents (nothing has been written yet):", ""]
    for n, info in m["files"].items():
        out.append(f"  {n:<32} {info['bytes']:>10,} bytes")
    out += ["", "Dropped or replaced: " + ", ".join(f"{t} {m['dropped'][t]}" for t in DROP)]
    out += [f"Note: {x}" for x in m["notes"]]
    for n in sorted(b.files):
        text = b.files[n].decode(errors="replace").splitlines()
        shown = text if not n.startswith("logs/") else text[:head]
        out += ["", f"----- {n} -----", *shown]
        if len(shown) < len(text):
            out.append(f"… {len(text) - len(shown)} more lines")
    return "\n".join(out) + "\n"


def write(b: Bundle, out: str | Path) -> dict[str, Any]:
    """Writes the zip (refusing to overwrite) and returns its manifest."""
    m = b.manifest()
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as z:
        z.writestr("MANIFEST.json", json.dumps(m, indent=2) + "\n")
        for n in sorted(b.files):
            z.writestr(n, b.files[n])
    with open(out, "xb") as f:
        f.write(buf.getvalue())
    return m
