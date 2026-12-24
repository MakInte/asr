"""Plan 6.4: the appliance's monitoring. Prometheus, Loki and Grafana on the box, alerts mailed through the
utility's SMTP relay, no vendor telemetry. Static checks of deploy/appliance, then the tools' own checks
(`promtool test rules`, `amtool check-config`, `alloy validate`) in their images when Docker has them."""

from __future__ import annotations

import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

import pytest
import yaml

DEPLOY = Path(__file__).resolve().parents[3] / "deploy"
APPLIANCE = DEPLOY / "appliance"
MON = APPLIANCE / "monitoring"
COMPOSE = yaml.safe_load((APPLIANCE / "docker-compose.yml").read_text())
SERVICES = COMPOSE["services"]
MONITORING = ("ops-exporter", "prometheus", "alertmanager", "loki", "alloy", "grafana", "dcgm")
EXPORTER_SRC = (Path(__file__).resolve().parents[1] / "src" / "fieldvoice_api" / "opsmetrics.py").read_text()


def test_every_container_logs_to_rotated_files_with_its_service_name():
    for name, svc in SERVICES.items():
        log = svc.get("logging") or {}
        assert log.get("driver") == "json-file", name
        assert log["options"]["labels"] == "com.docker.compose.project,com.docker.compose.service", name
        assert log["options"]["max-size"] and log["options"]["max-file"], name


def test_monitoring_publishes_no_ports_and_runs_only_bundled_images():
    for name in MONITORING:
        assert "ports" not in SERVICES[name], name
        assert SERVICES[name].get("pull_policy") == "never", name
    assert SERVICES["dcgm"]["profiles"] == ["ai"]


def test_no_component_reports_usage_or_checks_for_updates():
    env = SERVICES["grafana"]["environment"]
    for key in ("GF_ANALYTICS_REPORTING_ENABLED", "GF_ANALYTICS_CHECK_FOR_UPDATES",
                "GF_ANALYTICS_CHECK_FOR_PLUGIN_UPDATES", "GF_ANALYTICS_FEEDBACK_LINKS_ENABLED",
                "GF_NEWS_NEWS_FEED_ENABLED", "GF_PLUGINS_PLUGIN_ADMIN_ENABLED", "GF_SNAPSHOTS_EXTERNAL_ENABLED",
                "GF_PUBLIC_DASHBOARDS_ENABLED", "GF_USERS_ALLOW_SIGN_UP", "GF_AUTH_ANONYMOUS_ENABLED"):
        assert env[key] == "false", key
    for key in ("GF_PLUGINS_PREINSTALL_DISABLED", "GF_PLUGINS_PUBLIC_KEY_RETRIEVAL_DISABLED",
                "GF_SECURITY_DISABLE_GRAVATAR", "GF_SECURITY_COOKIE_SECURE"):
        assert env[key] == "true", key
    assert env["GF_SECURITY_ADMIN_PASSWORD"] == "${FV_GRAFANA_ADMIN_PASSWORD:?}"
    assert yaml.safe_load((MON / "loki.yaml").read_text())["analytics"] == {"reporting_enabled": False}
    assert "--disable-reporting" in SERVICES["alloy"]["command"]
    assert "--cluster.listen-address= " in (MON / "alertmanager.sh").read_text()   # no gossip peers


def test_grafana_is_reachable_only_from_the_operations_addresses():
    caddy = (APPLIANCE / "Caddyfile").read_text()
    block = caddy[caddy.index("@grafana {"):caddy.index("handle @grafana")]
    assert "path /grafana /grafana/*" in block and "remote_ip {$FV_OPS_ALLOW:private_ranges}" in block
    assert "grafana" not in (DEPLOY / "caddy-routes.caddy").read_text()     # not in the dev stack's routes
    assert SERVICES["caddy"]["environment"]["FV_OPS_ALLOW"] == "${FV_OPS_ALLOW:-private_ranges}"


def test_prometheus_scrapes_the_exporters_and_loads_the_alerts():
    prom = yaml.safe_load((MON / "prometheus.yml").read_text())
    jobs = {j["job_name"]: j for j in prom["scrape_configs"]}
    targets = {n: j["static_configs"][0]["targets"] for n, j in jobs.items() if "static_configs" in j}
    assert targets["ops"] == ["ops-exporter:9188"] and targets["api"] == ["otel:8889"]
    assert jobs["gpu"]["file_sd_configs"] == [{"files": ["/prometheus/targets/gpu.json"]}]
    assert SERVICES["prometheus"]["entrypoint"] == ["/fieldvoice/prometheus.sh"]
    assert SERVICES["prometheus"]["environment"]["FV_GPU_METRICS"] == "${FV_GPU_METRICS:-false}"
    assert (MON / "prometheus.sh").stat().st_mode & 0o111
    assert SERVICES["ops-exporter"]["command"][-2:] == ["--port", "9188"]
    assert prom["rule_files"] == ["/etc/prometheus/alerts.yml"]
    mounts = SERVICES["prometheus"]["volumes"]
    assert "./monitoring/alerts.yml:/etc/prometheus/alerts.yml:ro" in mounts
    assert "${BIRDSEYE_BACKUP_DIR:?}:/backup:ro" in SERVICES["ops-exporter"]["volumes"]


