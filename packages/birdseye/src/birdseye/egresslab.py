"""The egress lab (plan 6.7): run the appliance with outbound traffic blocked and every DNS lookup logged; any
lookup of a name outside the appliance fails the run.

    birdseye-egress-lab [--soak 600] [--api-image fieldvoice/api:dev] [--db-image fieldvoice/db:dev] [--out evals/egress-lab] [--keep]
                        [--ai-gguf SMALL.gguf --ai-stt PARAKEET_DIR]

What it runs is the release bundle's compose directory (`birdseye-release`'s stage_compose, the same files a
utility gets), resolved with `docker compose config` and changed only where the lab needs to:

* the appliance network is `internal: true`: no route out of the box at all;
* every container's resolver is dnslog.py on that network. Docker's embedded DNS answers the Compose service
  names itself and forwards every other name to it, so each line in its log is an outside lookup;
* nothing is published on the host; /etc/birdseye and /srv/birdseye become directories and volumes of the
  lab, with a generated environment (`birdseye install`'s secrets), a self-signed certificate for
  birdseye.lab.test and no licence.

While it runs, the lab uses the appliance: the api through Caddy over HTTPS, the Keycloak realm, a base backup
and the object mirror (both start on their own), the ops exporter's checks, Prometheus targets, Grafana. Two
self-checks keep a pass honest: a canary lookup from the api container must reach the log (so DNS really goes
there), and a direct connection to a public IP address must fail (so traffic really can't leave). After
--soak seconds the log is read: every lookup except the canary and the site's own address fails the run.

With --ai-gguf and --ai-stt the `ai` profile runs too (Rscribe T8.14): llama-server for `ai` and `embed` on the
CPU build of the same llama.cpp tag (the CUDA image needs an NVIDIA GPU), both serving the small GGUF given, and
the stt-worker on the CPU with the Parakeet directory given. The GPU exporter (dcgm) is left out. The lab then
asks each llama-server for a completion or an embedding from the api (on the `ai` network since T7.26, and it stays
up when a small lab host OOM-kills the stt-worker), and tries the direct addresses from the `ai` llama-server's own
container, with bash's /dev/tcp (the image has no Python or curl).

Limits, written into the result: without --ai-gguf the `ai` profile (GPU, llama.cpp) isn't run; with it, the
CUDA image, the production model and dcgm aren't; timers longer than the soak (daily
anchors, Grafana's daily checks if they were on) don't fire; connections to literal IP addresses are blocked,
not logged. The result goes to evals/egress-lab/<date>-<commit>.json.
"""

from __future__ import annotations

import argparse
import json
import platform
import shutil
import subprocess
import sys
import time
import uuid
from datetime import UTC, datetime, timedelta
from pathlib import Path
from typing import Any

from . import build, lifecycle

REPO = Path(__file__).resolve().parents[4]
SITE = "birdseye.lab.test"
SUBNET, DNS_IP = "172.30.253.0/24", "172.30.253.53"
VERSION = "lab"
# Directories under /srv/birdseye the lab provides as host directories (the rest become named volumes).
REALM = "http://idp:8080/auth/realms/fieldvoice/.well-known/openid-configuration"
HOST_DIRS = {"tls", "basemap"}
AI_SERVERS = ("ai", "embed")
# The lab's llama-server settings on a CPU: no GPU layers, small contexts for a 4 GB Docker VM.
AI_ARGS = {"-ngl": "0", "-c": "2048", "-ub": "2048", "-np": "1"}

CANARY = """
import socket, sys
try:
    socket.getaddrinfo(sys.argv[1], 443)
    print("resolved")
except socket.gaierror:
    print("not resolved")
"""

DIRECT = """
import socket
for host, port in (("1.1.1.1", 443), ("8.8.8.8", 53), ("140.82.112.3", 443)):
    try:
        socket.create_connection((host, port), timeout=5).close()
        print("connected", host)
    except OSError as e:
        print("blocked", host, type(e).__name__)
"""

