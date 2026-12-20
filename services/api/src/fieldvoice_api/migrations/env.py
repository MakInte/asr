"""Alembic env: raw SQL migrations (no ORM metadata), one transaction per run.

The run holds an advisory lock (plan 6.1): a second `fieldvoice-admin migrate`, say a `birdseye upgrade` while
the migrate container of the last `up` is still going, waits for the first and then finds nothing to do."""

import os

from alembic import context
from sqlalchemy import create_engine

url = context.config.get_main_option("sqlalchemy.url") or os.environ["FV_MIGRATE_DATABASE_URL"]
url = url.replace("postgresql://", "postgresql+psycopg://", 1)

engine = create_engine(url)
with engine.connect() as connection:
    context.configure(connection=connection, version_table_schema="app", transaction_per_migration=False)
    with context.begin_transaction():
        # Everything, the version table included, is owned by fv_owner (the login is fv_migrate).
        connection.exec_driver_sql("SELECT pg_advisory_xact_lock(hashtext('fieldvoice:migrate'))")
        connection.exec_driver_sql("SET LOCAL ROLE fv_owner")
        context.run_migrations()
engine.dispose()
