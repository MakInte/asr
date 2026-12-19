"""Break-glass access and retention (plan 5.5, SRV-SEC-6/7).

`app.break_glass`: a user asks for a role they lack, for a reason and a number of minutes; another admin
approves or denies it. An approved grant gives the role until `expires_at` (or a revocation) and every use is
an audit event (`breakglass.py`). The database refuses a request decided by its own requester.

`app.retention_rule`: per org and data type, how many days to keep (NULL: keep). With no row, the default in
`retention.py` applies (audio 90 days, 11 §7.1).
`app.legal_hold`: org, user, session or work order; while not released, retention deletes nothing under it.
`app.retention_run`: one deletion receipt per run and data type: counts, the cutoff and a SHA-256 over the
deleted items' keys and hashes. Append-only like the audit chain.

Retention keeps the evidence rows and deletes the content: `audio_chunk.deleted_at` and
`photo.content_deleted_at` say when the object went, so the hash and the manifest stay. The api can set those
two columns and nothing else in those tables; transcripts and trail points are deleted as rows.

Revision ID: 0035
Revises: 0034
"""

from alembic import op

revision = "0035"
down_revision = "0034"
branch_labels = None
depends_on = None

SQL = r"""
CREATE TABLE app.break_glass (
  org_id        uuid NOT NULL REFERENCES app.org (id),
  id            text NOT NULL CHECK (id ~ '^bg_[0-9a-f]{20}$'),
  requested_by  uuid NOT NULL,
  role          text NOT NULL CHECK (role IN ('field_worker', 'supervisor', 'admin', 'auditor')),
  reason        text NOT NULL CHECK (length(btrim(reason)) BETWEEN 10 AND 2000),
  minutes       integer NOT NULL CHECK (minutes BETWEEN 5 AND 240),
  requested_at  timestamptz NOT NULL DEFAULT now(),
  decided_by    uuid,
  decided_at    timestamptz,
  approved      boolean,
  decision_note text CHECK (length(decision_note) <= 2000),
  expires_at    timestamptz,
  revoked_by    uuid,
  revoked_at    timestamptz,
  closed_noted  boolean NOT NULL DEFAULT false,
  PRIMARY KEY (org_id, id),
  CHECK (decided_by IS DISTINCT FROM requested_by),
  CHECK ((approved IS NULL) = (decided_by IS NULL) AND (approved IS NULL) = (decided_at IS NULL)),
  CHECK ((expires_at IS NOT NULL) = (approved IS TRUE)),
  CHECK ((revoked_at IS NULL) = (revoked_by IS NULL)),
  CHECK (revoked_at IS NULL OR approved IS TRUE)
);
CREATE INDEX break_glass_live ON app.break_glass (org_id, requested_by, expires_at) WHERE revoked_at IS NULL;

CREATE TABLE app.retention_rule (
  org_id      uuid NOT NULL REFERENCES app.org (id),
  data_type   text NOT NULL CHECK (data_type IN ('audio', 'transcript', 'photo', 'trail')),
  days        integer CHECK (days BETWEEN 1 AND 36500),
  updated_by  uuid NOT NULL,
  updated_at  timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, data_type)
);

CREATE TABLE app.legal_hold (
  org_id          uuid NOT NULL REFERENCES app.org (id),
  id              text NOT NULL CHECK (id ~ '^lh_[0-9a-f]{20}$'),
  scope           text NOT NULL CHECK (scope IN ('org', 'user', 'session', 'work_order')),
  subject         text,
  reason          text NOT NULL CHECK (length(btrim(reason)) BETWEEN 3 AND 2000),
  set_by          uuid NOT NULL,
  set_at          timestamptz NOT NULL DEFAULT now(),
  released_by     uuid,
  released_at     timestamptz,
  release_reason  text CHECK (length(release_reason) <= 2000),
  PRIMARY KEY (org_id, id),
  CHECK ((scope = 'org') = (subject IS NULL)),
  CHECK ((released_at IS NULL) = (released_by IS NULL))
);
CREATE INDEX legal_hold_active ON app.legal_hold (org_id, scope) WHERE released_at IS NULL;

CREATE TABLE app.retention_run (
  org_id        uuid NOT NULL REFERENCES app.org (id),
  id            text NOT NULL CHECK (id ~ '^rr_[0-9a-f]{20}$'),
  data_type     text NOT NULL CHECK (data_type IN ('audio', 'transcript', 'photo', 'trail')),
  days          integer NOT NULL,
  cutoff        timestamptz NOT NULL,
  started_at    timestamptz NOT NULL,
  finished_at   timestamptz NOT NULL,
  deleted       integer NOT NULL CHECK (deleted >= 0),
  held          integer NOT NULL CHECK (held >= 0),
  failed        integer NOT NULL CHECK (failed >= 0),
  more          boolean NOT NULL,
  items_sha256  bytea NOT NULL CHECK (length(items_sha256) = 32),
  verified      boolean NOT NULL,
  detail        jsonb NOT NULL DEFAULT '{}',
  PRIMARY KEY (org_id, id)
);
CREATE INDEX retention_run_at ON app.retention_run (org_id, finished_at DESC);

ALTER TABLE app.audio_chunk ADD COLUMN deleted_at timestamptz;
ALTER TABLE app.photo ADD COLUMN content_deleted_at timestamptz;
CREATE INDEX audio_chunk_kept ON app.audio_chunk (org_id, received_at) WHERE deleted_at IS NULL;
CREATE INDEX photo_content_kept ON app.photo (org_id, created_at) WHERE content_deleted_at IS NULL;
"""

TENANT = r"""
ALTER TABLE app.{t} ENABLE ROW LEVEL SECURITY;
ALTER TABLE app.{t} FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON app.{t} AS PERMISSIVE FOR ALL TO fv_app
  USING (org_id = (SELECT app.current_org())) WITH CHECK (org_id = (SELECT app.current_org()));
CREATE POLICY admin_cli ON app.{t} AS PERMISSIVE FOR ALL TO fv_owner USING (true) WITH CHECK (true);
"""

GRANTS = r"""
GRANT SELECT, INSERT, UPDATE ON app.break_glass TO fv_app;
GRANT SELECT, INSERT, UPDATE ON app.retention_rule TO fv_app;
GRANT SELECT, INSERT, UPDATE ON app.legal_hold TO fv_app;
GRANT SELECT, INSERT ON app.retention_run TO fv_app;
CREATE TRIGGER append_only BEFORE UPDATE OR DELETE ON app.retention_run
  FOR EACH ROW EXECUTE FUNCTION app.refuse_change();
CREATE TRIGGER append_only_truncate BEFORE TRUNCATE ON app.retention_run
  FOR EACH STATEMENT EXECUTE FUNCTION app.refuse_change();
GRANT UPDATE (deleted_at) ON app.audio_chunk TO fv_app;
GRANT UPDATE (content_deleted_at) ON app.photo TO fv_app;
GRANT DELETE ON app.session_transcript, app.transcript_correction TO fv_app;
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)
    for t in ("break_glass", "retention_rule", "legal_hold", "retention_run"):
        op.execute(TENANT.format(t=t))
    op.execute(GRANTS)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
