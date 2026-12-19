"""The setup tool's lists (plan phase 1.6, SRV-CFG-4, T6.32): `app.code_list_item`.

One table for the org's short lists, each item a code with a display name and list-specific attributes:

* `hazard_type`: the fault types crews report (`tree_on_line`, `pole_down`...), with spoken names.
* `damage_code`: the utility's damage codes for reports and exports.
* `circuit`: circuit names as crews say them (`attrs.aliases`), for speech recognition and extraction.
* `asset_id_format`: per asset type, the pattern of the utility's asset ids (`attrs.pattern`, a regular
  expression, and `attrs.example`), which the verifier (plan 2.3) checks spoken ids against.

Items are never deleted, only made inactive, so old reports still resolve their codes. Materials and
checklist templates have their own tables (migration 0020).

Revision ID: 0024
Revises: 0023
"""

from alembic import op

revision = "0024"
down_revision = "0023"
branch_labels = None
depends_on = None

SQL = r"""
CREATE TABLE app.code_list_item (
  org_id      uuid NOT NULL REFERENCES app.org (id),
  list        text NOT NULL CHECK (list IN ('hazard_type', 'damage_code', 'circuit', 'asset_id_format')),
  code        text NOT NULL CHECK (code ~ '^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$'),
  name        text NOT NULL CHECK (length(name) BETWEEN 1 AND 200),
  attrs       jsonb NOT NULL DEFAULT '{}' CHECK (jsonb_typeof(attrs) = 'object'),
  active      boolean NOT NULL DEFAULT true,
  sort        int NOT NULL DEFAULT 0,
  updated_at  timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, list, code)
);

ALTER TABLE app.code_list_item ENABLE ROW LEVEL SECURITY;
ALTER TABLE app.code_list_item FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON app.code_list_item AS PERMISSIVE FOR ALL TO fv_app
  USING (org_id = (SELECT app.current_org())) WITH CHECK (org_id = (SELECT app.current_org()));
CREATE POLICY admin_cli ON app.code_list_item AS PERMISSIVE FOR ALL TO fv_owner USING (true) WITH CHECK (true);
GRANT SELECT, INSERT, UPDATE ON app.code_list_item TO fv_app;
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
