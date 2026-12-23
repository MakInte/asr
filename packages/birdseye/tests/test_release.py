"""Release bundles (plan 6.2): signed, complete, checked before use, cosign's signature format. Synthetic."""

from __future__ import annotations

import base64
import json
import shutil
import subprocess
import tarfile
from pathlib import Path

import pytest
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec

from birdseye import build, manifest as mf, sbom, sig

REPO = build.REPO
TINY = "birdseye-test/tiny:1.0.0"


def docker_ok() -> bool:
    if shutil.which("docker") is None:
        return False
    return subprocess.run(["docker", "info"], capture_output=True).returncode == 0


@pytest.fixture(scope="module")
def keys(tmp_path_factory):
    d = tmp_path_factory.mktemp("keys")
    sig.keygen(d / "release.key", d / "release.pub")
    sig.keygen(d / "other.key", d / "other.pub")
    return d


@pytest.fixture(scope="module")
def tiny():
    """A one-file image built from scratch: no registry, no network."""
    if not docker_ok():
        pytest.skip("no Docker")
    ctx = Path(__file__).parent / "tiny-image"
    ctx.mkdir(exist_ok=True)
    (ctx / "Dockerfile").write_text("FROM scratch\nCOPY hello.txt /hello.txt\n")
    (ctx / "hello.txt").write_text("synthetic\n")
    subprocess.run(["docker", "build", "-q", "-t", TINY, str(ctx)], check=True, capture_output=True)
    shutil.rmtree(ctx)
    return TINY


@pytest.fixture(scope="module")
def release(tmp_path_factory, keys, tiny):
    out = tmp_path_factory.mktemp("dist")
    (out / "licence.jwks").write_text('{"keys": []}\n')
    tar_path, m = build.build("1.4.0", "1.3.0", keys / "release.key", out, images=[tiny],
                              licence_keys=out / "licence.jwks")
    return tar_path, m


def test_signatures_are_cosign_sign_blob_signatures(keys, tmp_path):
    data = b"synthetic manifest\n"
    s = sig.sign_blob(keys / "release.key", data)
    # What `cosign verify-blob --key release.pub` checks: base64 DER ECDSA P-256 over SHA-256 of the bytes.
    pub = sig.load_trusted(keys / "release.pub")
    next(iter(pub.values())).verify(base64.b64decode(s), data, ec.ECDSA(hashes.SHA256()))
    f = tmp_path / "blob"
    f.write_bytes(data)
    assert sig.verify_file(pub, f, sig.sign_file(keys / "release.key", f)) == sig.verify_blob(pub, data, s)
    with pytest.raises(sig.BadSignature):
        sig.verify_blob(sig.load_trusted(keys / "other.pub"), data, s)
    with pytest.raises(sig.BadSignature):
        sig.verify_blob(pub, data + b"x", s)


def test_a_release_verifies_and_carries_what_the_appliance_needs(release, keys, tmp_path):
    tar_path, m = release
    got = mf.verify_tar(tar_path, sig.load_trusted(keys), tmp_path / "x")   # the directory: both keys trusted
    root, man = got.root, got.manifest
    assert man == m and man["version"] == "1.4.0" and man["min_from_version"] == "1.3.0"
    assert man["schema_head"] == sorted(p.name for p in (root / "migrations").iterdir())[-1][:4]
    assert set(man["images"]) == {TINY} and man["images"][TINY]["id"].startswith("sha256:")
    for f in ("compose/docker-compose.yml", "compose/Caddyfile", "compose/caddy-routes.caddy", "compose/bootstrap.sql",
              "compose/otel-collector.yaml", "compose/initdb/10-fieldvoice.sh", "compose/release.env",
              "keys/licence.jwks", "sbom.cdx.json", man["images"][TINY]["file"],
              "compose/monitoring/prometheus.yml", "compose/monitoring/alerts.yml", "compose/monitoring/loki.yaml",
              "compose/monitoring/alloy.alloy", "compose/monitoring/grafana/dashboards/birdseye-ops.json",
              "compose/monitoring/grafana/provisioning/datasources/birdseye.yaml"):
        assert (root / f).is_file(), f
    for f in ("compose/initdb/20-backup.sh", "compose/backup/archive-wal.sh", "compose/backup/restore-db.sh",
              "compose/monitoring/alertmanager.sh"):
        assert (root / f).stat().st_mode & 0o100, f   # still executable once unpacked
    realm = json.loads((root / "compose/keycloak/realm-fieldvoice.json").read_text())
    assert {u["username"] for u in realm["users"]} == {"service-account-fieldvoice-guests"}
    assert "fieldvoice-dev-cli" not in {c["clientId"] for c in realm["clients"]} and realm["organizations"] == []
    assert "fieldvoice-web" in {c["clientId"] for c in realm["clients"]}          # the console's client (T7.35)
    # The console (T7.35 B3): the placeholder, where Caddy's mount finds it.
    assert (root / "compose/console/index.html").is_file() and "compose/console/index.html" in man["files"]
    assert man["console"] == {"placeholder": True, "allowed_hosts": []}
    # The image tar is what `docker load` takes, and it is the image the manifest names.
    with tarfile.open(root / man["images"][TINY]["file"]) as t:
        assert "index.json" in t.getnames() or "manifest.json" in t.getnames()


