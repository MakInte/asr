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
