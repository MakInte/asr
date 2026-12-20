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
