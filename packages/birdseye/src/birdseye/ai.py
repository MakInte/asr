"""The extraction model on a Mac (Rscribe T7.3): `birdseye ai install` and its preflight checks.

Docker on macOS has no GPU, so on a Mac the model doesn't run in the `ai` container. Homebrew's llama.cpp
`llama-server` runs natively under launchd instead (Metal), and the appliance runs with the `ai-mac` Compose
profile: the speech and extraction worker without the `ai` container.

  birdseye ai install [--model GGUF] [--port N] [--server PATH]

* writes /Library/LaunchDaemons/com.birdseye.llama-server.plist: llama-server on the GGUF file, `--offline`,
  no web UI, listening on 127.0.0.1 only. Containers reach it as host.docker.internal (Docker Desktop forwards
  that to the Mac's loopback); nothing on the network can, and Caddy has no route to it;
* checks the GGUF file against the models artefact's signed manifest first, when one is there;
* (re)loads it with launchctl and sets COMPOSE_PROFILES=ai-mac, FV_PIPELINE, FV_LLM_URL and FV_LLM_MODEL in
  birdseye.env, then restarts the running release so the worker picks them up.

The models artefact (`birdseye-release models`) is unpacked into /srv/birdseye, which puts its manifest.json
and manifest.json.sig there and the weights under /srv/birdseye/models (its file names are `models/llm/…`):

    tar -xf birdseye-models-VERSION.tar -C /srv/birdseye --strip-components=1

`checks(layout)` is what `birdseye preflight` adds when the plist is there: the server answers /health, and
the file it serves still matches the signed manifest.
"""

from __future__ import annotations

import json
import plistlib
import platform
import shutil
import subprocess
import urllib.error
import urllib.request
from collections.abc import Callable
from pathlib import Path

from . import manifest, sig
from .host import Layout, OpError, read_env

LABEL = "com.birdseye.llama-server"
DEFAULT_PORT = 18091
DEFAULT_GGUF = "llm/Qwen3-VL-30B-A3B-Instruct-Q4_K_M/Qwen3VL-30B-A3B-Instruct-Q4_K_M.gguf"   # under /srv/birdseye/models
DEFAULT_ALIAS = "qwen3-vl-30b-a3b-q4_k_m"
HOMEBREW = (Path("/opt/homebrew/bin/llama-server"), Path("/usr/local/bin/llama-server"))


def plist_path(layout: Layout) -> Path:
    return layout.root / "Library" / "LaunchDaemons" / f"{LABEL}.plist"


def log_dir(layout: Layout) -> Path:
    return layout.root / "Library" / "Logs" / "birdseye"


def server_args(server: Path, gguf: Path, alias: str, port: int) -> list[str]:
    """The same flags as the `ai` container (deploy/appliance/docker-compose.yml), on loopback."""
    return [str(server), "-m", str(gguf), "--alias", alias, "--jinja", "-c", "16384", "-np", "2", "-ngl", "99",
            "--host", "127.0.0.1", "--port", str(port), "--no-webui", "--offline"]


def plist(layout: Layout, server: Path, gguf: Path, alias: str, port: int) -> bytes:
    logs = log_dir(layout)
    return plistlib.dumps({
        "Label": LABEL,
        "ProgramArguments": server_args(server, gguf, alias, port),
        "RunAtLoad": True,
        "KeepAlive": True,
        "EnvironmentVariables": {"DO_NOT_TRACK": "1", "HF_HUB_OFFLINE": "1"},
        "StandardOutPath": str(logs / "llama-server.log"),
        "StandardErrorPath": str(logs / "llama-server.log"),
    })


def find_server(given: Path | None = None) -> Path:
    if given is not None:
        if not given.is_file():
            raise OpError(f"no llama-server at {given}")
        return given
    for p in (*HOMEBREW, Path(shutil.which("llama-server") or "/nonexistent")):
        if p.is_file():
            return p
    raise OpError("llama-server isn't installed: `brew install llama.cpp`, then run this again")


def manifest_check(layout: Layout, gguf: Path) -> tuple[str, str]:
    """(level, detail): the GGUF file against the models artefact's signed manifest."""
    models = layout.srv / "models"
    raw_p, sig_p = layout.srv / "manifest.json", layout.srv / "manifest.json.sig"
    if not raw_p.is_file() or not sig_p.is_file():
        return "warn", f"no signed models manifest in {layout.srv}: {gguf.name} can't be checked"
    try:
        from .lifecycle import trusted_keys

        raw = raw_p.read_bytes()
        sig.verify_blob(trusted_keys(layout), raw, sig_p.read_text())
    except (sig.BadSignature, OpError) as e:
        return "fail", f"{raw_p}: {e}"
    m = json.loads(raw)
    if m.get("kind") != "models":
        return "fail", f"{raw_p} is not a models artefact's manifest"
    try:
        name = "models/" + gguf.resolve().relative_to(models.resolve()).as_posix()
    except ValueError:
        return "fail", f"{gguf} is not under {models}: only files from the models artefact are served"
    want = m["files"].get(name)
    if want is None:
        return "fail", f"{name} is not in the models manifest"
    if gguf.stat().st_size != want["bytes"] or manifest.sha256_file(gguf) != want["sha256"]:
        return "fail", f"{name} doesn't match the models manifest (altered or a different file)"
    return "ok", f"{name} matches the models manifest ({m['version']})"


