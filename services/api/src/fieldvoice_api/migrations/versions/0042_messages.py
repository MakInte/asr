"""Dispatch messages to scouters (Rscribe plan T7.16): `app.dispatch_message` and `app.message_receipt`.

A dispatcher or supervisor sends a short text to scouters, by name or to a crew; the phones speak it (T7.17)
and report back. Messages are evidence (who told whom what, and when), so:

* `dispatch_message` is append-only for the api. `to_users` is the recipients as resolved when it was sent (a
  crew is expanded to its current members then; `crew_id` records that it went to a crew). `text_sha256` is
  in the audit chain's `message.sent` record, so a pack can show the text is what was sent.
* `message_receipt` is one row per recipient, made with the message. The recipient's phone fills in
  `delivered_at`, `spoken_at` and `acknowledged_at` (each once, first report wins), and may add a short
  `reply`. Nothing else changes, and a receipt is never deleted by the api.

Idempotency: a sender's `Idempotency-Key` is unique per sender; a replay with the same body returns the
message, another body under the same key is refused (`request_sha256`).

RLS: tenant; a field worker sees only messages sent to them (or by them) and only their own receipts, and may
change only their own receipt. Console roles see all of the org's. There is no territory rule: a message is
addressed to people, not to a place.

The feed gains `message_delivered` and `message_spoken` items (the plan's "sent, delivered, spoken and
acknowledged"; `message_sent` and `message_acknowledged` were already allowed, migration 0041).

Revision ID: 0042
Revises: 0041
"""

from alembic import op

revision = "0042"
down_revision = "0041"
branch_labels = None
depends_on = None

FEED_TYPES = ("'report_submitted', 'transcript_verified', 'photo_added', 'fault_filed', 'fault_changed', "
              "'scouter_state', 'message_sent', 'message_delivered', 'message_spoken', 'message_acknowledged', "
              "'link_suggested', 'weather_alert', 'break_glass'")

# A field worker (without a console role) sees only what is theirs.
CONSOLE = ("NOT app.has_role('field_worker') OR app.has_role('dispatcher') OR app.has_role('supervisor') "
           "OR app.has_role('admin') OR app.has_role('auditor')")

