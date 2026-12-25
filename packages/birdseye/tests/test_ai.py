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
    (src / "mmproj-Qwen3VL-30B-A3B-Instruct-F16.gguf").write_bytes(b"GGUF synthetic vision projector")
    esrc = tmp_path / "src" / "embed" / "Qwen3-Embedding-0.6B-Q8_0"
    esrc.mkdir(parents=True)
    (esrc / "Qwen3-Embedding-0.6B-Q8_0.gguf").write_bytes(b"GGUF synthetic embedding weights")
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

    return {"layout": layout, "server": server, "run": run, "calls": calls, "gguf": models / ai.DEFAULT_GGUF,
            "egguf": models / ai.DEFAULT_EMBED_GGUF,
            "mmproj": models / "llm/Qwen3-VL-30B-A3B-Instruct-Q4_K_M/mmproj-Qwen3VL-30B-A3B-Instruct-F16.gguf"}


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
    # T7.28: the vision projector next to the model, so the same server captions photos
    assert args[args.index("--mmproj") + 1] == str(mac["mmproj"]) and args[args.index("--image-max-tokens") + 1] == "1024"
    assert pl["RunAtLoad"] and pl["KeepAlive"] and pl["EnvironmentVariables"]["HF_HUB_OFFLINE"] == "1"
    e = ai.plist_path(mac["layout"], "com.birdseye.llama-embed")
    assert mac["calls"] == [["launchctl", "bootout", "system/com.birdseye.llama-server"],
                            ["launchctl", "bootstrap", "system", str(p)],
                            ["launchctl", "bootout", "system/com.birdseye.llama-embed"],
                            ["launchctl", "bootstrap", "system", str(e)]]
    eargs = plistlib.loads(e.read_bytes())["ProgramArguments"]
    assert eargs[eargs.index("-m") + 1] == str(mac["egguf"]) and "--embedding" in eargs
    assert eargs[eargs.index("--pooling") + 1] == "last" and eargs[eargs.index("--host") + 1] == "127.0.0.1"
    assert eargs[eargs.index("--port") + 1] == "18095" and "--offline" in eargs
    env = mac["layout"].env()
    assert env["COMPOSE_PROFILES"] == "ai-mac" and env["FV_PIPELINE"] == "true"
    assert env["FV_LLM_URL"] == "http://host.docker.internal:18091/v1" and env["FV_LLM_MODEL"] == "qwen3-vl-30b-a3b-q4_k_m"
    assert env["FV_EMBED_URL"] == "http://host.docker.internal:18095/v1"
    assert env["FV_EMBED_MODEL"] == "qwen3-embedding-0.6b"
    # Every other line, secrets and comments included, is as it was.
    text = mac["layout"].env_file.read_text()
    assert "# site\n" in text and "FV_DB_APP_PASSWORD=s3cret\n" in text and text.count("COMPOSE_PROFILES") == 1
    assert restarted == [1]
    install(mac, port=18092)   # again: replaced, not duplicated
    assert mac["layout"].env()["FV_LLM_URL"] == "http://host.docker.internal:18092/v1"
    assert mac["layout"].env_file.read_text().count("FV_LLM_URL") == 1


def test_the_vision_projector_is_checked_optional_and_can_be_left_out(mac):
    said = []
    ai.install(mac["layout"], server=mac["server"], run=mac["run"], system="Darwin", say=said.append, vision=False)
    args = plistlib.loads(ai.plist_path(mac["layout"]).read_bytes())["ProgramArguments"]
    assert "--mmproj" not in args and "--image-max-tokens" not in args
    assert "ai-vision" not in {n for n, _, _ in ai.checks(mac["layout"], health=lambda p: (True, ""))}

    install(mac)
    assert dict((n, lvl) for n, lvl, _ in ai.checks(mac["layout"], health=lambda p: (True, "")))["ai-vision"] == "ok"
    mac["mmproj"].write_bytes(b"GGUF another projector, same size!")
    with pytest.raises(OpError, match="doesn't match the models manifest"):
        install(mac)
    with pytest.raises(OpError, match="no vision projector"):
        install(mac, mmproj=mac["mmproj"].with_name("missing.gguf"))
    mac["mmproj"].unlink()
    said.clear()
    ai.install(mac["layout"], server=mac["server"], run=mac["run"], system="Darwin", say=said.append)
    assert any("photos won't be captioned" in s for s in said)
    assert "--mmproj" not in plistlib.loads(ai.plist_path(mac["layout"]).read_bytes())["ProgramArguments"]


def test_without_the_embedding_model_only_the_extraction_model_is_installed(mac):
    mac["egguf"].unlink()
    said = []
    ai.install(mac["layout"], server=mac["server"], run=mac["run"], system="Darwin", say=said.append)
    assert len(mac["calls"]) == 2 and not ai.plist_path(mac["layout"], ai.EMBED_LABEL).exists()
    assert "FV_EMBED_URL" not in mac["layout"].env() and any("no embedding model" in s for s in said)
    assert {n for n, _, _ in ai.checks(mac["layout"], health=lambda p: (True, ""))} == {"ai-server", "ai-model",
                                                                                         "ai-vision"}


def test_a_tampered_embedding_model_is_refused_and_a_shared_port_too(mac):
    with pytest.raises(OpError, match="embedding model's too"):
        install(mac, embed_port=ai.DEFAULT_PORT)
    mac["egguf"].write_bytes(b"GGUF other embedding weights!!!!")
    with pytest.raises(OpError, match="doesn't match the models manifest"):
        install(mac)
    assert mac["calls"] == []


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
    assert got == {"ai-server": "ok", "ai-model": "ok", "ai-vision": "ok", "embed-server": "ok", "embed-model": "ok"}
    down = ai.checks(mac["layout"], health=lambda port: (False, "connection refused"))
    assert {("ai-server", "fail"), ("embed-server", "fail")} <= {(n, lvl) for n, lvl, _ in down}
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
    a = cli.parser().parse_args(["ai", "install", "--port", "18093", "--embed-port", "18094"])
    assert (a.cmd, a.action, a.port, a.embed_port) == ("ai", "install", 18093, 18094)
    assert mf.KINDS == ("release", "models")
