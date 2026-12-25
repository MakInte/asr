"""Sign-off corrections (plan 3.5): a sign-off is never changed; a correction is a new sign-off that
`supersedes` the old one, at most one each, so the chain is linear and the newest is the one in force.
Sign-offs must also say where they were signed.

Revision ID: 0029
Revises: 0028
"""

from alembic import op

revision = "0029"
down_revision = "0028"
branch_labels = None
depends_on = None

SQL = r"""
ALTER TABLE app.sign_off
  ADD COLUMN supersedes text,
  ADD FOREIGN KEY (org_id, supersedes) REFERENCES app.sign_off (org_id, id);
CREATE UNIQUE INDEX sign_off_supersedes ON app.sign_off (org_id, supersedes) WHERE supersedes IS NOT NULL;
CREATE INDEX sign_off_flag ON app.sign_off (org_id, flag_id) WHERE flag_id IS NOT NULL;
CREATE INDEX sign_off_work_order ON app.sign_off (org_id, work_order_id) WHERE work_order_id IS NOT NULL;
ALTER TABLE app.sign_off ADD CONSTRAINT sign_off_where CHECK (geom IS NOT NULL) NOT VALID;
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
