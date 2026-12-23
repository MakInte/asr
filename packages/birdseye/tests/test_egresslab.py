"""The egress lab's compose changes (plan 6.7). The lab run itself is recorded in evals/egress-lab."""

import json
import shutil
import subprocess
from pathlib import Path

import pytest

from birdseye import build, egresslab, lifecycle

BACKUP = "/mnt/backup"


def resolved_example() -> dict:
    def bind(source, target, ro=False):
        return {"type": "bind", "source": source, "target": target, **({"read_only": True} if ro else {})}
    return {
        "name": "birdseye", "x-api": {}, "networks": {"default": {"name": "birdseye_default", "ipam": {}}},
        "volumes": {"grafana": {"name": "birdseye_grafana"}},
        "services": {
            "api": {"image": "fieldvoice/api:lab", "volumes": [bind("/etc/birdseye", "/etc/birdseye", True)],
                    "networks": {"default": None}},
            "db": {"image": "postgis", "volumes": [bind("/srv/birdseye/pg", "/var/lib/postgresql"),
                                                   bind(BACKUP, "/backup")], "depends_on": ["x"]},
            "objects-backup": {"image": "fieldvoice/api:lab",
                               "volumes": [bind(BACKUP + "/objects", "/backup/objects")]},
            "ops-exporter": {"image": "fieldvoice/api:lab",
                             "volumes": [bind("/srv/birdseye/tls", "/tls", True), bind(BACKUP, "/backup", True)]},
            "caddy": {"image": "caddy", "ports": [{"target": 443, "published": "443"}]},
            "alloy": {"image": "alloy", "volumes": [bind("/var/lib/docker/containers", "/var/lib/docker/containers",
                                                         True)]},
        },
    }


def test_the_lab_blocks_the_way_out_and_routes_dns_to_the_logger(tmp_path):
    c = egresslab.lab_config(resolved_example(), tmp_path, BACKUP, "/lab/docker-logs")
    assert c["networks"]["default"]["internal"] is True
    assert c["networks"]["default"]["ipam"]["config"] == [{"subnet": egresslab.SUBNET}]
    assert "name" not in c and "x-api" not in c
    log = c["services"]["dnslog"]
    assert log["networks"] == {"default": {"ipv4_address": egresslab.DNS_IP}}
    for name, svc in c["services"].items():
        assert "ports" not in svc, name
        if name != "dnslog":
            assert svc["dns"] == [egresslab.DNS_IP], name
            assert svc["depends_on"]["dnslog"]["condition"] == "service_started", name
    mounts = {n: {m["target"]: (m["type"], m["source"], m.get("read_only", False)) for m in s.get("volumes", [])}
              for n, s in c["services"].items()}
    assert mounts["api"]["/etc/birdseye"] == ("bind", str(tmp_path / "etc"), True)
    assert mounts["db"]["/var/lib/postgresql"] == ("volume", "srv-pg", False)
    assert mounts["db"]["/backup"] == ("volume", "backup", False)
    assert mounts["objects-backup"] == {"/backup": ("volume", "backup", False)}   # same subdirectory, one disk
    assert mounts["ops-exporter"]["/backup"] == ("volume", "backup", True)
    assert mounts["ops-exporter"]["/tls"] == ("bind", str(tmp_path / "srv" / "tls"), True)
    assert mounts["alloy"]["/var/lib/docker/containers"][1] == "/lab/docker-logs"
    assert {"srv-pg", "backup", "grafana"} <= set(c["volumes"])
    assert "JAVA_OPTS_KC_HEAP" not in str(c["services"].get("idp"))


def test_the_lab_can_cap_keycloaks_heap(tmp_path):
    example = resolved_example()
    example["services"]["idp"] = {"image": "keycloak", "environment": {"KC_DB": "postgres"}}
    c = egresslab.lab_config(example, tmp_path, BACKUP, "/x", kc_heap="-Xmx768m")
    assert c["services"]["idp"]["environment"] == {"KC_DB": "postgres", "JAVA_OPTS_KC_HEAP": "-Xmx768m"}