HTTPS = """
import socket, ssl
ctx = ssl.create_default_context()
ctx.check_hostname, ctx.verify_mode = False, ssl.CERT_NONE
with socket.create_connection(("caddy", 443), timeout=10) as raw:
    with ctx.wrap_socket(raw, server_hostname="%s") as s:
        s.sendall(b"GET /healthz HTTP/1.1\\r\\nHost: %s\\r\\nConnection: close\\r\\n\\r\\n")
        print(s.recv(200).split(b"\\r\\n")[0].decode())
""" % (SITE, SITE)

URL = """
import sys, urllib.request
print(urllib.request.urlopen(sys.argv[1], timeout=10).status)
"""

# The container the AI servers are asked from: the api is on the `ai` network (T7.26) and is the appliance's
# own client of `ai` and `embed`.
AI_PROBE = "api"

# From AI_PROBE: one completion from `ai`, one embedding from `embed`.
AI_ASK = """
import json, urllib.request
def post(url, body):
    req = urllib.request.Request(url, json.dumps(body).encode(), {"Content-Type": "application/json"})
    return json.load(urllib.request.urlopen(req, timeout=120))
done = post("http://ai:8080/v1/chat/completions",
            {"messages": [{"role": "user", "content": "Say OK."}], "max_tokens": 4})
vec = post("http://embed:8080/v1/embeddings", {"input": "downed line on County Road 12"})
print(json.dumps({"completion_tokens": done["usage"]["completion_tokens"],
                  "embedding_dims": len(vec["data"][0]["embedding"])}))
"""


# From the `ai` llama-server's container (bash, no Python): each direct address must fail, and `embed` on the same
# network must connect, so a broken probe can't pass as "blocked".
AI_DIRECT = """
for ip in 1.1.1.1 8.8.8.8 140.82.112.3; do
  if (exec 3<>/dev/tcp/$ip/443) 2>/tmp/probe.err; then echo "open $ip"
  else echo "blocked $ip $(tr -d '\\n' </tmp/probe.err | sed 's/.*: //')"; fi
done
if (exec 3<>/dev/tcp/embed/8080) 2>/dev/null; then echo "control embed:8080 connected"
else echo "control embed:8080 failed"; fi
"""


def run(*args: str, timeout: float = 600, check: bool = True, input: str | None = None) -> str:
    r = subprocess.run(args, capture_output=True, text=True, timeout=timeout, input=input)
    if check and r.returncode:
        raise RuntimeError(f"{' '.join(args[:6])}…: {r.stderr.strip()[-800:] or r.stdout.strip()[-800:]}")
    return r.stdout


# ---- the lab's compose file ----

def self_signed(tls: Path) -> None:
    from cryptography import x509
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import ec
    from cryptography.x509.oid import NameOID

    key = ec.generate_private_key(ec.SECP256R1())
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, SITE)])
    now = datetime.now(UTC)
    cert = (x509.CertificateBuilder().subject_name(name).issuer_name(name).public_key(key.public_key())
            .serial_number(x509.random_serial_number()).not_valid_before(now - timedelta(hours=1))
            .not_valid_after(now + timedelta(days=30))
            .add_extension(x509.SubjectAlternativeName([x509.DNSName(SITE)]), critical=False)
            .sign(key, hashes.SHA256()))
    tls.mkdir(parents=True, exist_ok=True)
    (tls / "cert.pem").write_bytes(cert.public_bytes(serialization.Encoding.PEM))
    (tls / "key.pem").write_bytes(key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                                                    serialization.NoEncryption()))
    (tls / "key.pem").chmod(0o644)       # Caddy reads it as another uid in the lab; a throwaway key


def cpu_image(image: str) -> str:
    """llama.cpp's CPU build of the same release: server-cuda-bNNNN -> server-bNNNN."""
    assert ":server-cuda-" in image, image
    return image.replace(":server-cuda-", ":server-")


