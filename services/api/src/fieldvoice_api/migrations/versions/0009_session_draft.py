"""The phone's on-device draft transcript (plan 13 T5.17).

`app.session_draft`: one `draft.json` per session, as the phone sent it (object store) plus what the
review and the evals need to find it. It is a preview from a small model: nothing in the pipeline reads
it for extraction; the server transcribes the audio itself.

Revision ID: 0009
Revises: 0008
"""

from alembic import op

revision = "0009"
down_revision = "0008"
branch_labels = None
depends_on = None

SQL = r"""
CREATE TABLE app.session_draft (
  org_id      uuid NOT NULL,
  session_id  text NOT NULL,
  object_key  text NOT NULL,
  sha256      bytea NOT NULL CHECK (length(sha256) = 32),
  bytes       int NOT NULL,
  engine      text NOT NULL,
  model_id    text NOT NULL,
  n_words     int NOT NULL,
  audio_ms    bigint NOT NULL,
  received_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, session_id),
  FOREIGN KEY (org_id, session_id) REFERENCES app.session (org_id, id) ON DELETE CASCADE
);
ALTER TABLE app.session_draft ENABLE ROW LEVEL SECURITY;
ALTER TABLE app.session_draft FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON app.session_draft AS PERMISSIVE FOR ALL TO fv_app
  USING (org_id = (SELECT app.current_org())) WITH CHECK (org_id = (SELECT app.current_org()));
GRANT SELECT, INSERT, UPDATE, DELETE ON app.session_draft TO fv_app;
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
