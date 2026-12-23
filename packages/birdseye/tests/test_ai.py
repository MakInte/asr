"""`birdseye ai install` and its preflight checks (Rscribe T7.3): the extraction model natively on a Mac."""

from __future__ import annotations

import plistlib
import subprocess

import pytest

from birdseye import ai, build, cli, manifest as mf, ops, sig
from birdseye.host import Layout, OpError


@pytest.fixture
def mac(tmp_path):
    keys = tmp_path / "vendor"
    keys.mkdir()
    sig.keygen(keys / "release.key", keys / "release.pub")
    layout = Layout(tmp_path / "root")
    layout.trusted.mkdir(parents=True)
    (layout.trusted / "vendor.pub").write_bytes((keys / "release.pub").read_bytes())
    layout.env_file.write_text("# site\nFV_SITE_ADDRESS=birdseye.utility.example\nFV_DB_APP_PASSWORD=s3cret\n"
                               "COMPOSE_PROFILES=\n")
    # The models artefact, as `birdseye-release models` makes it, unpacked into /srv/birdseye.
    src = tmp_path / "src" / "llm" / "Qwen3-VL-30B-A3B-Instruct-Q4_K_M"
    src.mkdir(parents=True)
    (src / "Qwen3VL-30B-A3B-Instruct-Q4_K_M.gguf").write_bytes(b"GGUF synthetic weights")
    tar_path, _ = build.build_models("2026.12.0", keys / "release.key", tmp_path / "src", tmp_path / "dist")
    unpacked = mf.verify_tar(tar_path, sig.load_trusted(layout.trusted), tmp_path / "unpacked").root
    layout.srv.parent.mkdir(parents=True)
    unpacked.rename(layout.srv)
    models = layout.srv / "models"
    server = tmp_path / "llama-server"
    server.write_text("#!/bin/sh\n")
    calls = []

    def run(args, **kw):
        calls.append(args)
        return subprocess.CompletedProcess(args, 0, "", "")

    return {"layout": layout, "server": server, "run": run, "calls": calls, "gguf": models / ai.DEFAULT_GGUF}


def install(mac, **kw):
    return ai.install(mac["layout"], server=mac["server"], run=mac["run"], system="Darwin", say=lambda *_: None, **kw)


def test_install_runs_llama_server_under_launchd_on_loopback_only_and_points_the_worker_at_it(mac):
    restarted = []
    p = install(mac, restart=lambda: restarted.append(1))
    assert p == mac["layout"].root / "Library" / "LaunchDaemons" / "com.birdseye.llama-server.plist"
    pl = plistlib.loads(p.read_bytes())
    args = pl["ProgramArguments"]
    assert args[0] == str(mac["server"]) and args[args.index("-m") + 1] == str(mac["gguf"])
    assert args[args.index("--host") + 1] == "127.0.0.1" and args[args.index("--port") + 1] == "18091"
    assert "--offline" in args and "--no-webui" in args and "0.0.0.0" not in args
    assert pl["RunAtLoad"] and pl["KeepAlive"] and pl["EnvironmentVariables"]["HF_HUB_OFFLINE"] == "1"
    assert mac["calls"] == [["launchctl", "bootout", "system/com.birdseye.llama-server"],
                            ["launchctl", "bootstrap", "system", str(p)]]
    env = mac["layout"].env()
    assert env["COMPOSE_PROFILES"] == "ai-mac" and env["FV_PIPELINE"] == "true"
    assert env["FV_LLM_URL"] == "http://host.docker.internal:18091/v1" and env["FV_LLM_MODEL"] == "qwen3-vl-30b-a3b-q4_k_m"
    # Every other line, secrets and comments included, is as it was.
    text = mac["layout"].env_file.read_text()
    assert "# site\n" in text and "FV_DB_APP_PASSWORD=s3cret\n" in text and text.count("COMPOSE_PROFILES") == 1
    assert restarted == [1]
    install(mac, port=18092)   # again: replaced, not duplicated
    assert mac["layout"].env()["FV_LLM_URL"] == "http://host.docker.internal:18092/v1"
    assert mac["layout"].env_file.read_text().count("FV_LLM_URL") == 1


