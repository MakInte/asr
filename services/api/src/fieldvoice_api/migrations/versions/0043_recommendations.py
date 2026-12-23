"""Recommendations (Rscribe plan T7.19): `app.recommendation`, the hazards a work function is qualified for,
and the `dispatch_suggested` feed item.

* `recommendation` keeps every list the engine gave: who could take a fault (`candidates`) or who should be
  told about a report (`notify`). The api writes one each time it answers and never changes it, so "what did
  the system suggest, when" can be answered later; a dispatch message sent from a suggestion names it in
  `source_recommendation_id`. `subject_id` is the fault (`flt_`) or report (`rpt_`). `body` is the answer as
  the api returned it.
* `work_function.hazard_types`: the fault hazard types the function is qualified for (`*` for any). Empty:
  the org hasn't said, and the engine neither rewards nor penalises the match. Set by
  `fieldvoice-admin work-function-hazards`.
* The feed gains `dispatch_suggested`: "3 scouters could take this", posted by `fv:recommend` when a safety
  fault is filed. It only suggests; nothing is sent.

RLS: tenant only, and the api reads it only for `recommend.read` (console roles).

Revision ID: 0043
Revises: 0042
"""

from alembic import op

revision = "0043"
down_revision = "0042"
branch_labels = None
depends_on = None

FEED_TYPES = ("'report_submitted', 'transcript_verified', 'photo_added', 'fault_filed', 'fault_changed', "
              "'scouter_state', 'message_sent', 'message_delivered', 'message_spoken', 'message_acknowledged', "
              "'link_suggested', 'weather_alert', 'break_glass', 'dispatch_suggested'")

SQL = rf"""
CREATE TABLE app.recommendation (
  org_id      uuid NOT NULL,
  id          text NOT NULL DEFAULT app.new_id('rec') CHECK (id ~ '^rec_[0-9a-f]{{32}}$'),
  kind        text NOT NULL CHECK (kind IN ('candidates', 'notify')),
  subject_id  text NOT NULL CHECK (subject_id ~ '^(flt|rpt)_[0-9a-f]{{32}}$'),
  body        jsonb NOT NULL,
  created_by  uuid,
  created_at  timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, id),
  FOREIGN KEY (org_id, created_by) REFERENCES app.app_user (org_id, id)
);
CREATE INDEX recommendation_subject ON app.recommendation (org_id, subject_id, created_at DESC);

ALTER TABLE app.recommendation ENABLE ROW LEVEL SECURITY;
ALTER TABLE app.recommendation FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON app.recommendation AS PERMISSIVE FOR ALL TO fv_app
  USING (org_id = (SELECT app.current_org())) WITH CHECK (org_id = (SELECT app.current_org()));
CREATE POLICY admin_cli ON app.recommendation AS PERMISSIVE FOR ALL TO fv_owner USING (true) WITH CHECK (true);
GRANT SELECT, INSERT ON app.recommendation TO fv_app;

ALTER TABLE app.work_function ADD COLUMN hazard_types text[] NOT NULL DEFAULT '{{}}';

ALTER TABLE app.feed_item DROP CONSTRAINT feed_item_type_check;
ALTER TABLE app.feed_item ADD CONSTRAINT feed_item_type_check CHECK (type IN ({FEED_TYPES}));
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
