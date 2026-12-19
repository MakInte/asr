"""A material's unit cost, when the utility gives one (plan 5.2: the storm summary's costs where known).

Optional: a catalogue without costs still works, and the summary lists the lines it couldn't price
rather than counting them as free. US dollars (the pilot is US only).

Revision ID: 0032
Revises: 0031
"""

from alembic import op

revision = "0032"
down_revision = "0031"
branch_labels = None
depends_on = None

SQL = r"""
ALTER TABLE app.material_item ADD COLUMN unit_cost numeric(12, 2) CHECK (unit_cost >= 0);
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
