"""Storm drills (plan 6.8, X10, T6.38).

`app.drill`: a scripted exercise played through real phones. It owns one exercise storm event (whose crews
and patrol zones it made), the scenario as given and its SHA-256, and the cast: which user plays each of the
scenario's parts. Everything filed under the storm is exercise data, left out of real KPIs and exports
(`storm_event.exercise`). The scenario never changes once the drill exists, so two runs of the same file can
be compared (`drill.py`).

Revision ID: 0036
Revises: 0035
"""

from alembic import op

revision = "0036"
down_revision = "0035"
branch_labels = None
depends_on = None

SQL = r"""
CREATE TABLE app.drill (
  org_id           uuid NOT NULL REFERENCES app.org (id),
  id               text NOT NULL CHECK (id ~ '^drl_[0-9a-f]{20}$'),
  storm_event_id   text NOT NULL,
  scenario         jsonb NOT NULL,
  scenario_sha256  bytea NOT NULL CHECK (length(scenario_sha256) = 32),
  cast_users       jsonb NOT NULL,
  created_by       uuid NOT NULL,
  created_at       timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, id),
  UNIQUE (org_id, storm_event_id),
  FOREIGN KEY (org_id, storm_event_id) REFERENCES app.storm_event (org_id, id),
  FOREIGN KEY (org_id, created_by) REFERENCES app.app_user (org_id, id)
);
"""

TENANT = r"""
ALTER TABLE app.drill ENABLE ROW LEVEL SECURITY;
ALTER TABLE app.drill FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON app.drill AS PERMISSIVE FOR ALL TO fv_app
  USING (org_id = (SELECT app.current_org())) WITH CHECK (org_id = (SELECT app.current_org()));
CREATE POLICY admin_cli ON app.drill AS PERMISSIVE FOR ALL TO fv_owner USING (true) WITH CHECK (true);
GRANT SELECT, INSERT ON app.drill TO fv_app;
CREATE TRIGGER append_only BEFORE UPDATE OR DELETE ON app.drill
  FOR EACH ROW EXECUTE FUNCTION app.refuse_change();
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)
    op.execute(TENANT)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
