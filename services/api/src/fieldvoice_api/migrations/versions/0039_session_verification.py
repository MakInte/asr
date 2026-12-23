"""The scouter checks the transcript before extraction (Rscribe plan T7.5): `app.session_verification`.

One row per session that waits for, or got, the scouter's check:

* made by `fv:transcribe` when the transcript is stored. A normal session then waits with `state =
  'processing', stage = 'verify'` until `due_at`; an urgent one is extracted at once and `due_at` is NULL
  (checked afterwards). Sessions of an org that turned `verify_required` off get no row.
* completed by `POST /sessions/{sid}/submit` (`mode = 'scouter'`, or `'urgent_after'` for an urgent session
  already extracted), or by `fv:verify_timeout` at `due_at` (`'timeout'`: extracted from the raw text and
  marked unverified). `mode` and `submitted_at` are set together, once.

The wait is a pipeline *stage*, not a new `app.session_state` value: the previous release's api, which runs
on this schema during an upgrade (test_migration_rules), shows an unknown state as `failed` ("couldn't
process") but passes an unknown stage through, so a waiting session reads as `processing`. And an enum value
added here could not be used by a later migration in the same run (one transaction, env.py).

`verified_body` is the transcript with the scouter's word edits applied (review-bundle `$defs/transcript`,
kind `human`); extraction reads `verified_text`. `user_id` is the session's worker, for the field-worker
policy, as on `app.report`.

Revision ID: 0039
Revises: 0038
"""

from alembic import op

revision = "0039"
down_revision = "0038"
branch_labels = None
depends_on = None

SQL = r"""
CREATE TABLE app.session_verification (
  org_id           uuid NOT NULL,
  session_id       text NOT NULL,
  user_id          uuid NOT NULL,
  due_at           timestamptz,
  mode             text CHECK (mode IN ('scouter', 'timeout', 'urgent_after')),
  verified_text    text CHECK (length(verified_text) <= 100000),
  verified_body    jsonb CHECK (verified_body IS NULL OR jsonb_typeof(verified_body) = 'object'),
  word_edits       jsonb NOT NULL DEFAULT '[]' CHECK (jsonb_typeof(word_edits) = 'array'),
  photo_ids        text[] NOT NULL DEFAULT '{}',
  submitted_at     timestamptz,
  submitted_by     uuid,
  idempotency_key  text CHECK (length(idempotency_key) <= 64),
  request_sha256   bytea CHECK (length(request_sha256) = 32),
  created_at       timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, session_id),
  FOREIGN KEY (org_id, session_id) REFERENCES app.session (org_id, id) ON DELETE CASCADE,
  FOREIGN KEY (org_id, user_id) REFERENCES app.app_user (org_id, id),
  FOREIGN KEY (org_id, submitted_by) REFERENCES app.app_user (org_id, id),
  CHECK ((mode IS NULL) = (submitted_at IS NULL)),
  CHECK (mode IS NULL OR mode = 'timeout'
         OR (verified_text IS NOT NULL AND submitted_by IS NOT NULL AND request_sha256 IS NOT NULL))
);
CREATE INDEX session_verification_due ON app.session_verification (org_id, due_at) WHERE submitted_at IS NULL;

ALTER TABLE app.session_verification ENABLE ROW LEVEL SECURITY;
ALTER TABLE app.session_verification FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON app.session_verification AS PERMISSIVE FOR ALL TO fv_app
  USING (org_id = (SELECT app.current_org())) WITH CHECK (org_id = (SELECT app.current_org()));
CREATE POLICY admin_cli ON app.session_verification AS PERMISSIVE FOR ALL TO fv_owner USING (true) WITH CHECK (true);
-- Field workers see only their own (as fw_own_sessions; 09 §3.4).
CREATE POLICY fw_own_verifications ON app.session_verification AS RESTRICTIVE FOR SELECT TO fv_app
  USING (NOT app.has_role('field_worker') OR app.has_role('supervisor') OR app.has_role('auditor')
         OR user_id = (SELECT app.current_user_id()));

GRANT SELECT, INSERT, UPDATE ON app.session_verification TO fv_app;
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
