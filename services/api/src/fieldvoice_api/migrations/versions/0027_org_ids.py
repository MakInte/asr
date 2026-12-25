"""`app.org_ids()`: every org's id, for jobs that run per org on a schedule (plan 2.4's weekly accuracy
report, later retention and anchoring). fv_app reads only its current org (RLS on `app.org`); this lists ids
and nothing else, like `app.resolve_org` (0001) is SECURITY DEFINER owned by fv_owner.

Revision ID: 0027
Revises: 0026
"""

from alembic import op

revision = "0027"
down_revision = "0026"
branch_labels = None
depends_on = None

SQL = r"""
CREATE FUNCTION app.org_ids() RETURNS TABLE (id uuid)
  LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, app, pg_temp AS
$$ SELECT id FROM app.org WHERE disabled_at IS NULL ORDER BY id $$;
REVOKE ALL ON FUNCTION app.org_ids() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION app.org_ids() TO fv_app;
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
