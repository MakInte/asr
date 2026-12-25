"""Local audit anchoring (plan 5.4, SRV-SEC-5): checkpoints, daily anchor files, the SIEM cursor.

`app.audit_checkpoint`: every 15 minutes, per org, the audit chain's head and the Merkle root (RFC 6962)
of the event hashes since the last checkpoint, chained to the checkpoint before by hash, with an RFC 3161
time-stamp token from the local TSA over the checkpoint's hash (`anchoring.py`, `tsa.py`).

`app.audit_anchor_file`: one file a day per org: that day's checkpoints, signed (JWS) with the org's
receipt key, for the records officer to keep outside the appliance (download or internal email). A rewrite
of past events then disagrees with a file the rewriter can't reach.

Both are append-only like `app.audit_event` (a trigger refuses UPDATE, DELETE and TRUNCATE for everyone).
`app.siem_cursor` is how far the syslog push has sent each org's events.

Revision ID: 0034
Revises: 0033
"""

from alembic import op

revision = "0034"
down_revision = "0033"
branch_labels = None
depends_on = None

SQL = r"""
CREATE TABLE app.audit_checkpoint (
  org_id       uuid NOT NULL REFERENCES app.org (id),
  seq          bigint NOT NULL CHECK (seq >= 1),
  first_seq    bigint NOT NULL CHECK (first_seq >= 1),
  last_seq     bigint NOT NULL,
  head_hash    bytea NOT NULL CHECK (length(head_hash) = 32),
  merkle_root  bytea NOT NULL CHECK (length(merkle_root) = 32),
  prev_hash    bytea NOT NULL CHECK (length(prev_hash) = 32),
  hash         bytea NOT NULL CHECK (length(hash) = 32),
  at           timestamptz NOT NULL,
  tst          bytea,
  PRIMARY KEY (org_id, seq),
  UNIQUE (org_id, last_seq),
  CHECK (last_seq >= first_seq)
);
CREATE INDEX audit_checkpoint_at ON app.audit_checkpoint (org_id, at);

CREATE TABLE app.audit_anchor_file (
  org_id       uuid NOT NULL REFERENCES app.org (id),
  day          date NOT NULL,
  jws          text NOT NULL,
  checkpoints  integer NOT NULL CHECK (checkpoints >= 0),
  at           timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, day)
);

CREATE TABLE app.siem_cursor (
  org_id    uuid NOT NULL PRIMARY KEY REFERENCES app.org (id),
  last_seq  bigint NOT NULL CHECK (last_seq >= 0),
  at        timestamptz NOT NULL DEFAULT now()
);

CREATE FUNCTION app.refuse_change() RETURNS trigger LANGUAGE plpgsql AS
$$ BEGIN RAISE EXCEPTION 'app.% is append-only', TG_TABLE_NAME USING ERRCODE = 'insufficient_privilege'; END $$;
"""

TENANT = r"""
ALTER TABLE app.{t} ENABLE ROW LEVEL SECURITY;
ALTER TABLE app.{t} FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON app.{t} AS PERMISSIVE FOR ALL TO fv_app
  USING (org_id = (SELECT app.current_org())) WITH CHECK (org_id = (SELECT app.current_org()));
CREATE POLICY admin_cli ON app.{t} AS PERMISSIVE FOR ALL TO fv_owner USING (true) WITH CHECK (true);
"""

APPEND_ONLY = r"""
CREATE TRIGGER append_only BEFORE UPDATE OR DELETE ON app.{t} FOR EACH ROW EXECUTE FUNCTION app.refuse_change();
CREATE TRIGGER append_only_truncate BEFORE TRUNCATE ON app.{t}
  FOR EACH STATEMENT EXECUTE FUNCTION app.refuse_change();
GRANT SELECT, INSERT ON app.{t} TO fv_app;
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)
    for t in ("audit_checkpoint", "audit_anchor_file", "siem_cursor"):
        op.execute(TENANT.format(t=t))
    for t in ("audit_checkpoint", "audit_anchor_file"):
        op.execute(APPEND_ONLY.format(t=t))
    op.execute("GRANT SELECT, INSERT, UPDATE ON app.siem_cursor TO fv_app")


def downgrade() -> None:
    raise NotImplementedError("forward-only")