def test_only_the_canary_and_the_site_are_not_failures():
    lines = [{"name": "canary-abc.egress-lab.invalid", "client": "172.30.253.5"},
             {"name": egresslab.SITE, "client": "172.30.253.6"},
             {"name": "auth." + egresslab.SITE, "client": "172.30.253.6"},
             {"name": "grafana.com", "client": "172.30.253.7", "type": "A"},
             {"error": "unparsable query", "client": "172.30.253.8"}]
    out = egresslab.outside_lookups(lines, "canary-abc.egress-lab.invalid", {"172.30.253.7": "grafana"})
    assert [(e.get("name"), e["service"]) for e in out] == [("grafana.com", "grafana"), (None, "?")]


def test_a_forwarded_service_name_is_recorded_but_does_not_fail_the_run():
    lines = [{"name": "ops-exporter", "client": "172.30.253.6", "type": "A"},
             {"name": "ops-exporter.example.com", "client": "172.30.253.6", "type": "A"}]
    ips, names = {"172.30.253.6": "prometheus"}, frozenset({"ops-exporter", "prometheus"})
    out = egresslab.outside_lookups(lines, "canary", ips, names)
    assert [e["name"] for e in out] == ["ops-exporter.example.com"]
    assert [(e["name"], e["service"]) for e in egresslab.service_name_lookups(lines, ips, names)] == \
        [("ops-exporter", "prometheus")]


def test_the_ai_profile_runs_on_the_cpu_build_of_the_same_tag(tmp_path):
    example = resolved_example()
    gpu = {"resources": {"reservations": {"devices": [{"driver": "nvidia"}]}}}
    example["services"].update({
        "ai": {"image": "ghcr.io/ggml-org/llama.cpp:server-cuda-b10964", "deploy": gpu,
               "command": ["-m", "/models/llm/x.gguf", "-c", "16384", "-np", "2", "-ngl", "99", "--offline"],
               "volumes": [{"type": "bind", "source": "/srv/birdseye/models", "target": "/models",
                            "read_only": True}]},
        "embed": {"image": "ghcr.io/ggml-org/llama.cpp:server-cuda-b10964", "deploy": gpu,
                  "command": ["-m", "/models/embed/x.gguf", "--embedding", "-c", "8192", "-ub", "8192", "-ngl", "99"]},
        "stt-worker": {"image": "fieldvoice/api:lab", "environment": {"FV_STT_PROVIDER": "cuda"},
                       "profiles": ["ai", "ai-mac"]},
        "dcgm": {"image": "nvcr.io/nvidia/k8s/dcgm-exporter"},
    })
    c = egresslab.lab_config(example, tmp_path, BACKUP, "/x", ai=True)
    assert "dcgm" not in c["services"]
    assert not any("profiles" in svc for svc in c["services"].values())
    for name in ("ai", "embed"):
        svc = c["services"][name]
        assert svc["image"] == "ghcr.io/ggml-org/llama.cpp:server-b10964" and "deploy" not in svc
        assert svc["command"][svc["command"].index("-ngl") + 1] == "0"
        assert svc["command"][svc["command"].index("-c") + 1] == "2048"
    assert "--offline" in c["services"]["ai"]["command"]
    assert c["services"]["stt-worker"]["environment"]["FV_STT_PROVIDER"] == "cpu"
    assert c["services"]["ai"]["volumes"][0]["source"] == str(tmp_path / "srv" / "models")


