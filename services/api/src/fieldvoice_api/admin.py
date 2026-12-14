"""`fieldvoice-admin`: migrations and dev seeding, as the migration role (never fv_app).

  fieldvoice-admin migrate                       alembic upgrade head (FV_MIGRATE_DATABASE_URL)
  fieldvoice-admin seed-org SLUG NAME [KC_ORG_ID]  idempotent; links a Keycloak organization
  fieldvoice-admin require-dpop SLUG on|off        bearer tokens refused for the org (T5.2)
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


def main(argv: list[str] | None = None) -> int:
    args = sys.argv[1:] if argv is None else argv
    if args[:1] == ["migrate"]:
        migrate()
    elif args[:1] == ["seed-org"] and len(args) in (3, 4):
        print(seed_org(*args[1:]))
    elif args[:1] == ["require-dpop"] and len(args) == 3 and args[2] in ("on", "off"):
        require_dpop(args[1], args[2] == "on")
    else:
        print(__doc__, file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