SQL = rf"""
CREATE TABLE app.dispatch_message (
  org_id                    uuid NOT NULL,
  id                        text NOT NULL DEFAULT app.new_id('msg') CHECK (id ~ '^msg_[0-9a-f]{{32}}$'),
  from_user                 uuid NOT NULL,
  to_users                  uuid[] NOT NULL CHECK (cardinality(to_users) BETWEEN 1 AND 200),
  crew_id                   text,
  text                      text NOT NULL CHECK (length(text) BETWEEN 1 AND 500),
  text_sha256               bytea NOT NULL CHECK (length(text_sha256) = 32),
  priority                  text NOT NULL DEFAULT 'normal' CHECK (priority IN ('normal', 'urgent')),
  ref_flag_id               text,
  ref_report_id             text,
  ref_work_order_id         text,
  source_recommendation_id  text CHECK (source_recommendation_id ~ '^[A-Za-z0-9_-]{{1,64}}$'),
  expires_at                timestamptz,
  idempotency_key           text CHECK (length(idempotency_key) BETWEEN 1 AND 64),
  request_sha256            bytea CHECK (length(request_sha256) = 32),
  created_at                timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, id),
  FOREIGN KEY (org_id, from_user) REFERENCES app.app_user (org_id, id),
  FOREIGN KEY (org_id, crew_id) REFERENCES app.crew (org_id, id),
  FOREIGN KEY (org_id, ref_flag_id) REFERENCES app.hazard_flag (org_id, id),
  FOREIGN KEY (org_id, ref_report_id) REFERENCES app.report (org_id, id),
  FOREIGN KEY (org_id, ref_work_order_id) REFERENCES app.work_order (org_id, id),
  CHECK (expires_at IS NULL OR expires_at > created_at),
  CHECK ((idempotency_key IS NULL) = (request_sha256 IS NULL))
);
CREATE UNIQUE INDEX dispatch_message_idem ON app.dispatch_message (org_id, from_user, idempotency_key)
  WHERE idempotency_key IS NOT NULL;
CREATE INDEX dispatch_message_to ON app.dispatch_message USING gin (to_users);
CREATE INDEX dispatch_message_from ON app.dispatch_message (org_id, from_user, id);
CREATE INDEX dispatch_message_flag ON app.dispatch_message (org_id, ref_flag_id) WHERE ref_flag_id IS NOT NULL;
CREATE INDEX dispatch_message_report ON app.dispatch_message (org_id, ref_report_id)
  WHERE ref_report_id IS NOT NULL;
CREATE INDEX dispatch_message_wo ON app.dispatch_message (org_id, ref_work_order_id)
  WHERE ref_work_order_id IS NOT NULL;

CREATE TABLE app.message_receipt (
  org_id           uuid NOT NULL,
  message_id       text NOT NULL,
  user_id          uuid NOT NULL,
  device_id        uuid,
  delivered_at     timestamptz,
  spoken_at        timestamptz,
  acknowledged_at  timestamptz,
  ack_via          text CHECK (ack_via IN ('voice', 'button')),
  reply            text CHECK (length(reply) BETWEEN 1 AND 500),
  updated_at       timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, message_id, user_id),
  FOREIGN KEY (org_id, message_id) REFERENCES app.dispatch_message (org_id, id),
  FOREIGN KEY (org_id, user_id) REFERENCES app.app_user (org_id, id),
  CHECK ((ack_via IS NULL) = (acknowledged_at IS NULL)),
  CHECK (reply IS NULL OR acknowledged_at IS NOT NULL)
);
CREATE INDEX message_receipt_user ON app.message_receipt (org_id, user_id, message_id);

ALTER TABLE app.dispatch_message ENABLE ROW LEVEL SECURITY;
ALTER TABLE app.dispatch_message FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON app.dispatch_message AS PERMISSIVE FOR ALL TO fv_app
  USING (org_id = (SELECT app.current_org())) WITH CHECK (org_id = (SELECT app.current_org()));
CREATE POLICY admin_cli ON app.dispatch_message AS PERMISSIVE FOR ALL TO fv_owner USING (true) WITH CHECK (true);
CREATE POLICY fw_own_messages ON app.dispatch_message AS RESTRICTIVE FOR SELECT TO fv_app
  USING ({CONSOLE} OR (SELECT app.current_user_id()) IS NULL
         OR (SELECT app.current_user_id()) = ANY (to_users) OR from_user = (SELECT app.current_user_id()));
GRANT SELECT, INSERT ON app.dispatch_message TO fv_app;

ALTER TABLE app.message_receipt ENABLE ROW LEVEL SECURITY;
ALTER TABLE app.message_receipt FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON app.message_receipt AS PERMISSIVE FOR ALL TO fv_app
  USING (org_id = (SELECT app.current_org())) WITH CHECK (org_id = (SELECT app.current_org()));
CREATE POLICY admin_cli ON app.message_receipt AS PERMISSIVE FOR ALL TO fv_owner USING (true) WITH CHECK (true);
CREATE POLICY fw_own_receipts ON app.message_receipt AS RESTRICTIVE FOR SELECT TO fv_app
  USING ({CONSOLE} OR (SELECT app.current_user_id()) IS NULL OR user_id = (SELECT app.current_user_id()));
-- Only the recipient (or a system context) fills in a receipt.
CREATE POLICY own_receipt_updates ON app.message_receipt AS RESTRICTIVE FOR UPDATE TO fv_app
  USING ((SELECT app.current_user_id()) IS NULL OR user_id = (SELECT app.current_user_id()))
  WITH CHECK ((SELECT app.current_user_id()) IS NULL OR user_id = (SELECT app.current_user_id()));
GRANT SELECT, INSERT, UPDATE ON app.message_receipt TO fv_app;

ALTER TABLE app.feed_item DROP CONSTRAINT feed_item_type_check;
ALTER TABLE app.feed_item ADD CONSTRAINT feed_item_type_check CHECK (type IN ({FEED_TYPES}));
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
