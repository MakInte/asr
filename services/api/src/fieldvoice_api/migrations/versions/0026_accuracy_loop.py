"""The accuracy loop (plan 2.4): transcript corrections, the boost list, weekly WER reports.

* `transcript_correction`: what a person says the worker actually said, against what speech recognition
  heard (`machine`), one per session; a later correction replaces the text. These pairs are the
  reference the word error rate is measured on, and where the boost list comes from.
* `boost_term`: phrases speech recognition should favour for this org (stt.py phrase boosting): words the
  engine kept getting wrong (`source = 'correction'`, rebuilt by the weekly job) and terms an admin adds
  (`manual`, kept).
* `accuracy_report`: the weekly figures per engine: sessions, reference words, errors, WER.

Revision ID: 0026
Revises: 0025
"""

from alembic import op

revision = "0026"
down_revision = "0025"
branch_labels = None
depends_on = None

SQL = r"""
CREATE TABLE app.transcript_correction (
  org_id        uuid NOT NULL,
  session_id    text NOT NULL,
  engine        text NOT NULL CHECK (length(engine) BETWEEN 1 AND 200),
  machine       text NOT NULL,
  corrected     text NOT NULL CHECK (length(corrected) <= 100000),
  corrected_by  uuid NOT NULL,
  created_at    timestamptz NOT NULL DEFAULT now(),
  updated_at    timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, session_id),
  FOREIGN KEY (org_id, session_id) REFERENCES app.session (org_id, id) ON DELETE CASCADE,
  FOREIGN KEY (org_id, corrected_by) REFERENCES app.app_user (org_id, id)
);
CREATE INDEX transcript_correction_time ON app.transcript_correction (org_id, updated_at);

CREATE TABLE app.boost_term (
  org_id      uuid NOT NULL REFERENCES app.org (id),
  term        text NOT NULL CHECK (length(term) BETWEEN 1 AND 100 AND term = lower(term)),
  weight      int NOT NULL DEFAULT 1 CHECK (weight >= 1),
  source      text NOT NULL CHECK (source IN ('correction', 'manual')),
  updated_at  timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, term)
);

CREATE TABLE app.accuracy_report (
  org_id        uuid NOT NULL REFERENCES app.org (id),
  id            text NOT NULL DEFAULT app.new_id('acc') CHECK (id ~ '^acc_[0-9a-f]{32}$'),
  period_start  timestamptz NOT NULL,
  period_end    timestamptz NOT NULL CHECK (period_end > period_start),
  engine        text NOT NULL,
  sessions      int NOT NULL CHECK (sessions >= 0),
  ref_words     int NOT NULL CHECK (ref_words >= 0),
  errors        int NOT NULL CHECK (errors >= 0),
  wer           double precision CHECK (wer >= 0),
  top_misses    jsonb NOT NULL DEFAULT '[]',
  created_at    timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, id),
  UNIQUE (org_id, period_start, engine)
);

DO $$
DECLARE t text;
BEGIN
  FOREACH t IN ARRAY ARRAY['transcript_correction', 'boost_term', 'accuracy_report'] LOOP
    EXECUTE format('ALTER TABLE app.%I ENABLE ROW LEVEL SECURITY', t);
    EXECUTE format('ALTER TABLE app.%I FORCE ROW LEVEL SECURITY', t);
    EXECUTE format('CREATE POLICY tenant_isolation ON app.%I AS PERMISSIVE FOR ALL TO fv_app '
                   'USING (org_id = (SELECT app.current_org())) WITH CHECK (org_id = (SELECT app.current_org()))', t);
    EXECUTE format('CREATE POLICY admin_cli ON app.%I AS PERMISSIVE FOR ALL TO fv_owner USING (true) WITH CHECK (true)', t);
  END LOOP;
END $$;

GRANT SELECT, INSERT, UPDATE ON app.transcript_correction TO fv_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON app.boost_term TO fv_app;
GRANT SELECT, INSERT, UPDATE ON app.accuracy_report TO fv_app;
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