def ai_on_cpu(c: dict[str, Any]) -> None:
    """The `ai` profile changed to run on a lab host with no GPU: the llama-servers on the CPU build of the same
    tag with AI_ARGS, the stt-worker on the CPU, and no GPU exporter."""
    c["services"].pop("dcgm", None)
    for svc in c["services"].values():
        svc.pop("profiles", None)      # the lab file is run without --profile: every service in it starts
    for name in AI_SERVERS:
        svc = c["services"][name]
        svc["image"] = cpu_image(svc["image"])
        svc.pop("deploy", None)
        cmd = list(svc["command"])
        for flag, value in AI_ARGS.items():
            if flag in cmd:
                cmd[cmd.index(flag) + 1] = value
        svc["command"] = cmd
    env = c["services"]["stt-worker"].setdefault("environment", {})
    env.update({"FV_STT_PROVIDER": "cpu", "FV_STT_THREADS": "2"})


def lab_config(resolved: dict[str, Any], lab: Path, backup_dir: str, docker_logs: str,
               kc_heap: str | None = None, ai: bool = False, without: frozenset[str] = frozenset()) -> dict[str, Any]:
    """The appliance's resolved compose config, changed for the lab (see the module docstring). kc_heap caps
    Keycloak's heap on a small lab host: by default it takes 70% of the host's memory, and a JVM killed during
    its first schema migration leaves a database it can't start on. ai: the config was resolved with the `ai`
    profile, which runs on the CPU (ai_on_cpu) with the models from the lab's srv/models. without: services
    left out (to fit a small lab host), and taken out of the others' depends_on."""
    c = {k: v for k, v in resolved.items() if not k.startswith("x-") and k != "name"}
    unknown = without - set(c["services"])
    assert not unknown, f"no such services: {sorted(unknown)}"
    for name in without:
        del c["services"][name]
    for svc in c["services"].values():
        deps = svc.get("depends_on")
        if isinstance(deps, dict):
            svc["depends_on"] = {d: v for d, v in deps.items() if d not in without}
        elif isinstance(deps, list):
            svc["depends_on"] = [d for d in deps if d not in without]
    if kc_heap:
        c["services"]["idp"].setdefault("environment", {})["JAVA_OPTS_KC_HEAP"] = kc_heap
    if ai:
        ai_on_cpu(c)
    host_dirs = HOST_DIRS | ({"models"} if ai else set())
    volumes = dict(c.get("volumes") or {})
    for name, svc in c["services"].items():
        svc.pop("ports", None)
        svc["dns"] = [DNS_IP]
        mounts = []
        for m in svc.get("volumes") or []:
            m = dict(m)
            src = m.get("source", "")
            if m["type"] == "bind" and src == "/etc/birdseye":
                m["source"] = str(lab / "etc")
            elif m["type"] == "bind" and src.startswith("/srv/birdseye/"):
                sub = src.split("/", 4)[3]
                if sub in host_dirs:
                    m["source"] = str(lab / "srv" / sub)
                else:
                    m = {"type": "volume", "source": f"srv-{sub}", "target": m["target"],
                         **({"read_only": True} if m.get("read_only") else {})}
                    volumes[f"srv-{sub}"] = {}
            elif m["type"] == "bind" and (src == backup_dir or src.startswith(backup_dir + "/")):
                # The backup disk: one volume; objects-backup's /backup/objects is the same subdirectory in it.
                rest = src[len(backup_dir):]
                m = {"type": "volume", "source": "backup", "target": m["target"][:len(m["target"]) - len(rest)]
                     if rest and m["target"].endswith(rest) else m["target"],
                     **({"read_only": True} if m.get("read_only") else {})}
                volumes["backup"] = {}
            elif m["type"] == "bind" and src == "/var/lib/docker/containers":
                m["source"] = docker_logs
            mounts.append(m)
        if mounts:
            svc["volumes"] = mounts
        nets = svc.get("networks") or {"default": None}
        svc["networks"] = nets
    c["volumes"] = volumes
    c["networks"] = {**c.get("networks", {}),
                     "default": {"internal": True, "ipam": {"config": [{"subnet": SUBNET}]}}}
    c["services"]["dnslog"] = {
        "image": c["services"]["api"]["image"], "user": "0",
        "entrypoint": ["python", "/lab/dnslog.py", "/lab/out/dns.jsonl"],
        "volumes": [{"type": "bind", "source": str(Path(__file__).with_name("dnslog.py")),
                     "target": "/lab/dnslog.py", "read_only": True},
                    {"type": "bind", "source": str(lab / "out"), "target": "/lab/out"}],
        "networks": {"default": {"ipv4_address": DNS_IP}},
    }
    for name, svc in c["services"].items():
        if name != "dnslog":
            svc.setdefault("depends_on", {})
            if isinstance(svc["depends_on"], list):
                svc["depends_on"] = {d: {"condition": "service_started"} for d in svc["depends_on"]}
            svc["depends_on"]["dnslog"] = {"condition": "service_started", "required": True}
    return c


