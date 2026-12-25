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
  birdseye.env, then restarts the running release so the worker picks them up;
* passes the vision projector (`mmproj-*.gguf` next to the model file, or `--mmproj`) so the same server
  captions photos (Rscribe T7.28), with `--image-max-tokens` capping what one photo costs. `--no-mmproj`
  leaves it out: photos then stay uncaptioned;
* when the models artefact has the embedding model (embed/…, Rscribe T7.25), does the same for a second
  llama-server with --embedding (com.birdseye.llama-embed, its own port) and sets FV_EMBED_URL and
  FV_EMBED_MODEL. Without it reports get no vectors: linking and search fall back to their rules alone.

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
EMBED_LABEL = "com.birdseye.llama-embed"
DEFAULT_EMBED_PORT = 18095
DEFAULT_EMBED_GGUF = "embed/Qwen3-Embedding-0.6B-Q8_0/Qwen3-Embedding-0.6B-Q8_0.gguf"
DEFAULT_EMBED_ALIAS = "qwen3-embedding-0.6b"
IMAGE_MAX_TOKENS = 1024   # the same as the `ai` container: a 12 MP photo costs no more than about 1 MP
HOMEBREW = (Path("/opt/homebrew/bin/llama-server"), Path("/usr/local/bin/llama-server"))


def plist_path(layout: Layout, label: str = LABEL) -> Path:
    return layout.root / "Library" / "LaunchDaemons" / f"{label}.plist"


def log_dir(layout: Layout) -> Path:
    return layout.root / "Library" / "Logs" / "birdseye"


def server_args(server: Path, gguf: Path, alias: str, port: int, mmproj: Path | None = None) -> list[str]:
    """The same flags as the `ai` container (deploy/appliance/docker-compose.yml), on loopback."""
    vision = ["--mmproj", str(mmproj), "--image-max-tokens", str(IMAGE_MAX_TOKENS)] if mmproj else []
    return [str(server), "-m", str(gguf), "--alias", alias, "--jinja", "-c", "16384", "-np", "2", "-ngl", "99",
            *vision, "--host", "127.0.0.1", "--port", str(port), "--no-webui", "--offline"]


def find_mmproj(gguf: Path) -> Path | None:
    """The vision projector shipped next to [gguf] (the models artefact puts Qwen's `mmproj-*.gguf` there)."""
    found = sorted(gguf.parent.glob("mmproj*.gguf"))
    return found[0] if found else None


def embed_args(server: Path, gguf: Path, alias: str, port: int) -> list[str]:
    """The same flags as the `embed` container, on loopback."""
    return [str(server), "-m", str(gguf), "--alias", alias, "--embedding", "--pooling", "last", "-c", "8192",
            "-ub", "8192", "-ngl", "99", "--host", "127.0.0.1", "--port", str(port), "--no-webui", "--offline"]