def _alerts() -> list[dict]:
    return [r for g in yaml.safe_load((MON / "alerts.yml").read_text())["groups"] for r in g["rules"]]


def test_every_alert_has_a_rule_test_and_a_severity():
    tested = {t["alertname"] for case in yaml.safe_load((MON / "alerts.test.yml").read_text())["tests"]
              for t in case["alert_rule_test"] if t.get("exp_alerts")}
    names = {r["alert"] for r in _alerts()}
    assert names - tested == set()
    assert {r["labels"]["severity"] for r in _alerts()} <= {"critical", "warning"}
    # The plan's list: queue depth, STT/LLM latency, GPU, backup age, certificate expiry.
    assert {"SafetyQueueStuck", "QueueBacklog", "SpeechSlowerThanRealTime", "GpuHot", "DatabaseBackupStale",
            "WalArchiveFailing", "ObjectBackupStale", "CertificateExpiring", "OpsExporterDown"} <= names


def _metric_names(expr: str) -> set[str]:
    return set(re.findall(r"\b(fv_[a-z0-9_]+)", expr))


def test_alerts_and_dashboard_use_only_metrics_that_exist():
    """A renamed metric would silently turn an alert off; every fv_ name must be one the exporter or the api
    (fv_speech_end_to_report_seconds, through the collector) produces."""
    exported = set(re.findall(r'e\.add\("(fv_[a-z0-9_]+)"', EXPORTER_SRC)) | {"fv_ops_scrape_error"}
    api = {"fv_speech_end_to_report_seconds_bucket", "fv_session_e2e_seconds_bucket"}
    dash = json.loads((MON / "grafana" / "dashboards" / "birdseye-ops.json").read_text())
    exprs = [r["expr"] for r in _alerts()] + [t["expr"] for p in dash["panels"] for t in p.get("targets", [])]
    used = set().union(*(_metric_names(e) for e in exprs))
    assert used - exported - api == set()
    assert {"fv_queue_jobs", "fv_pipeline_latency_seconds", "fv_backup_base_age_seconds",
            "fv_tls_cert_expiry_seconds"} <= used


def test_the_dashboard_reads_only_the_local_datasources():
    dash = json.loads((MON / "grafana" / "dashboards" / "birdseye-ops.json").read_text())
    assert dash["uid"] == "birdseye-ops" and not dash["editable"]
    uids = {p["datasource"]["uid"] for p in dash["panels"] if "datasource" in p}
    assert uids <= {"prometheus", "loki"}
    sources = yaml.safe_load((MON / "grafana" / "provisioning" / "datasources" / "birdseye.yaml").read_text())
    assert {d["url"] for d in sources["datasources"]} == {"http://prometheus:9090", "http://loki:3100",
                                                          "http://alertmanager:9093"}
    titles = " ".join(p["title"] for p in dash["panels"]).lower()
    for want in ("queue", "speech recognition", "extraction (llm)", "gpu", "backup", "certificate", "licence"):
        assert want in titles, want


# ---- the tools' own checks, in the images the bundle ships ----

@pytest.fixture
def shared_tmp(tmp_path):
    """A directory Docker can mount: Docker Desktop on macOS shares the home directory, not pytest's tmp."""
    if sys.platform != "darwin":
        yield tmp_path
        return
    base = Path.home() / ".cache" / "fieldvoice-tests"
    base.mkdir(parents=True, exist_ok=True)
    d = Path(tempfile.mkdtemp(dir=base))
    yield d
    shutil.rmtree(d, ignore_errors=True)


def _image(ref: str) -> str:
    """The image the appliance runs; skipped without it, failed instead in CI (FV_MONITORING_TOOLS_REQUIRED)."""
    image = next(s["image"] for s in SERVICES.values() if s.get("image", "").startswith(ref + ":"))
    missing = pytest.fail if os.environ.get("FV_MONITORING_TOOLS_REQUIRED") else pytest.skip
    if not shutil.which("docker"):
        missing("no docker")
    if subprocess.run(["docker", "image", "inspect", image], capture_output=True).returncode:
        missing(f"{image} is not loaded (docker pull {image})")
    return image


def _run(image: str, *args: str, entrypoint: str, mounts: dict[Path, str], env: dict[str, str] | None = None):
    cmd = ["docker", "run", "--rm", "--network", "none", "--entrypoint", entrypoint]
    for src, dst in mounts.items():
        # The images run as nobody; pytest's tmp dirs are 0700 on Linux (CI), so let others in.
        if src.is_dir():
            src.chmod(src.stat().st_mode | 0o055)
        cmd += ["-v", f"{src}:{dst}"]
    for k, v in (env or {}).items():
        cmd += ["-e", f"{k}={v}"]
    return subprocess.run([*cmd, image, *args], capture_output=True, text=True, timeout=120)


