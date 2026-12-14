"""`fieldvoice-admin`: migrations and dev seeding, as the migration role (never fv_app).

  fieldvoice-admin migrate                       alembic upgrade head (FV_MIGRATE_DATABASE_URL)
  fieldvoice-admin seed-org SLUG NAME [KC_ORG_ID]  idempotent; links a Keycloak organization
  fieldvoice-admin require-dpop SLUG on|off        bearer tokens refused for the org (T5.2)
  fieldvoice-admin allow-unattested SLUG INSTALL_ID REASON…
                                                 one enrolment of INSTALL_ID without a valid key
                                                 attestation (T5.3, 10 §6.5); logged with $USER
"""

from __future__ import annotations

import os
import sys
from pathlib import Path

import psycopg

MIGRATIONS = Path(__file__).resolve().parent / "migrations"  # shipped inside the package


def migrate(url: str | None = None) -> None:
    from alembic import command
    from alembic.config import Config

    cfg = Config()
    cfg.set_main_option("script_location", str(MIGRATIONS))
    cfg.set_main_option("sqlalchemy.url", (url or os.environ["FV_MIGRATE_DATABASE_URL"]).replace("%", "%%"))
    command.upgrade(cfg, "head")


def seed_org(slug: str, name: str, kc_org_id: str | None = None, url: str | None = None) -> str:
    with psycopg.connect(url or os.environ["FV_MIGRATE_DATABASE_URL"]) as conn, conn.transaction():
        conn.execute("SET LOCAL ROLE fv_owner")
        row = conn.execute(
            """INSERT INTO app.org (slug, name, kc_org_id) VALUES (%s, %s, %s)
               ON CONFLICT (slug) DO UPDATE SET name = EXCLUDED.name,
                   kc_org_id = coalesce(EXCLUDED.kc_org_id, app.org.kc_org_id)
               RETURNING id""", (slug, name, kc_org_id)).fetchone()
        return str(row[0])


def require_dpop(slug: str, on: bool, url: str | None = None) -> None:
    """Sets the org's `dpop_required`: on, its API calls need DPoP-bound tokens with proofs (T5.2)."""
    with psycopg.connect(url or os.environ["FV_MIGRATE_DATABASE_URL"]) as conn, conn.transaction():
        conn.execute("SET LOCAL ROLE fv_owner")
        cur = conn.execute("UPDATE app.org SET settings = settings || jsonb_build_object('dpop_required', %s) "
                           "WHERE slug = %s", (on, slug))
        if cur.rowcount != 1:
            raise SystemExit(f"no org {slug!r}")


def allow_unattested(slug: str, install_id: str, reason: str, granted_by: str | None = None,
                     url: str | None = None) -> None:
    """The logged admin override of 10 §6.5. Granting again before it's used replaces the reason."""
    who = granted_by or os.environ.get("SUDO_USER") or os.environ.get("USER") or "unknown"
    with psycopg.connect(url or os.environ["FV_MIGRATE_DATABASE_URL"]) as conn, conn.transaction():
        conn.execute("SET LOCAL ROLE fv_owner")
        org = conn.execute("SELECT id FROM app.org WHERE slug = %s", (slug,)).fetchone()
        if org is None:
            raise SystemExit(f"no org {slug!r}")
        cur = conn.execute(
            """INSERT INTO app.attestation_override (org_id, install_id, reason, granted_by) VALUES (%s, %s, %s, %s)
               ON CONFLICT (org_id, install_id) DO UPDATE SET reason = EXCLUDED.reason,
                   granted_by = EXCLUDED.granted_by, granted_at = now()
               WHERE app.attestation_override.used_at IS NULL""", (org[0], install_id, reason, who))
        if cur.rowcount != 1:
            raise SystemExit(f"the override for {install_id!r} was already used")


def main(argv: list[str] | None = None) -> int:
    args = sys.argv[1:] if argv is None else argv
    if args[:1] == ["migrate"]:
        migrate()
    elif args[:1] == ["seed-org"] and len(args) in (3, 4):
        print(seed_org(*args[1:]))
    elif args[:1] == ["require-dpop"] and len(args) == 3 and args[2] in ("on", "off"):
        require_dpop(args[1], args[2] == "on")
    elif args[:1] == ["allow-unattested"] and len(args) >= 4:
        allow_unattested(args[1], args[2], " ".join(args[3:]))
    else:
        print(__doc__, file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