def plist(layout: Layout, server: Path, gguf: Path, alias: str, port: int, *, label: str = LABEL,
          args: list[str] | None = None) -> bytes:
    logs = log_dir(layout)
    log = logs / ("llama-server.log" if label == LABEL else "llama-embed.log")
    return plistlib.dumps({
        "Label": label,
        "ProgramArguments": args or server_args(server, gguf, alias, port),
        "RunAtLoad": True,
        "KeepAlive": True,
        "EnvironmentVariables": {"DO_NOT_TRACK": "1", "HF_HUB_OFFLINE": "1"},
        "StandardOutPath": str(log),
        "StandardErrorPath": str(log),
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
            restart: Callable[[], None] | None = None, system: str | None = None, say=print,
            embed_model: Path | None = None, embed_port: int = DEFAULT_EMBED_PORT,
            mmproj: Path | None = None, vision: bool = True) -> Path:
    if (system or platform.system()) != "Darwin":
        raise OpError("`birdseye ai install` is for a Mac; on Linux the model runs in the `ai` container "
                      "(COMPOSE_PROFILES=ai)")
    for n in (port, embed_port):
        if not 1024 <= n <= 65535:
            raise OpError(f"port {n}: use one from 1024 to 65535")
    if port == embed_port:
        raise OpError(f"port {port} is the embedding model's too: give --embed-port another")
    gguf = model or layout.srv / "models" / DEFAULT_GGUF
    if not gguf.is_file():
        raise OpError(f"no model at {gguf}: copy the models artefact to {layout.srv / 'models'}")
    exe = find_server(server)
    level, detail = manifest_check(layout, gguf)
    if level == "fail":
        raise OpError(detail)
    say(f"{level}: {detail}")
    proj = (mmproj or find_mmproj(gguf)) if vision else None
    if mmproj is not None and vision and not mmproj.is_file():
        raise OpError(f"no vision projector at {mmproj}")
    if proj is not None:
        level, detail = manifest_check(layout, proj)
        if level == "fail":
            raise OpError(detail)
        say(f"{level}: {detail}")
    elif vision:
        say(f"warn: no vision projector (mmproj*.gguf) next to {gguf}: photos won't be captioned")
    egguf = embed_model or layout.srv / "models" / DEFAULT_EMBED_GGUF
    if embed_model is not None and not egguf.is_file():
        raise OpError(f"no embedding model at {egguf}")
    if egguf.is_file():
        level, detail = manifest_check(layout, egguf)
        if level == "fail":
            raise OpError(detail)
        say(f"{level}: {detail}")
    log_dir(layout).mkdir(parents=True, exist_ok=True)
    p = _load(layout, LABEL, plist(layout, exe, gguf, alias, port, args=server_args(exe, gguf, alias, port, proj)), run)
    env = {"COMPOSE_PROFILES": "ai-mac", "FV_PIPELINE": "true",
           "FV_LLM_URL": f"http://host.docker.internal:{port}/v1", "FV_LLM_MODEL": alias}
    if egguf.is_file():
        args = embed_args(exe, egguf, DEFAULT_EMBED_ALIAS, embed_port)
        e = _load(layout, EMBED_LABEL, plist(layout, exe, egguf, DEFAULT_EMBED_ALIAS, embed_port,
                                             label=EMBED_LABEL, args=args), run)
        env |= {"FV_EMBED_URL": f"http://host.docker.internal:{embed_port}/v1", "FV_EMBED_MODEL": DEFAULT_EMBED_ALIAS}
        say(f"the embedding model runs under launchd ({e}), on 127.0.0.1:{embed_port}")
    else:
        say(f"warn: no embedding model at {egguf}: reports get no vectors (linking uses its rules alone)")
    set_env(layout, env)
    say(f"llama-server runs under launchd ({p}), on 127.0.0.1:{port}; birdseye.env uses it (profile ai-mac)")
    if restart is not None:
        restart()
    return p


def _load(layout: Layout, label: str, body: bytes, run: Callable[..., subprocess.CompletedProcess]) -> Path:
    p = plist_path(layout, label)
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_bytes(body)
    p.chmod(0o644)
    run(["launchctl", "bootout", f"system/{label}"], check=False, capture_output=True)
    run(["launchctl", "bootstrap", "system", str(p)], check=True, capture_output=True)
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
    if "--mmproj" in args:
        proj = Path(args[args.index("--mmproj") + 1])
        out.append(("ai-vision", *manifest_check(layout, proj)) if proj.is_file()
                   else ("ai-vision", "fail", f"no vision projector at {proj}"))
    e = plist_path(layout, EMBED_LABEL)
    if e.is_file():
        eargs = plistlib.loads(e.read_bytes())["ProgramArguments"]
        eport, egguf = int(eargs[eargs.index("--port") + 1]), Path(eargs[eargs.index("-m") + 1])
        ok, why = health(eport)
        out.append(("embed-server", "ok" if ok else "fail",
                    f"the embedding model answers on 127.0.0.1:{eport}" if ok else
                    f"the embedding model doesn't answer on 127.0.0.1:{eport} ({why}): `sudo launchctl kickstart "
                    f"-k system/{EMBED_LABEL}`, log in {log_dir(layout)}"))
        if eargs[eargs.index("--host") + 1] != "127.0.0.1":
            out.append(("embed-server", "fail", f"{e} listens beyond 127.0.0.1: run `birdseye ai install` again"))
        out.append(("embed-model", *manifest_check(layout, egguf)) if egguf.is_file()
                   else ("embed-model", "fail", f"no embedding model at {egguf}"))
    env = read_env(layout.env_file)
    if "ai-mac" not in env.get("COMPOSE_PROFILES", "").split(","):
        out.append(("ai-profile", "warn", "COMPOSE_PROFILES lacks ai-mac: reports are extracted by the rules alone"))
    return out
