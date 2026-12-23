"""deploy/docker-compose.yml keeps the on-premises rules the code can't enforce itself (plan phase 0.1)."""

from __future__ import annotations

from pathlib import Path

import yaml

from .conftest import PGBOUNCER_IMAGE, SEAWEED_IMAGE

COMPOSE = yaml.safe_load((Path(__file__).resolve().parents[3] / "deploy" / "docker-compose.yml").read_text())


def test_seaweedfs_telemetry_is_off():
    """SeaweedFS reports to telemetry.seaweedfs.com unless told not to; the appliance calls nothing outside."""
    command = " ".join(COMPOSE["services"]["s3"]["command"])
    assert "-master.telemetry=false" in command.split()


def test_the_tests_run_the_seaweedfs_that_compose_ships():
    assert COMPOSE["services"]["s3"]["image"] == SEAWEED_IMAGE


def test_the_store_ports_are_not_published():
    assert "ports" not in COMPOSE["services"]["s3"]


def test_the_api_and_workers_go_through_pgbouncer_in_transaction_mode():
    env = COMPOSE["services"]["api"]["environment"]
    assert "@pgbouncer:" in env["FV_DATABASE_URL"] and "@db:" in env["FV_MIGRATE_DATABASE_URL"]
    assert COMPOSE["services"]["worker"]["environment"]["FV_DATABASE_URL"] == env["FV_DATABASE_URL"]
    bouncer = COMPOSE["services"]["pgbouncer"]
    assert bouncer["image"] == PGBOUNCER_IMAGE and bouncer["environment"]["POOL_MODE"] == "transaction"
    assert "ports" not in bouncer


# ---- the appliance (plan 6.2): deploy/appliance runs from a release bundle on the utility's server ----

DEPLOY = Path(__file__).resolve().parents[3] / "deploy"
APPLIANCE = yaml.safe_load((DEPLOY / "appliance" / "docker-compose.yml").read_text())


def test_the_appliance_runs_only_images_from_the_bundle():
    for name, svc in APPLIANCE["services"].items():
        assert "build" not in svc, name
        assert svc.get("pull_policy") == "never", name
    images = {svc["image"].split(":")[0] for svc in APPLIANCE["services"].values()}
    assert "cloudflare/cloudflared" not in images and "tunnel" not in APPLIANCE["services"]


def test_the_appliance_has_no_development_shortcuts():
    env = APPLIANCE["services"]["api"]["environment"]
    assert env["FV_STUB_REPORTS"] == "false" and env["FV_ATTESTATION_ALLOW_SOFTWARE"] == "false"
    assert APPLIANCE["services"]["idp"]["command"][0] == "start"
    assert "seed-org" not in " ".join(APPLIANCE["services"]["migrate"]["command"])
    assert "-master.telemetry=false" in " ".join(APPLIANCE["services"]["s3"]["command"]).split()
    for name in ("db", "s3", "pgbouncer", "idp", "api", "unwrap"):
        assert "ports" not in APPLIANCE["services"][name], name
    assert APPLIANCE["networks"]["ai"] == {"internal": True}


def test_the_appliance_never_asks_an_acme_ca_for_a_certificate():
    caddy = (DEPLOY / "appliance" / "Caddyfile").read_text()
    assert "auto_https off" in caddy and "tls /tls/cert.pem /tls/key.pem" in caddy
    # Both Caddyfiles serve the same routes.
    for f in (DEPLOY / "Caddyfile", DEPLOY / "appliance" / "Caddyfile"):
        assert "import /etc/caddy/routes.caddy" in f.read_text()


