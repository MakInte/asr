"""Event parts the signed manifest disowns.

`app.session_events_part` stays append-only, with one exception: once a session has its signed manifest
and is still receiving, its stored parts can be deleted. Finalize does that when the parts don't join
into the manifest's `files.events`, or when there are more of them than the manifest declares: someone
holding the upload token sent a part before the phone did, which used to block the session for good.
`app.session.event_resets` counts those resets, so a phone whose own parts never match is told so
(409 `events_digest_mismatch`) instead of being asked for them forever.

Revision ID: 0013
Revises: 0012
"""

from alembic import op

revision = "0013"
down_revision = "0012"
branch_labels = None
depends_on = None

SQL = r"""
ALTER TABLE app.session ADD COLUMN event_resets smallint NOT NULL DEFAULT 0;
GRANT DELETE ON app.session_events_part TO fv_app;
CREATE POLICY only_disowned_event_parts ON app.session_events_part AS RESTRICTIVE FOR DELETE TO fv_app
  USING (EXISTS (
    SELECT 1 FROM app.session s
    WHERE s.org_id = session_events_part.org_id AND s.id = session_events_part.session_id
      AND s.state = 'receiving' AND s.manifest IS NOT NULL));
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