def test_promtool_passes_the_rule_tests_and_the_config():
    image = _image("prom/prometheus")
    r = _run(image, "test", "rules", "/w/alerts.test.yml", entrypoint="promtool", mounts={MON: "/w:ro"})
    assert r.returncode == 0 and "SUCCESS" in r.stdout, r.stdout + r.stderr
    r = _run(image, "check", "config", "/etc/prometheus/prometheus.yml", entrypoint="promtool",
             mounts={MON: "/etc/prometheus:ro"})
    assert r.returncode == 0 and "16 rules found" in r.stdout, r.stdout + r.stderr


def test_the_rule_tests_catch_a_weakened_alert(shared_tmp):
    tmp_path = shared_tmp
    """Mutation check: raise the safety threshold and the rule tests must fail."""
    image = _image("prom/prometheus")
    (tmp_path / "alerts.yml").write_text((MON / "alerts.yml").read_text().replace(
        'fv_queue_oldest_todo_seconds{queue="safety"} > 120', 'fv_queue_oldest_todo_seconds{queue="safety"} > 600'))
    (tmp_path / "alerts.test.yml").write_text((MON / "alerts.test.yml").read_text())
    r = _run(image, "test", "rules", "/w/alerts.test.yml", entrypoint="promtool", mounts={tmp_path: "/w:ro"})
    assert r.returncode != 0 and "SafetyQueueStuck" in r.stdout + r.stderr


@pytest.mark.parametrize("env,mails", [({"FV_SMTP_HOST": "mail.utility.example",
                                         "FV_ALERT_MAIL_TO": "ops@utility.example,oncall@utility.example"}, True),
                                       ({"FV_SMTP_HOST": "", "FV_ALERT_MAIL_TO": ""}, False)])
def test_alertmanager_config_mails_the_site_or_nobody(shared_tmp, env, mails):
    tmp_path = shared_tmp
    image = _image("prom/alertmanager")
    script = (MON / "alertmanager.sh").read_text()
    # Render only: stop before exec, then let amtool check what was written.
    (tmp_path / "render.sh").write_text(script[:script.index("exec /bin/alertmanager")] +
                                        'amtool check-config "$conf" && cat "$conf"\n')
    (tmp_path / "data").mkdir()
    (tmp_path / "data").chmod(0o777)
    r = _run(image, "/w/render.sh", entrypoint="sh", mounts={tmp_path: "/w", tmp_path / "data": "/alertmanager"},
             env=env)
    assert r.returncode == 0 and "SUCCESS" in r.stdout, r.stdout + r.stderr
    conf = yaml.safe_load(r.stdout[r.stdout.index("route:"):])
    site = conf["receivers"][0]
    if mails:
        assert site["email_configs"][0]["to"] == "ops@utility.example,oncall@utility.example"
        assert site["email_configs"][0]["smarthost"] == "mail.utility.example:25"
        assert site["email_configs"][0]["send_resolved"] is True
    else:
        assert "email_configs" not in site and "Grafana only" in r.stderr


def test_alertmanager_refuses_settings_that_would_break_its_config():
    image = _image("prom/alertmanager")
    for env in ({"FV_ALERT_MAIL_TO": "a@b.example'"}, {"FV_SMTP_FROM": "x}"}, {"FV_SMTP_REQUIRE_TLS": "yes"}):
        r = _run(image, "/m/alertmanager.sh", entrypoint="sh", mounts={MON: "/m:ro"}, env=env)
        assert r.returncode == 1, (env, r.stdout, r.stderr)


@pytest.mark.parametrize("gpu,code,listed", [("true", 0, [{"targets": ["dcgm:9400"]}]), ("false", 0, []),
                                             ("", 0, []), ("yes", 1, None)])
def test_prometheus_scrapes_the_gpu_only_when_the_ai_profile_runs(shared_tmp, gpu, code, listed):
    """Without dcgm, a static target makes Docker ask the site's DNS for "dcgm" every scrape (plan 6.7)."""
    tmp_path = shared_tmp
    image = _image("prom/prometheus")
    script = (MON / "prometheus.sh").read_text()
    (tmp_path / "render.sh").write_text(script[:script.index("exec /bin/prometheus")] +
                                        "cat /prometheus/targets/gpu.json\n")
    (tmp_path / "data").mkdir()
    (tmp_path / "data").chmod(0o777)
    env = {"FV_GPU_METRICS": gpu} if gpu else {}
    r = _run(image, "/w/render.sh", entrypoint="sh", mounts={tmp_path: "/w", tmp_path / "data": "/prometheus"},
             env=env)
    assert r.returncode == code, r.stdout + r.stderr
    if listed is not None:
        assert json.loads(r.stdout) == listed


def test_alloy_accepts_its_config():
    image = _image("grafana/alloy")
    r = _run(image, "validate", "/w/alloy.alloy", entrypoint="/bin/alloy", mounts={MON: "/w:ro"})
    assert r.returncode == 0, r.stdout + r.stderr