def test_the_appliance_archives_wal_every_minute_to_a_second_disk():
    """Plan 6.3 (SRV-OPS-2): WAL archiving every ≤ 60 s, full backups and an hourly object-store copy, all to
    BIRDSEYE_BACKUP_DIR, which the installer must name (a second disk or the NAS, not /srv/birdseye)."""
    db = APPLIANCE["services"]["db"]
    settings = dict(a.split("=", 1) for a in db["command"][2::2])
    assert db["command"][0] == "postgres" and db["command"][1::2] == ["-c"] * len(settings)
    assert settings["archive_mode"] == "on" and int(settings["archive_timeout"]) <= 60
    assert settings["archive_command"].startswith("/fieldvoice/backup/archive-wal.sh ")
    for name in ("db", "backup"):
        mounts = APPLIANCE["services"][name]["volumes"]
        assert "${BIRDSEYE_BACKUP_DIR:?}:/backup" in mounts, name
    assert APPLIANCE["services"]["objects-backup"]["volumes"] == ["${BIRDSEYE_BACKUP_DIR:?}/objects:/backup/objects"]
    command = APPLIANCE["services"]["objects-backup"]["command"]
    assert command[:3] == ["fieldvoice-admin", "backup-objects", "/backup/objects"]
    assert command[3] == "--every" and command[4] == "${FV_OBJECT_BACKUP_EVERY:-3600}"
    scripts = {p.name for p in (DEPLOY / "appliance" / "backup").iterdir()}
    assert {"archive-wal.sh", "restore-wal.sh", "base-backup.sh", "backup-loop.sh", "restore-db.sh"} <= scripts
    assert (DEPLOY / "initdb" / "20-backup.sh").stat().st_mode & 0o111


def test_the_database_is_healthy_only_once_it_takes_tcp_connections():
    """On first start the image's init server listens only on the socket, so a socket pg_isready passes while
    migrate and Keycloak still get "connection refused" (found by the egress lab, plan 6.7)."""
    for name, compose in (("dev", COMPOSE), ("appliance", APPLIANCE)):
        test = compose["services"]["db"]["healthcheck"]["test"]
        assert test[0] == "CMD-SHELL" and "pg_isready -h 127.0.0.1 " in test[1], name


def test_the_console_is_served_with_the_requirements_csp():
    """Rscribe plan T7.35 B3: Caddy serves /console/ with FUR §1.2's CSP, word for word, in both stacks."""
    root = Path(__file__).resolve().parents[3]
    fur = (root / "docs" / "frontend-ui-requirements.md").read_text()
    wanted = " ".join(fur.split("**Content-Security-Policy** served with the console:", 1)[1]
                      .split("`")[1].split())
    routes = (root / "deploy" / "caddy-routes.caddy").read_text()
    assert f'header Content-Security-Policy "{wanted}"' in routes
    assert "redir * /console/ 302" in routes and "try_files {path} /index.html" in routes
    for f in ("deploy/docker-compose.yml", "deploy/appliance/docker-compose.yml"):
        mounts = yaml.safe_load((root / f).read_text())["services"]["caddy"]["volumes"]
        assert any(m.endswith(":/srv/console:ro") for m in mounts), f
    assert (root / "deploy" / "appliance" / "console" / "index.html").is_file()


# ---- the extraction model (T7.3): llama.cpp in Compose, natively on a Mac ----

def test_the_model_runs_on_llama_cpp_pinned_by_digest_offline_on_a_network_with_no_way_out():
    dev, app = COMPOSE["services"]["ai"], APPLIANCE["services"]["ai"]
    ref, _, digest = dev["image"].partition("@")
    assert ref.startswith("ghcr.io/ggml-org/llama.cpp:server-cuda-b") and len(digest) == len("sha256:") + 64
    # The bundle carries the image; its manifest holds the id. Same release either way.
    assert app["image"] == ref and app["pull_policy"] == "never"
    for svc in (dev, app):
        assert svc["networks"] == ["ai"] and "ports" not in svc and svc["profiles"] == ["ai"]
        cmd = svc["command"]
        assert "--offline" in cmd and "--no-webui" in cmd and cmd[cmd.index("-m") + 1].startswith("/models/llm/")
        assert cmd[cmd.index("--port") + 1] == "8080"
        # T7.28: the vision projector from the same local models directory, empty to leave it out
        proj = svc["environment"]["LLAMA_ARG_MMPROJ"]
        assert proj.startswith("${FV_LLM_MMPROJ-/models/llm/") and proj.endswith("mmproj-Qwen3VL-30B-A3B-Instruct-F16.gguf}")
        assert cmd[cmd.index("--image-max-tokens") + 1] == "1024"
    for c in (COMPOSE, APPLIANCE):
        worker = c["services"]["stt-worker"]
        assert worker["profiles"] == ["ai", "ai-mac"]   # ai-mac: the worker alone, the model native on the Mac
        assert worker["environment"]["FV_LLM_URL"] == "${FV_LLM_URL:-http://ai:8080/v1}"
        assert c["networks"]["ai"] == {"internal": True}
    assert not any("vllm" in str(svc.get("image")) for c in (COMPOSE, APPLIANCE) for svc in c["services"].values())