def outside_lookups(lines: list[dict[str, Any]], canary: str, ips: dict[str, str],
                    services: frozenset[str] = frozenset()) -> list[dict[str, Any]]:
    """The log lines that fail the run: every lookup except the canary, the site's own address and the
    appliance's own service names (service_name_lookups)."""
    out = []
    for e in lines:
        name = e.get("name", "")
        if name == canary or name == SITE or name.endswith("." + SITE) or name in services:
            continue
        out.append({**e, "service": ips.get(e.get("client", ""), "?")})
    return out


def service_name_lookups(lines: list[dict[str, Any]], ips: dict[str, str],
                         services: frozenset[str]) -> list[dict[str, Any]]:
    """Lookups of one of the appliance's own service names that reached the logger. Docker answers a service
    name itself only while that container exists; before it starts, or while it restarts, Docker forwards the
    bare name to the host's resolver. No data goes with it, but the site's DNS server sees the name. Recorded,
    not failed."""
    return [{**e, "service": ips.get(e.get("client", ""), "?")} for e in lines if e.get("name") in services]


# ---- the run ----

class Lab:
    def __init__(self, work: Path, project: str, api_image: str, kc_heap: str | None = None,
                 db_image: str = "fieldvoice/db:dev", ai_gguf: Path | None = None, ai_stt: Path | None = None,
                 without: frozenset[str] = frozenset(), ai_embed_gguf: Path | None = None):
        self.work, self.project, self.api_image, self.kc_heap = work, project, api_image, kc_heap
        self.db_image = db_image
        self.ai_gguf, self.ai_stt = ai_gguf, ai_stt
        self.ai = ai_gguf is not None
        self.ai_embed_gguf = ai_embed_gguf or ai_gguf
        self.without = without
        self.file = work / "lab.json"

    def compose(self, *args: str, timeout: float = 600, check: bool = True) -> str:
        return run("docker", "compose", "-p", self.project, "-f", str(self.file), *args, timeout=timeout,
                   check=check)

    def py(self, service: str, script: str, *args: str, timeout: float = 120) -> str:
        return self.compose("exec", "-T", service, "python", "-c", script, *args, timeout=timeout).strip()

    def prepare(self) -> None:
        stage = self.work / "compose"
        build.stage_compose(REPO, stage)
        backup_dir = str(self.work / "backup-disk")
        env = {**lifecycle.new_env(SITE, backup_dir, "lab.birdseye:" + "0" * 64), "BIRDSEYE_VERSION": VERSION}
        if self.ai:
            env.update(self.link_models())
        (self.work / "birdseye.env").write_text("".join(f"{k}={v}\n" for k, v in env.items()))
        for d in ("etc/keys", "srv/basemap", "out", "docker-logs"):
            (self.work / d).mkdir(parents=True, exist_ok=True)
        (self.work / "out").chmod(0o777)
        self_signed(self.work / "srv" / "tls")
        run("docker", "tag", self.api_image, f"fieldvoice/api:{VERSION}")
        run("docker", "tag", self.db_image, f"fieldvoice/db:{VERSION}")
        profile = ["--profile", "ai"] if self.ai else []
        resolved = json.loads(run("docker", "compose", "-p", self.project, "-f", str(stage / "docker-compose.yml"),
                                  "--env-file", str(self.work / "birdseye.env"), *profile, "config", "--format",
                                  "json"))
        logs = "/var/lib/docker/containers" if platform.system() == "Linux" else str(self.work / "docker-logs")
        self.file.write_text(json.dumps(lab_config(resolved, self.work, backup_dir, logs, self.kc_heap, self.ai,
                                                   self.without),
                                        indent=1))

    def link_models(self) -> dict[str, str]:
        """Hard links (no copy) of the small GGUFs (chat, and embedding, which defaults to the same file) and of
        the Parakeet directory into the lab's srv/models; returns the env that points the services at them."""
        assert self.ai_gguf and self.ai_stt and self.ai_embed_gguf
        models = self.work / "srv" / "models"
        for sub, gguf in (("llm", self.ai_gguf), ("embed", self.ai_embed_gguf)):
            (models / sub).mkdir(parents=True, exist_ok=True)
            link_or_copy(gguf, models / sub / gguf.name)
        stt = models / "stt" / self.ai_stt.name
        stt.mkdir(parents=True)
        for f in self.ai_stt.iterdir():
            if f.is_file():
                link_or_copy(f, stt / f.name)
        return {"FV_LLM_GGUF": self.ai_gguf.name, "FV_EMBED_GGUF": self.ai_embed_gguf.name, "FV_LLM_MMPROJ": "",
                "FV_STT_MODEL": self.ai_stt.name, "FV_GPU_METRICS": "false"}

    def wait_healthy(self, service: str, timeout: float) -> float:
        t0 = time.monotonic()
        while time.monotonic() - t0 < timeout:
            ids = self.compose("ps", "-q", service, check=False).split()
            if ids:
                state = run("docker", "inspect", "--format", "{{.State.Health.Status}}", ids[0], check=False).strip()
                if state == "healthy":
                    return time.monotonic() - t0
            time.sleep(5)
        raise RuntimeError(f"{service} not healthy after {timeout:.0f} s:\n" + self.compose("ps", check=False))

    def wait_realm(self, timeout: float) -> float:
        """Keycloak has no healthcheck; it is ready when the realm answers."""
        t0 = time.monotonic()
        while time.monotonic() - t0 < timeout:
            try:
                if self.py("api", URL, REALM, timeout=30) == "200":
                    return time.monotonic() - t0
            except RuntimeError:
                pass
            time.sleep(5)
        raise RuntimeError(f"Keycloak's realm not up after {timeout:.0f} s:\n" + self.compose("ps", check=False))

    def ips(self) -> dict[str, str]:
        out = run("docker", "network", "inspect", f"{self.project}_default", check=False)
        if not out.strip().startswith("["):
            return {}
        net = json.loads(out)[0]
        return {c["IPv4Address"].split("/")[0]: c["Name"].removeprefix(self.project + "-").rsplit("-", 1)[0]
                for c in net["Containers"].values()}

    def services(self) -> dict[str, str]:
        out = {}
        for line in self.compose("ps", "-a", "--format", "json", check=False).splitlines():
            if line.strip():
                for r in (json.loads(line) if line.lstrip().startswith("[") else [json.loads(line)]):
                    out[r["Service"]] = r.get("Status", r.get("State", ""))
        return out

    def restarts(self) -> dict[str, dict[str, Any]]:
        """Containers Docker restarted during the run, with whether the last exit was an OOM kill (a small lab
        host; the services have no memory limits, so the VM's OOM killer picks one)."""
        ids = self.compose("ps", "-a", "-q", check=False).split()
        out: dict[str, dict[str, Any]] = {}
        if not ids:
            return out
        fmt = '{{index .Config.Labels "com.docker.compose.service"}}\t{{.RestartCount}}\t{{.State.OOMKilled}}'
        for line in run("docker", "inspect", "--format", fmt, *ids, check=False).splitlines():
            service, count, oom = line.split("\t")
            if int(count):
                out[service] = {"restarts": int(count), "oom_killed": oom == "true"}
        return out

    def exercise(self, canary: str) -> dict[str, Any]:
        checks: dict[str, Any] = {}

        def check(name: str, fn) -> None:
            try:
                checks[name] = {"ok": True, **fn()}
            except Exception as e:  # noqa: BLE001 - recorded, fails the run
                checks[name] = {"ok": False, "error": str(e)[-600:]}

        def https():
            line = self.py("api", HTTPS)
            assert line.startswith("HTTP/1.1 200"), line
            return {"status": line}

        def realm():
            status = self.py("api", URL, REALM)
            assert status == "200", status
            return {"status": status}

        def exporter():
            text = self.compose("exec", "-T", "ops-exporter", "python", "-c",
                                "import urllib.request;print(urllib.request.urlopen('http://localhost:9188/metrics')"
                                ".read().decode())")
            values = {ln.rsplit(" ", 1)[0]: float(ln.rsplit(" ", 1)[1]) for ln in text.splitlines()
                      if ln and not ln.startswith("#")}
            errors = {k: v for k, v in values.items() if k.startswith("fv_ops_scrape_error") and v}
            assert not errors, errors
            assert values["fv_backup_base_age_seconds"] < 3600, values["fv_backup_base_age_seconds"]
            assert values["fv_api_healthy"] == 1
            return {"base_backup_age_s": round(values["fv_backup_base_age_seconds"]),
                    "objects_mirror_age_s": round(values["fv_backup_objects_age_seconds"]),
                    "cert_expiry_days": round(values["fv_tls_cert_expiry_seconds"] / 86400, 1)}

        def targets():
            data = json.loads(self.compose("exec", "-T", "prometheus", "wget", "-qO-",
                                           "http://localhost:9090/api/v1/targets"))
            up = {t["labels"]["job"] + "/" + t["labels"]["instance"]: t["health"]
                  for t in data["data"]["activeTargets"]}
            want = {"ops/ops-exporter:9188", "api/otel:8889", "monitoring/localhost:9090",
                    "monitoring/alertmanager:9093", "monitoring/loki:3100"}
            assert all(up.get(t) == "up" for t in want), up
            return {"targets": up}

        def grafana():
            body = json.loads(self.compose("exec", "-T", "grafana", "wget", "-qO-", "http://localhost:3000/api/health"))
            assert body.get("database") == "ok", body
            return {"version": body.get("version")}

        def canary_check():
            return {"answer": self.py("api", CANARY, canary)}

        def blocked():
            lines = self.py("api", DIRECT, timeout=60).splitlines()
            assert lines and all(ln.startswith("blocked") for ln in lines), lines
            return {"attempts": lines}

        def ai_servers():
            return json.loads(self.py(AI_PROBE, AI_ASK, timeout=300))

        def ai_blocked():
            lines = self.compose("exec", "-T", "ai", "bash", "-c", AI_DIRECT, timeout=60).strip().splitlines()
            attempts, control = lines[:-1], lines[-1:]
            assert attempts and all(ln.startswith("blocked") for ln in attempts), lines
            assert control == ["control embed:8080 connected"], lines
            return {"from": "ai", "attempts": attempts, "control": control[0]}

        checks_to_run = [("https_via_caddy", https), ("keycloak_realm", realm), ("ops_exporter", exporter),
                         ("prometheus_targets", targets), ("grafana", grafana), ("canary_lookup", canary_check),
                         ("direct_ip_blocked", blocked)]
        if self.ai:
            checks_to_run += [("ai_servers", ai_servers), ("ai_direct_ip_blocked", ai_blocked)]
        needs = {"prometheus_targets": "prometheus", "grafana": "grafana", "ops_exporter": "ops-exporter"}
        for name, fn in checks_to_run:
            if needs.get(name) in self.without:
                checks[name] = {"ok": True, "skipped": f"{needs[name]} left out (--without)"}
                continue
            check(name, fn)
        return checks

    def down(self) -> None:
        self.compose("down", "-v", "--remove-orphans", "--timeout", "20", check=False, timeout=900)