def set_env(layout: Layout, values: dict[str, str]) -> None:
    """Sets keys in birdseye.env in place, keeping every other line (and its secrets) as it is."""
    path = layout.env_file
    if not path.is_file():
        raise OpError(f"no {path}: run `birdseye install` first")
    lines, seen = [], set()
    for line in path.read_text().splitlines():
        k = line.split("=", 1)[0].strip() if "=" in line and not line.lstrip().startswith("#") else None
        if k in values:
            lines.append(f"{k}={values[k]}")
            seen.add(k)
        else:
            lines.append(line)
    lines += [f"{k}={v}" for k, v in values.items() if k not in seen]
    path.write_text("\n".join(lines) + "\n")


def install(layout: Layout, *, model: Path | None = None, port: int = DEFAULT_PORT, server: Path | None = None,
            alias: str = DEFAULT_ALIAS, run: Callable[..., subprocess.CompletedProcess] = subprocess.run,
            restart: Callable[[], None] | None = None, system: str | None = None, say=print) -> Path:
    if (system or platform.system()) != "Darwin":
        raise OpError("`birdseye ai install` is for a Mac; on Linux the model runs in the `ai` container "
                      "(COMPOSE_PROFILES=ai)")
    if not 1024 <= port <= 65535:
        raise OpError(f"port {port}: use one from 1024 to 65535")
    gguf = model or layout.srv / "models" / DEFAULT_GGUF
    if not gguf.is_file():
        raise OpError(f"no model at {gguf}: copy the models artefact to {layout.srv / 'models'}")
    exe = find_server(server)
    level, detail = manifest_check(layout, gguf)
    if level == "fail":
        raise OpError(detail)
    say(f"{level}: {detail}")
    p = plist_path(layout)
    p.parent.mkdir(parents=True, exist_ok=True)
    log_dir(layout).mkdir(parents=True, exist_ok=True)
    p.write_bytes(plist(layout, exe, gguf, alias, port))
    p.chmod(0o644)
    run(["launchctl", "bootout", f"system/{LABEL}"], check=False, capture_output=True)
    run(["launchctl", "bootstrap", "system", str(p)], check=True, capture_output=True)
    set_env(layout, {"COMPOSE_PROFILES": "ai-mac", "FV_PIPELINE": "true",
                     "FV_LLM_URL": f"http://host.docker.internal:{port}/v1", "FV_LLM_MODEL": alias})
    say(f"llama-server runs under launchd ({p}), on 127.0.0.1:{port}; birdseye.env uses it (profile ai-mac)")
    if restart is not None:
        restart()
    return p


def _health(port: int, timeout: float = 5) -> tuple[bool, str]:
    try:
        with urllib.request.urlopen(f"http://127.0.0.1:{port}/health", timeout=timeout) as r:  # noqa: S310
            return r.status == 200, f"HTTP {r.status}"
    except (urllib.error.URLError, TimeoutError, OSError) as e:
        return False, str(getattr(e, "reason", e))


def checks(layout: Layout, health: Callable[[int], tuple[bool, str]] | None = None) -> list[tuple[str, str, str]]:
    """(name, level, detail) for preflight; nothing when the model isn't run natively here."""
    health = health or _health
    p = plist_path(layout)
    if not p.is_file():
        return []
    args = plistlib.loads(p.read_bytes())["ProgramArguments"]
    port, gguf = int(args[args.index("--port") + 1]), Path(args[args.index("-m") + 1])
    out = []
    ok, why = health(port)
    out.append(("ai-server", "ok" if ok else "fail",
                f"llama-server answers on 127.0.0.1:{port}" if ok else
                f"llama-server doesn't answer on 127.0.0.1:{port} ({why}): `sudo launchctl kickstart -k "
                f"system/{LABEL}`, log in {log_dir(layout)}"))
    if args[args.index("--host") + 1] != "127.0.0.1":
        out.append(("ai-server", "fail", f"{p} listens beyond 127.0.0.1: run `birdseye ai install` again"))
    if not gguf.is_file():
        out.append(("ai-model", "fail", f"no model at {gguf}"))
    else:
        out.append(("ai-model", *manifest_check(layout, gguf)))
    env = read_env(layout.env_file)
    if "ai-mac" not in env.get("COMPOSE_PROFILES", "").split(","):
        out.append(("ai-profile", "warn", "COMPOSE_PROFILES lacks ai-mac: reports are extracted by the rules alone"))
    return out