def test_the_sbom_lists_the_runtime_python_packages_and_the_images(release, keys, tmp_path):
    root = mf.verify_tar(release[0], sig.load_trusted(keys / "release.pub"), tmp_path / "x").root
    doc = json.loads((root / "sbom.cdx.json").read_text())
    assert doc["bomFormat"] == "CycloneDX" and doc["specVersion"] == "1.6"
    names = {c["name"] for c in doc["components"]}
    assert {"fastapi", "psycopg", "psycopg-binary", "psycopg-pool", "sherpa-onnx", "fieldvoice-core"} <= names
    assert "pytest" not in names and "moto" not in names          # dev dependencies stay out
    img = [c for c in doc["components"] if c["type"] == "container"]
    assert [c["name"] for c in img] == ["birdseye-test/tiny"] and img[0]["hashes"][0]["content"] in \
        release[1]["images"][TINY]["id"]
    assert all(c.get("hashes") for c in doc["components"] if "purl" in c and c["type"] == "library")


@pytest.mark.parametrize("tamper", ["byte", "extra", "missing", "manifest"])
def test_an_altered_bundle_is_refused(release, keys, tmp_path, tamper):
    trusted = sig.load_trusted(keys / "release.pub")
    root = mf.verify_tar(release[0], trusted, tmp_path / "x").root
    if tamper == "byte":
        p = root / "compose" / "docker-compose.yml"
        p.write_text(p.read_text().replace("pull_policy: never", "pull_policy: always", 1))
    elif tamper == "extra":
        (root / "compose" / "evil.sh").write_text("curl example.org\n")
    elif tamper == "missing":
        (root / "sbom.cdx.json").unlink()
    else:
        m = json.loads((root / "manifest.json").read_text())
        m["min_from_version"] = "0.0.1"
        (root / "manifest.json").write_text(json.dumps(m))
    with pytest.raises(mf.BundleError):
        mf.verify_dir(root, trusted)


def test_a_tar_signed_by_another_key_is_refused_before_unpacking(release, keys, tmp_path):
    bad = tmp_path / release[0].name
    shutil.copy(release[0], bad)
    (tmp_path / (bad.name + ".sig")).write_text(sig.sign_file(keys / "other.key", bad))
    with pytest.raises(mf.BundleError, match="no trusted release key"):
        mf.verify_tar(bad, sig.load_trusted(keys / "release.pub"), tmp_path / "x")
    assert not (tmp_path / "x").exists()
    with pytest.raises(mf.BundleError, match="no signature"):
        (tmp_path / (bad.name + ".sig")).unlink()
        mf.verify_tar(bad, sig.load_trusted(keys / "release.pub"), tmp_path / "y")


@pytest.mark.parametrize("installed,ok", [(None, True), ("1.3.0", True), ("1.3.9", True), ("1.2.9", False),
                                          ("1.4.0", False), ("2.0.0", False)])
def test_min_from_version_gates_upgrades(release, installed, ok):
    if ok:
        mf.check_upgrade(installed, release[1])
    else:
        with pytest.raises(mf.BundleError):
            mf.check_upgrade(installed, release[1])


