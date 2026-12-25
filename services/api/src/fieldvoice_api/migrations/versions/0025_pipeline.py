"""The speech pipeline's records (plan phase 2): `app.session_transcript` and `app.pipeline_run`.

* `session_transcript`: what speech recognition heard, one per session, before extraction. It is the input
  the extraction job reads (the two run on different queues, plan 0.2), and the "before" of the accuracy
  loop's transcript/correction pairs (plan 2.4).
* `pipeline_run`: one row per stage run: engine, audio length, wall time, outcome. The GPU sizing figures
  (plan 2.5) are read from here, from runs on the real hardware; nothing is claimed before.

Revision ID: 0025
Revises: 0024
"""

from alembic import op

revision = "0025"
down_revision = "0024"
branch_labels = None
depends_on = None

SQL = r"""
CREATE TABLE app.session_transcript (
  org_id      uuid NOT NULL,
  session_id  text NOT NULL,
  engine      text NOT NULL CHECK (length(engine) BETWEEN 1 AND 200),
  body        jsonb NOT NULL,                  -- review-bundle $defs/transcript
  text        text NOT NULL,
  hotwords    int NOT NULL DEFAULT 0 CHECK (hotwords >= 0),
  audio_ms    int NOT NULL CHECK (audio_ms >= 0),
  created_at  timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, session_id),
  FOREIGN KEY (org_id, session_id) REFERENCES app.session (org_id, id) ON DELETE CASCADE
);

CREATE TABLE app.pipeline_run (
  org_id       uuid NOT NULL,
  id           text NOT NULL DEFAULT app.new_id('run') CHECK (id ~ '^run_[0-9a-f]{32}$'),
  session_id   text NOT NULL,
  stage        text NOT NULL CHECK (stage IN ('stt', 'extract')),
  engine       text NOT NULL CHECK (length(engine) BETWEEN 1 AND 200),
  audio_ms     int CHECK (audio_ms >= 0),
  elapsed_ms   int NOT NULL CHECK (elapsed_ms >= 0),
  ok           boolean NOT NULL,
  error        text CHECK (length(error) <= 2000),
  created_at   timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, id),
  FOREIGN KEY (org_id, session_id) REFERENCES app.session (org_id, id) ON DELETE CASCADE
);
CREATE INDEX pipeline_run_time ON app.pipeline_run (org_id, stage, created_at DESC);
CREATE INDEX pipeline_run_session ON app.pipeline_run (org_id, session_id);

DO $$
DECLARE t text;
BEGIN
  FOREACH t IN ARRAY ARRAY['session_transcript', 'pipeline_run'] LOOP
    EXECUTE format('ALTER TABLE app.%I ENABLE ROW LEVEL SECURITY', t);
    EXECUTE format('ALTER TABLE app.%I FORCE ROW LEVEL SECURITY', t);
    EXECUTE format('CREATE POLICY tenant_isolation ON app.%I AS PERMISSIVE FOR ALL TO fv_app '
                   'USING (org_id = (SELECT app.current_org())) WITH CHECK (org_id = (SELECT app.current_org()))', t);
    EXECUTE format('CREATE POLICY admin_cli ON app.%I AS PERMISSIVE FOR ALL TO fv_owner USING (true) WITH CHECK (true)', t);
  END LOOP;
END $$;

GRANT SELECT, INSERT, UPDATE ON app.session_transcript TO fv_app;
GRANT SELECT, INSERT ON app.pipeline_run TO fv_app;
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
