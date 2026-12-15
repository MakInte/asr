"""${message}

Revision ID: ${up_revision}
Revises: ${down_revision | comma,n}
"""

from alembic import op

revision = ${repr(up_revision)}
down_revision = ${repr(down_revision)}
branch_labels = None
depends_on = None


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    # New tenant tables: re-run versions/0001_initial.py's RLS_LOOP (tests fail if you forget).


def downgrade() -> None:
    raise NotImplementedError("forward-only")