def test_install_refuses_a_model_that_doesnt_match_the_signed_manifest(mac):
    mac["gguf"].write_bytes(b"GGUF other weights!!!!")
    with pytest.raises(OpError, match="doesn't match the models manifest"):
        install(mac)
    assert mac["calls"] == [] and not ai.plist_path(mac["layout"]).exists()
    stray = mac["layout"].root / "elsewhere.gguf"
    stray.write_bytes(b"x")
    with pytest.raises(OpError, match="not under"):
        install(mac, model=stray)


def test_install_is_for_a_mac_and_needs_the_model_and_the_server(mac, tmp_path):
    with pytest.raises(OpError, match="for a Mac"):
        ai.install(mac["layout"], server=mac["server"], run=mac["run"], system="Linux", say=lambda *_: None)
    with pytest.raises(OpError, match="no model at"):
        install(mac, model=tmp_path / "missing.gguf")
    with pytest.raises(OpError, match="no llama-server"):
        ai.install(mac["layout"], server=tmp_path / "nope", run=mac["run"], system="Darwin", say=lambda *_: None)
    with pytest.raises(OpError, match="port"):
        install(mac, port=80)


def test_without_a_signed_manifest_the_file_is_served_with_a_warning(mac):
    (mac["layout"].srv / "manifest.json.sig").unlink()
    level, detail = ai.manifest_check(mac["layout"], mac["gguf"])
    assert level == "warn" and "can't be checked" in detail
    install(mac)


def test_a_forged_models_manifest_is_refused(mac, tmp_path):
    other = tmp_path / "other"
    other.mkdir()
    sig.keygen(other / "k.key", other / "k.pub")
    raw = (mac["layout"].srv / "manifest.json").read_bytes()
    (mac["layout"].srv / "manifest.json.sig").write_text(sig.sign_blob(other / "k.key", raw))
    assert ai.manifest_check(mac["layout"], mac["gguf"])[0] == "fail"


def test_preflight_checks_the_native_model_answers_and_still_matches(mac):
    assert ai.checks(mac["layout"]) == []   # not installed: nothing to say
    install(mac)
    got = {n: lvl for n, lvl, _ in ai.checks(mac["layout"], health=lambda port: (True, "HTTP 200"))}
    assert got == {"ai-server": "ok", "ai-model": "ok"}
    down = ai.checks(mac["layout"], health=lambda port: (False, "connection refused"))
    assert ("ai-server", "fail") in {(n, lvl) for n, lvl, _ in down}
    mac["gguf"].write_bytes(b"GGUF tampered weights!")
    assert ("ai-model", "fail") in {(n, lvl) for n, lvl, _ in ai.checks(mac["layout"], health=lambda p: (True, ""))}
    # Someone opened it to the network by hand.
    p = ai.plist_path(mac["layout"])
    pl = plistlib.loads(p.read_bytes())
    pl["ProgramArguments"][pl["ProgramArguments"].index("--host") + 1] = "0.0.0.0"
    p.write_bytes(plistlib.dumps(pl))
    assert any(n == "ai-server" and lvl == "fail" and "beyond 127.0.0.1" in d
               for n, lvl, d in ai.checks(mac["layout"], health=lambda port: (True, "")))


def test_preflight_lists_the_ai_checks(mac, monkeypatch):
    install(mac)
    monkeypatch.setattr(ai, "_health", lambda port, timeout=5: (True, "HTTP 200"))
    from test_cli import FakeDocker

    names = [c.name for c in ops.preflight(mac["layout"], FakeDocker())]
    assert "ai-server" in names and "ai-model" in names


def test_the_cli_has_the_command():
    a = cli.parser().parse_args(["ai", "install", "--port", "18093"])
    assert (a.cmd, a.action, a.port) == ("ai", "install", 18093)
    assert mf.KINDS == ("release", "models")
