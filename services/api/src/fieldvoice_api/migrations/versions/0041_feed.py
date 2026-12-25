"""The live data feed (Rscribe plan T7.14): `app.feed_item` and `app.feed_filter`.

`feed_item` is one row per thing a dispatcher should see go by: a report submitted, a transcript checked, a
photo added, a fault filed or moved, a scouter's change of state (throttled as the dashboard event is), a
weather alert, a break-glass request or decision, and later dispatch messages (T7.16) and suggested links. It
is written in the same transaction as the change it mirrors. Its `seq` is the seq of the dashboard `feed`
event written with it (events.emit), so items of an org commit in `seq` order (the org's event head row is
locked until commit) and a stream can resume after an item as it resumes after an event.

The item carries what the console shows without another fetch: a headline, a severity, where (`geom`: a
point, or an area for a weather alert), whom it is about (`user_id`) and the ids it refers to (`refs`).

RLS: tenant, and the territory rule of reports and faults (migration 0018): a user restricted to some
territories sees an item only when it lies in one of them, or is about themself. An item with no place
(a break-glass request, a scouter with no known position) is not shown to a restricted user.

Append-only for the api, as `scouter_state_event`: a scouter-state item holds a position, so retention deletes
those with the trail rule (retention.py); its `FOR UPDATE` lock needs the UPDATE grant, which a policy turns
into "lock only".

`feed_filter` is a user's saved filter: a name and a rule (types, minimum severity, bounding box, users, text).
Each user sees and changes only their own; a system context (no user) sees all.

Revision ID: 0041
Revises: 0040
"""

from alembic import op

revision = "0041"
down_revision = "0040"
branch_labels = None
depends_on = None

TYPES = ("'report_submitted', 'transcript_verified', 'photo_added', 'fault_filed', 'fault_changed', "
         "'scouter_state', 'message_sent', 'message_acknowledged', 'link_suggested', 'weather_alert', "
         "'break_glass'")

SQL = rf"""
CREATE TABLE app.feed_item (
  org_id     uuid NOT NULL,
  seq        bigint NOT NULL,
  at         timestamptz NOT NULL DEFAULT now(),
  type       text NOT NULL CHECK (type IN ({TYPES})),
  severity   text CHECK (severity IN ('info', 'low', 'medium', 'high', 'critical')),
  geom       geography(Geometry, 4326),
  user_id    uuid,
  refs       jsonb NOT NULL DEFAULT '{{}}' CHECK (jsonb_typeof(refs) = 'object'),
  headline   text NOT NULL CHECK (length(headline) BETWEEN 1 AND 300),
  body       jsonb NOT NULL DEFAULT '{{}}' CHECK (jsonb_typeof(body) = 'object'),
  PRIMARY KEY (org_id, seq),
  FOREIGN KEY (org_id, user_id) REFERENCES app.app_user (org_id, id)
);
CREATE INDEX feed_item_type ON app.feed_item (org_id, type, seq);
CREATE INDEX feed_item_user ON app.feed_item (org_id, user_id, seq);
CREATE INDEX feed_item_at ON app.feed_item (org_id, at);
CREATE INDEX feed_item_geom ON app.feed_item USING gist (geom);

CREATE TABLE app.feed_filter (
  org_id      uuid NOT NULL,
  id          text NOT NULL DEFAULT app.new_id('ff') CHECK (id ~ '^ff_[0-9a-f]{{32}}$'),
  user_id     uuid NOT NULL,
  name        text NOT NULL CHECK (length(name) BETWEEN 1 AND 100),
  rule        jsonb NOT NULL CHECK (jsonb_typeof(rule) = 'object'),
  created_at  timestamptz NOT NULL DEFAULT now(),
  updated_at  timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, id),
  UNIQUE (org_id, user_id, name),
  FOREIGN KEY (org_id, user_id) REFERENCES app.app_user (org_id, id)
);

ALTER TABLE app.feed_item ENABLE ROW LEVEL SECURITY;
ALTER TABLE app.feed_item FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON app.feed_item AS PERMISSIVE FOR ALL TO fv_app
  USING (org_id = (SELECT app.current_org())) WITH CHECK (org_id = (SELECT app.current_org()));
CREATE POLICY admin_cli ON app.feed_item AS PERMISSIVE FOR ALL TO fv_owner USING (true) WITH CHECK (true);
CREATE POLICY territory ON app.feed_item AS RESTRICTIVE FOR SELECT TO fv_app
  USING (user_id = (SELECT app.current_user_id()) OR app.in_my_territory(geom));
CREATE POLICY append_only ON app.feed_item AS RESTRICTIVE FOR UPDATE TO fv_app
  USING (true) WITH CHECK (false);
GRANT SELECT, INSERT, UPDATE, DELETE ON app.feed_item TO fv_app;

ALTER TABLE app.feed_filter ENABLE ROW LEVEL SECURITY;
ALTER TABLE app.feed_filter FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON app.feed_filter AS PERMISSIVE FOR ALL TO fv_app
  USING (org_id = (SELECT app.current_org())) WITH CHECK (org_id = (SELECT app.current_org()));
CREATE POLICY admin_cli ON app.feed_filter AS PERMISSIVE FOR ALL TO fv_owner USING (true) WITH CHECK (true);
-- A user's own only; a system context (no user, as in_my_territory, 0018) sees all.
CREATE POLICY own_filters ON app.feed_filter AS RESTRICTIVE FOR ALL TO fv_app
  USING ((SELECT app.current_user_id()) IS NULL OR user_id = (SELECT app.current_user_id()))
  WITH CHECK ((SELECT app.current_user_id()) IS NULL OR user_id = (SELECT app.current_user_id()));
GRANT SELECT, INSERT, UPDATE, DELETE ON app.feed_filter TO fv_app;
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