def test_the_embedding_model_is_a_second_llama_server_on_the_same_image_and_network():
    """Rscribe T7.25: Qwen3-Embedding-0.6B with --embedding; the worker calls it as embed:8080."""
    for c in (COMPOSE, APPLIANCE):
        svc, ai = c["services"]["embed"], c["services"]["ai"]
        assert svc["image"] == ai["image"] and svc["profiles"] == ["ai"] and svc["networks"] == ["ai"]
        assert "ports" not in svc
        cmd = svc["command"]
        assert "--embedding" in cmd and cmd[cmd.index("--pooling") + 1] == "last"
        assert "--offline" in cmd and "--no-webui" in cmd and cmd[cmd.index("-m") + 1].startswith("/models/embed/")
        env = c["services"]["stt-worker"]["environment"]
        assert env["FV_EMBED_URL"] == "${FV_EMBED_URL:-http://embed:8080/v1}"
        assert cmd[cmd.index("--alias") + 1] == env["FV_EMBED_MODEL"] == "${FV_EMBED_MODEL:-qwen3-embedding-0.6b}"


def test_routing_is_osrm_from_the_bundle_on_a_network_with_no_way_out():
    """Rscribe T7.18: the road graph is served on the appliance; the public OSRM server is never asked."""
    dev, app = COMPOSE["services"]["routing"], APPLIANCE["services"]["routing"]
    ref, _, digest = dev["image"].partition("@")
    assert ref.startswith("ghcr.io/project-osrm/osrm-backend:v") and len(digest) == len("sha256:") + 64
    assert app["image"] == ref and app["pull_policy"] == "never"
    for c, svc in ((COMPOSE, dev), (APPLIANCE, app)):
        assert svc["networks"] == ["routing"] and "ports" not in svc
        assert c["networks"]["routing"] == {"internal": True}
        script = svc["command"][0]
        assert "osrm-routed --algorithm mld" in script and "/data/current/territory.osrm" in script
        assert "sleep infinity" in script   # no graph yet: wait, don't crash-loop
        assert svc["volumes"][0].endswith(":/data:ro")
        assert c["services"]["worker"]["networks"] == ["default", "routing"]
        assert c["services"]["api"]["networks"] == ["default", "routing", "ai"]
        for name in ("api", "worker"):
            assert c["services"][name]["environment"]["FV_ROUTING_URL"] == "http://routing:5000", name
    assert app["volumes"] == ["/srv/birdseye/routing:/data:ro"]
    text = "\n".join((Path(__file__).resolve().parents[3] / "deploy" / f).read_text()
                     for f in ("docker-compose.yml", "appliance/docker-compose.yml"))
    assert "router.project-osrm.org" not in text


def test_the_api_calls_the_models_for_protocol_answers():
    """Rscribe T7.26: POST /protocols/ask embeds the question and asks the extraction model at once."""
    for c in (COMPOSE, APPLIANCE):
        api, worker = c["services"]["api"]["environment"], c["services"]["stt-worker"]["environment"]
        for k in ("FV_LLM_URL", "FV_LLM_MODEL", "FV_EMBED_URL", "FV_EMBED_MODEL"):
            assert api[k] == worker[k], k
        assert api["FV_ROUTING_URL"] == "http://routing:5000"      # the anchor's settings are kept