def test_models_are_a_separate_signed_artefact(keys, tmp_path):
    src = tmp_path / "models"
    (src / "stt" / "parakeet-synthetic").mkdir(parents=True)
    (src / "stt" / "parakeet-synthetic" / "encoder.onnx").write_bytes(b"\0" * 1024)
    (src / "llm" / "qwen-synthetic").mkdir(parents=True)
    (src / "llm" / "qwen-synthetic" / "config.json").write_text("{}")
    out = tmp_path / "dist"
    out.mkdir()
    tar_path, m = build.build_models("2026.12.0", keys / "release.key", src, out)
    got = mf.verify_tar(tar_path, sig.load_trusted(keys / "release.pub"), tmp_path / "x")
    assert got.manifest["kind"] == "models" and m["models"] == ["llm/qwen-synthetic", "stt/parakeet-synthetic"]
    assert (got.root / "models/stt/parakeet-synthetic/encoder.onnx").stat().st_size == 1024
    assert "CC-BY-4.0" in (got.root / "models/NOTICE.md").read_text()   # signed with the weights (T7.4)
    with pytest.raises(mf.BundleError, match="not a release"):
        mf.check_upgrade("1.0.0", got.manifest)


def test_the_appliance_compose_names_every_image_it_runs():
    refs = build.compose_images(REPO / "deploy" / "appliance" / "docker-compose.yml", "1.4.0")
    assert "fieldvoice/api:1.4.0" in refs and "ghcr.io/ggml-org/llama.cpp:server-cuda-b10964" in refs
    assert {"prom/prometheus:v3.5.0", "prom/alertmanager:v0.28.1", "grafana/loki:3.5.3", "grafana/alloy:v1.10.0",
            "grafana/grafana:12.1.0"} <= set(refs)
    assert not any("cloudflared" in r for r in refs)


def test_sbom_closure_follows_extras_and_drops_dev_groups():
    names = {p["name"] for p in sbom.python_closure(REPO / "services" / "api" / "uv.lock")}
    assert {"uvicorn", "uvloop", "httptools", "pyjwt", "cryptography"} <= names
    assert not names & {"pytest", "httpx", "moto"}


# ---- the console (Rscribe plan T7.35 B3) ------------------------------------------------------------------

def console(tmp_path: Path, js: str) -> Path:
    d = tmp_path / "dist"
    (d / "assets").mkdir(parents=True)
    (d / "index.html").write_text('<!doctype html><script type="module" src="/console/assets/app-1a2b.js"></script>')
    (d / "assets" / "app-1a2b.js").write_text(js)
    return d


def test_a_console_that_names_an_outside_host_is_refused(tmp_path):
    src = console(tmp_path, 'fetch("https://tiles.example-cdn.net/x.pbf"); const ns = "http://www.w3.org/2000/svg";')
    with pytest.raises(SystemExit, match="tiles.example-cdn.net"):
        build.stage_console(src, tmp_path / "out")
    assert not (tmp_path / "out").exists()


def test_named_hosts_are_allowed_and_recorded(tmp_path):
    src = console(tmp_path, 'const help = "https://maplibre.org/errors"; const ns = "http://www.w3.org/2000/svg";'
                            'const dev = "http://localhost:5173";')
    assert build.stage_console(src, tmp_path / "out", ("MapLibre.org",)) == ["maplibre.org"]
    assert (tmp_path / "out" / "assets" / "app-1a2b.js").is_file()


def test_a_console_build_needs_its_index_and_no_symlinks(tmp_path):
    src = console(tmp_path, "")
    (src / "index.html").unlink()
    with pytest.raises(SystemExit, match="no index.html"):
        build.stage_console(src, tmp_path / "out")
    src = console(tmp_path / "again", "")
    (src / "assets" / "link.js").symlink_to(src / "assets" / "app-1a2b.js")
    with pytest.raises(SystemExit, match="symlinks"):
        build.stage_console(src, tmp_path / "out")


def test_the_placeholder_console_passes_its_own_check(tmp_path):
    assert build.stage_console(REPO / "deploy" / "appliance" / "console", tmp_path / "out") == []