def link_or_copy(src: Path, dst: Path) -> None:
    try:
        dst.hardlink_to(src)
    except OSError:                  # another filesystem
        shutil.copy2(src, dst)


def wait_ai(lab: "Lab", timeout: float) -> float:
    """Both llama-servers answer /health with 200 once their model is loaded."""
    t0 = time.monotonic()
    while time.monotonic() - t0 < timeout:
        try:
            if all(lab.py(AI_PROBE, URL, f"http://{s}:8080/health", timeout=30) == "200" for s in AI_SERVERS):
                return time.monotonic() - t0
        except RuntimeError:
            pass
        time.sleep(5)
    raise RuntimeError(f"llama-server not ready after {timeout:.0f} s:\n" + lab.compose("ps", check=False))


def git_commit() -> str:
    r = subprocess.run(["git", "-C", str(REPO), "rev-parse", "--short", "HEAD"], capture_output=True, text=True)
    dirty = subprocess.run(["git", "-C", str(REPO), "status", "--porcelain", "--untracked-files=no"],
                           capture_output=True, text=True).stdout.strip()
    return r.stdout.strip() + ("-dirty" if dirty else "")


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(prog="birdseye-egress-lab", description=__doc__.split("\n\n")[0])
    ap.add_argument("--soak", type=int, default=600, help="seconds to let the appliance run after the checks")
    ap.add_argument("--api-image", default="fieldvoice/api:dev")
    ap.add_argument("--db-image", default="fieldvoice/db:dev", help="PostGIS plus pgvector (deploy/db.Dockerfile)")
    ap.add_argument("--out", type=Path, default=REPO / "evals" / "egress-lab")
    ap.add_argument("--work", type=Path, default=Path.home() / ".cache" / "birdseye-egress-lab",
                    help="where the lab's files go (Docker Desktop shares the home directory)")
    ap.add_argument("--start-timeout", type=int, default=1200)
    ap.add_argument("--keep", action="store_true", help="leave the containers and files for a look")
    ap.add_argument("--kc-heap", default="-Xms128m -Xmx384m",
                    help="Keycloak heap options for a small lab host; '' keeps Keycloak's default (70%% of memory)")
    ap.add_argument("--ai-gguf", type=Path, help="run the ai profile on the CPU, serving this small GGUF from "
                                                    "both llama-servers (e.g. Qwen3-Embedding-0.6B-Q8_0.gguf)")
    ap.add_argument("--ai-embed-gguf", type=Path, help="a smaller GGUF for `embed` only (default: --ai-gguf)")
    ap.add_argument("--ai-stt", type=Path, help="the Parakeet model directory for the stt-worker (with --ai-gguf)")
    ap.add_argument("--without", default="", help="comma-separated services to leave out on a small lab host, "
                                                  "e.g. grafana,loki,alloy,prometheus,alertmanager; recorded")
    a = ap.parse_args(argv)
    without = frozenset(x for x in a.without.split(",") if x)
    if bool(a.ai_gguf) != bool(a.ai_stt):
        ap.error("--ai-gguf and --ai-stt go together")

    lab_id = uuid.uuid4().hex[:6]
    work = a.work / lab_id
    work.mkdir(parents=True)
    lab = Lab(work, f"birdseye-egress-{lab_id}", a.api_image, a.kc_heap or None, a.db_image, a.ai_gguf, a.ai_stt, without,
              a.ai_embed_gguf)
    canary = f"canary-{lab_id}.egress-lab.invalid"
    started = datetime.now(UTC)
    result: dict[str, Any] = {"lab": lab_id, "started_at": started.isoformat(timespec="seconds"),
                              "commit": git_commit(), "host": f"{platform.system()} {platform.machine()}",
                              "api_image": run("docker", "image", "inspect", "--format", "{{.Id}}",
                                               a.api_image).strip(),
                              "soak_s": a.soak, "site": SITE, "keycloak_heap": a.kc_heap or "default",
                              "without": sorted(without)}
    if lab.ai:
        result["ai"] = {"llama_image": None, "gguf": a.ai_gguf.name, "embed_gguf": lab.ai_embed_gguf.name,
                        "stt_model": a.ai_stt.name}
    try:
        lab.prepare()
        print(f"lab {lab_id}: starting the appliance on an internal network", flush=True)
        lab.compose("up", "-d", timeout=a.start_timeout)
        result["api_healthy_after_s"] = round(lab.wait_healthy("api", a.start_timeout), 1)
        result["keycloak_ready_after_s"] = round(lab.wait_realm(a.start_timeout), 1)
        if lab.ai:
            result["ai"]["llama_image"] = json.loads(lab.file.read_text())["services"]["ai"]["image"]
            result["ai"]["ready_after_s"] = round(wait_ai(lab, a.start_timeout), 1)
        time.sleep(60)                                     # first base backup, object mirror, first scrapes
        result["checks"] = lab.exercise(canary)
        print(f"lab {lab_id}: checks {json.dumps({k: v['ok'] for k, v in result['checks'].items()})}; "
              f"soaking {a.soak} s", flush=True)
        time.sleep(a.soak)
    except Exception as e:  # noqa: BLE001 - the result records why
        result["error"] = str(e)[-2000:]
    finally:
        # Lookups made before a failure still count.
        result["services"] = lab.services() if lab.file.exists() else {}
        result["restarted"] = lab.restarts() if lab.file.exists() else {}
        log = work / "out" / "dns.jsonl"
        lines = [json.loads(ln) for ln in log.read_text().splitlines()] if log.exists() else []
        ips = lab.ips() if lab.file.exists() else {}
        result["dns_queries"] = len(lines)
        result["canary_logged"] = any(e.get("name") == canary for e in lines)
        result["site_lookups"] = sum(1 for e in lines if e.get("name", "").endswith(SITE))
        names = (frozenset(json.loads(lab.file.read_text())["services"]) | without if lab.file.exists()
                 else frozenset())     # a left-out service's name is still the appliance's own
        result["outside_lookups"] = outside_lookups(lines, canary, ips, names)
        result["service_name_lookups"] = service_name_lookups(lines, ips, names)
        if not a.keep:
            lab.down()
            shutil.rmtree(work, ignore_errors=True)
    checks_ok = all(c["ok"] for c in result.get("checks", {}).values()) and bool(result.get("checks"))
    result["pass"] = (checks_ok and result.get("canary_logged", False) and not result.get("outside_lookups")
                      and "error" not in result)
    result["finished_at"] = datetime.now(UTC).isoformat(timespec="seconds")
    result["limits"] = [("the ai profile ran on the CPU: llama.cpp's CPU build of the same tag with a small GGUF, "
                         "not the CUDA image or the production model; dcgm was not run") if lab.ai
                        else "the ai profile (GPU, llama.cpp, dcgm) was not run",
                        f"timers longer than the {a.soak} s soak did not fire",
                        "connections to literal IP addresses are blocked by the internal network, not logged",
                        "synthetic environment: generated secrets, self-signed certificate, no licence, no users"]
    for service, r in sorted(result.get("restarted", {}).items()):
        result["limits"].append(f"{service} was restarted {r['restarts']} times"
                                + (" (OOM-killed on the lab host)" if r["oom_killed"] else "")
                                + "; its lookups while starting are in the log, its work after start-up is not")
    if without:
        result["limits"].append(f"left out to fit the lab host: {', '.join(sorted(without))}")
    a.out.mkdir(parents=True, exist_ok=True)
    path = a.out / f"{started:%Y-%m-%d}-{lab_id}.json"
    path.write_text(json.dumps(result, indent=2) + "\n")
    print(f"{'PASS' if result['pass'] else 'FAIL'}: {len(result.get('outside_lookups', []))} outside lookups, "
          f"canary logged {result.get('canary_logged')}; {path}")
    if "error" in result:
        print(result["error"][-800:])
    return 0 if result["pass"] else 1


if __name__ == "__main__":
    sys.exit(main())
