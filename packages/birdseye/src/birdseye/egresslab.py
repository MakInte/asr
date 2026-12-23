"""The egress lab (plan 6.7): run the appliance with outbound traffic blocked and every DNS lookup logged; any
lookup of a name outside the appliance fails the run.

    birdseye-egress-lab [--soak 600] [--api-image fieldvoice/api:dev] [--db-image fieldvoice/db:dev] [--out evals/egress-lab] [--keep]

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

Limits, written into the result: the `ai` profile (GPU, llama.cpp) isn't run; timers longer than the soak (daily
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


def lab_config(resolved: dict[str, Any], lab: Path, backup_dir: str, docker_logs: str,
               kc_heap: str | None = None) -> dict[str, Any]:
    """The appliance's resolved compose config, changed for the lab (see the module docstring). kc_heap caps
    Keycloak's heap on a small lab host: by default it takes 70% of the host's memory, and a JVM killed during
    its first schema migration leaves a database it can't start on."""
    c = {k: v for k, v in resolved.items() if not k.startswith("x-") and k != "name"}
    if kc_heap:
        c["services"]["idp"].setdefault("environment", {})["JAVA_OPTS_KC_HEAP"] = kc_heap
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
                if sub in HOST_DIRS:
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


def outside_lookups(lines: list[dict[str, Any]], canary: str, ips: dict[str, str]) -> list[dict[str, Any]]:
    """The log lines that fail the run: every lookup except the canary and the site's own address."""
    out = []
    for e in lines:
        name = e.get("name", "")
        if name == canary or name == SITE or name.endswith("." + SITE):
            continue
        out.append({**e, "service": ips.get(e.get("client", ""), "?")})
    return out


# ---- the run ----

class Lab:
    def __init__(self, work: Path, project: str, api_image: str, kc_heap: str | None = None,
                 db_image: str = "fieldvoice/db:dev"):
        self.work, self.project, self.api_image, self.kc_heap = work, project, api_image, kc_heap
        self.db_image = db_image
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
        (self.work / "birdseye.env").write_text("".join(f"{k}={v}\n" for k, v in env.items()))
        for d in ("etc/keys", "srv/basemap", "out", "docker-logs"):
            (self.work / d).mkdir(parents=True, exist_ok=True)
        (self.work / "out").chmod(0o777)
        self_signed(self.work / "srv" / "tls")
        run("docker", "tag", self.api_image, f"fieldvoice/api:{VERSION}")
        run("docker", "tag", self.db_image, f"fieldvoice/db:{VERSION}")
        resolved = json.loads(run("docker", "compose", "-p", self.project, "-f", str(stage / "docker-compose.yml"),
                                  "--env-file", str(self.work / "birdseye.env"), "config", "--format", "json"))
        logs = "/var/lib/docker/containers" if platform.system() == "Linux" else str(self.work / "docker-logs")
        self.file.write_text(json.dumps(lab_config(resolved, self.work, backup_dir, logs, self.kc_heap), indent=1))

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

        for name, fn in (("https_via_caddy", https), ("keycloak_realm", realm), ("ops_exporter", exporter),
                         ("prometheus_targets", targets), ("grafana", grafana), ("canary_lookup", canary_check),
                         ("direct_ip_blocked", blocked)):
            check(name, fn)
        return checks

    def down(self) -> None:
        self.compose("down", "-v", "--remove-orphans", "--timeout", "20", check=False, timeout=900)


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
    a = ap.parse_args(argv)

    lab_id = uuid.uuid4().hex[:6]
    work = a.work / lab_id
    work.mkdir(parents=True)
    lab = Lab(work, f"birdseye-egress-{lab_id}", a.api_image, a.kc_heap or None, a.db_image)
    canary = f"canary-{lab_id}.egress-lab.invalid"
    started = datetime.now(UTC)
    result: dict[str, Any] = {"lab": lab_id, "started_at": started.isoformat(timespec="seconds"),
                              "commit": git_commit(), "host": f"{platform.system()} {platform.machine()}",
                              "api_image": run("docker", "image", "inspect", "--format", "{{.Id}}",
                                               a.api_image).strip(),
                              "soak_s": a.soak, "site": SITE, "keycloak_heap": a.kc_heap or "default"}
    try:
        lab.prepare()
        print(f"lab {lab_id}: starting the appliance on an internal network", flush=True)
        lab.compose("up", "-d", timeout=a.start_timeout)
        result["api_healthy_after_s"] = round(lab.wait_healthy("api", a.start_timeout), 1)
        result["keycloak_ready_after_s"] = round(lab.wait_realm(a.start_timeout), 1)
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
        log = work / "out" / "dns.jsonl"
        lines = [json.loads(ln) for ln in log.read_text().splitlines()] if log.exists() else []
        ips = lab.ips() if lab.file.exists() else {}
        result["dns_queries"] = len(lines)
        result["canary_logged"] = any(e.get("name") == canary for e in lines)
        result["site_lookups"] = sum(1 for e in lines if e.get("name", "").endswith(SITE))
        result["outside_lookups"] = outside_lookups(lines, canary, ips)
        if not a.keep:
            lab.down()
            shutil.rmtree(work, ignore_errors=True)
    checks_ok = all(c["ok"] for c in result.get("checks", {}).values()) and bool(result.get("checks"))
    result["pass"] = (checks_ok and result.get("canary_logged", False) and not result.get("outside_lookups")
                      and "error" not in result)
    result["finished_at"] = datetime.now(UTC).isoformat(timespec="seconds")
    result["limits"] = ["the ai profile (GPU, llama.cpp, dcgm) was not run",
                        f"timers longer than the {a.soak} s soak did not fire",
                        "connections to literal IP addresses are blocked by the internal network, not logged",
                        "synthetic environment: generated secrets, self-signed certificate, no licence, no users"]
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
