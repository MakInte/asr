"""The operations metrics Prometheus scrapes (plan 6.4): queue depth per class, pipeline latency, backup age,
certificate expiry, licence, disk. Synthetic data."""

from __future__ import annotations

import json
import re
import threading
import time
import urllib.error
import urllib.request
from datetime import UTC, datetime, timedelta

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import NameOID

from fieldvoice_api import opsmetrics

from .test_api import open_session


def samples(text: str) -> dict[str, float]:
    """{'name{a="1",b="2"}': value} for every sample line."""
    out = {}
    for line in text.splitlines():
        if line and not line.startswith("#"):
            key, value = line.rsplit(" ", 1)
            out[key] = float(value)
    return out


def test_queue_depth_pipeline_latency_and_archiver_come_from_the_database(pg, superuser, worker):
    sid, _, r = open_session(worker)
    assert r.status_code == 201, r.text
    org = superuser.execute("SELECT org_id FROM app.session WHERE id = %s", (sid,)).fetchone()[0]
    for ms in (1000, 2000, 3000, 4000, 100_000):
        superuser.execute("INSERT INTO app.pipeline_run (org_id, session_id, stage, engine, audio_ms, elapsed_ms, ok) "
                          "VALUES (%s, %s, 'stt', 'opsmetrics-test', 10000, %s, true)", (org, sid, ms))
    superuser.execute("INSERT INTO app.pipeline_run (org_id, session_id, stage, engine, elapsed_ms, ok) "
                      "VALUES (%s, %s, 'extract', 'opsmetrics-test', 500, false)", (org, sid))
    superuser.execute("INSERT INTO jobs.procrastinate_jobs (queue_name, task_name, args, status, scheduled_at) "
                      "VALUES ('opsmetrics-test', 'fv:noop', '{}', 'todo', now() - interval '5 minutes')")
    try:
        s = samples(opsmetrics.collect(opsmetrics.Sources(db_url=pg["migrate"])))
    finally:
        superuser.execute("DELETE FROM jobs.procrastinate_jobs WHERE queue_name = 'opsmetrics-test'")
        superuser.execute("DELETE FROM app.pipeline_run WHERE engine = 'opsmetrics-test'")
    assert s['fv_queue_jobs{queue="opsmetrics-test",status="todo"}'] == 1
    assert 295 <= s['fv_queue_oldest_todo_seconds{queue="opsmetrics-test"}'] < 600
    assert 'fv_queue_oldest_todo_seconds{queue="safety"}' in s           # always there, for the alert
    assert s['fv_pipeline_runs{engine="opsmetrics-test",ok="true",stage="stt"}'] == 5
    assert s['fv_pipeline_runs{engine="opsmetrics-test",ok="false",stage="extract"}'] == 1
    assert s['fv_pipeline_latency_seconds{engine="opsmetrics-test",quantile="0.5",stage="stt"}'] == 3.0
    assert s['fv_pipeline_latency_seconds{engine="opsmetrics-test",quantile="0.95",stage="stt"}'] > 50
    assert s['fv_pipeline_real_time_factor{engine="opsmetrics-test",stage="stt"}'] == 110_000 / 50_000
    assert 'fv_pipeline_latency_seconds{engine="opsmetrics-test",quantile="0.5",stage="extract"}' not in s
    assert s["fv_wal_archive_failing"] in (0, 1) and s['fv_ops_scrape_error{part="database"}'] == 0
    # No label names an org, user or session.
    text = opsmetrics.collect(opsmetrics.Sources(db_url=pg["migrate"]))
    assert str(org) not in text and sid not in text and "org" not in re.findall(r"(\w+)=", text)


def cert_pem(days: float) -> bytes:
    key = ec.generate_private_key(ec.SECP256R1())
    now = datetime.now(UTC)
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "birdseye.utility.example")])
    c = (x509.CertificateBuilder().subject_name(name).issuer_name(name).public_key(key.public_key())
         .serial_number(1).not_valid_before(now - timedelta(days=1)).not_valid_after(now + timedelta(days=days))
         .sign(key, hashes.SHA256()))
    return c.public_bytes(serialization.Encoding.PEM)


def test_backup_age_certificate_and_disk(tmp_path):
    now = time.time()
    (tmp_path / "base").mkdir()
    (tmp_path / "objects").mkdir()
    finished = datetime.fromtimestamp(now - 3600, UTC).strftime("%Y-%m-%dT%H:%M:%SZ")
    (tmp_path / "base" / "latest.json").write_text(json.dumps({"name": "x", "finished_at": finished}))
    cert = tmp_path / "cert.pem"
    cert.write_bytes(cert_pem(10))
    s = samples(opsmetrics.collect(opsmetrics.Sources(backup_dir=tmp_path, cert=cert, disks=[tmp_path]), now=now))
    assert abs(s["fv_backup_base_age_seconds"] - 3600) < 2
    assert s["fv_backup_objects_age_seconds"] > 365 * 86400                # never ran: alarms
    assert 9 * 86400 < s["fv_tls_cert_expiry_seconds"] < 10 * 86400
    assert 0 < s[f'fv_disk_free_ratio{{path="{tmp_path}"}}'] <= 1
    assert s['fv_ops_scrape_error{part="tls"}'] == 0

    cert.write_text("not a certificate")
    s = samples(opsmetrics.collect(opsmetrics.Sources(backup_dir=tmp_path, cert=cert), now=now))
    assert s['fv_ops_scrape_error{part="tls"}'] == 1 and "fv_tls_cert_expiry_seconds" not in s
    assert "fv_backup_base_age_seconds" in s                                # one broken part hides nothing else


def test_the_exporter_serves_the_prometheus_text_format(tmp_path):
    src = opsmetrics.Sources(backup_dir=tmp_path, health_url="http://127.0.0.1:9/healthz")
    srv = opsmetrics.server(src, 0, host="127.0.0.1")
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    try:
        port = srv.server_address[1]
        with urllib.request.urlopen(f"http://127.0.0.1:{port}/metrics", timeout=10) as r:
            assert r.headers["Content-Type"].startswith("text/plain; version=0.0.4")
            body = r.read().decode()
        assert "# TYPE fv_backup_base_age_seconds gauge" in body and "fv_api_healthy 0" in body
        try:
            urllib.request.urlopen(f"http://127.0.0.1:{port}/", timeout=10)
            raise AssertionError("expected 404")
        except urllib.error.HTTPError as err:
            assert err.code == 404
    finally:
        srv.shutdown()
