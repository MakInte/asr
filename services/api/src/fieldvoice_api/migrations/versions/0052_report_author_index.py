"""A user's latest report without reading every report: the attention list asks for each crew member's
(attention.py).

Revision ID: 0052
Revises: 0051
"""

from alembic import op

revision = "0052"
down_revision = "0051"
branch_labels = None
depends_on = None


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute("CREATE INDEX report_author ON app.report (org_id, user_id, created_at)")


def downgrade() -> None:
    raise NotImplementedError("forward-only")
