"""The dispatcher role (Rscribe plan T7.35): break-glass may grant it.

`dispatcher` sits between field_worker and supervisor (auth.KNOWN_ROLES, access.PERMISSIONS). Roles come
from the token, so the only stored list of them is `app.break_glass.role`'s CHECK. Widening it is expand-only:
every row the old check allowed, the new one allows too.

Revision ID: 0038
Revises: 0037
"""

from alembic import op

revision = "0038"
down_revision = "0037"
branch_labels = None
depends_on = None

SQL = r"""
ALTER TABLE app.break_glass DROP CONSTRAINT break_glass_role_check;
ALTER TABLE app.break_glass ADD CONSTRAINT break_glass_role_check
  CHECK (role IN ('field_worker', 'dispatcher', 'supervisor', 'admin', 'auditor'));
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