def test_the_real_appliance_compose_file_gets_no_host_paths_or_ports(tmp_path):
    """Resolves deploy/appliance as the bundle ships it, the way the lab does."""
    if not shutil.which("docker"):
        pytest.skip("no docker")
    stage = tmp_path / "compose"
    build.stage_compose(egresslab.REPO, stage)
    backup = str(tmp_path / "backup-disk")
    env = {**lifecycle.new_env(egresslab.SITE, backup, "lab:" + "0" * 64), "BIRDSEYE_VERSION": "lab"}
    (tmp_path / "env").write_text("".join(f"{k}={v}\n" for k, v in env.items()))
    r = subprocess.run(["docker", "compose", "-f", str(stage / "docker-compose.yml"), "--env-file",
                        str(tmp_path / "env"), "config", "--format", "json"], capture_output=True, text=True)
    assert r.returncode == 0, r.stderr
    c = egresslab.lab_config(json.loads(r.stdout), tmp_path, backup, str(tmp_path / "logs"))
    wanted = {"api", "worker", "db", "idp", "caddy", "prometheus", "grafana", "loki", "alloy", "dnslog"}
    assert wanted <= set(c["services"])
    for name, svc in c["services"].items():
        assert "ports" not in svc, name
        for m in svc.get("volumes", []):
            if m["type"] == "bind":
                assert not m["source"].startswith(("/etc/birdseye", "/srv/birdseye", "/var/lib/docker")), (name, m)
                assert not m["source"].startswith(backup), (name, m)


def test_services_can_be_left_out_and_others_stop_waiting_for_them(tmp_path):
    example = resolved_example()
    example["services"]["alloy"]["depends_on"] = {"loki": {"condition": "service_started"}}
    example["services"]["loki"] = {"image": "loki"}
    c = egresslab.lab_config(example, tmp_path, BACKUP, "/x", without=frozenset({"loki"}))
    assert "loki" not in c["services"]
    assert set(c["services"]["alloy"]["depends_on"]) == {"dnslog"}
    with pytest.raises(AssertionError):
        egresslab.lab_config(resolved_example(), tmp_path, BACKUP, "/x", without=frozenset({"nope"}))


def test_the_ai_probe_container_is_on_the_ai_network(tmp_path):
    """The lab asks `ai` and `embed` from AI_PROBE, so it must share their network in the shipped file."""
    if not shutil.which("docker"):
        pytest.skip("no docker")
    stage = tmp_path / "compose"
    build.stage_compose(egresslab.REPO, stage)
    env = {**lifecycle.new_env(egresslab.SITE, str(tmp_path / "b"), "lab:" + "0" * 64), "BIRDSEYE_VERSION": "lab"}
    (tmp_path / "env").write_text("".join(f"{k}={v}\n" for k, v in env.items()))
    r = subprocess.run(["docker", "compose", "-f", str(stage / "docker-compose.yml"), "--env-file",
                        str(tmp_path / "env"), "--profile", "ai", "config", "--format", "json"],
                       capture_output=True, text=True)
    assert r.returncode == 0, r.stderr
    services = json.loads(r.stdout)["services"]
    for name in egresslab.AI_SERVERS:
        assert set(services[name]["networks"]) & set(services[egresslab.AI_PROBE]["networks"]), name


def test_the_ai_direct_probe_fails_when_its_control_does_not_connect():
    """AI_DIRECT's last line is a control: with nothing listening on `embed`, a probe that can't connect anywhere
    must not read as a clean pass."""
    if not shutil.which("bash"):
        pytest.skip("no bash")
    script = egresslab.AI_DIRECT.replace("1.1.1.1 8.8.8.8 140.82.112.3", "127.0.0.1").replace("/tmp/probe.err",
                                                                                                "/dev/null")
    script = script.replace("/dev/tcp/$ip/443", "/dev/tcp/$ip/9").replace("/dev/tcp/embed/8080",
                                                                          "/dev/tcp/127.0.0.1/9")
    lines = subprocess.run(["bash", "-c", script], capture_output=True, text=True, timeout=30).stdout.splitlines()
    assert lines[0].startswith("blocked 127.0.0.1")
    assert lines[-1] == "control embed:8080 failed"
