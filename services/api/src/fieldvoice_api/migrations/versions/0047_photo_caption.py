"""Photo captions (Rscribe plan T7.28): `app.photo_caption`, and the `photo_captioned` feed item.

One row per photo: the vision model's short caption, its tags (`equipment` visible, `damage` visible) and the
model's name. Machine-made: nothing reads it to rate a fault or report. `search` is the caption and the tags
as an English text-search vector (written by captions.py), for `GET /photos/search`. It describes the
photo, so retention deletes it with the photo's file (retention.py), and the feed items that quote it.

RLS: tenant only; who may see a photo (its fault's or Session's visibility) is checked by the queries that
read captions with their photos.

Revision ID: 0047
Revises: 0046
"""

from alembic import op

revision = "0047"
down_revision = "0046"
branch_labels = None
depends_on = None

FEED_TYPES = ("'report_submitted', 'transcript_verified', 'photo_added', 'photo_captioned', 'fault_filed', "
              "'fault_changed', 'scouter_state', 'message_sent', 'message_delivered', 'message_spoken', "
              "'message_acknowledged', 'link_suggested', 'weather_alert', 'break_glass', 'dispatch_suggested'")

SQL = rf"""
CREATE TABLE app.photo_caption (
  org_id      uuid NOT NULL,
  photo_id    text NOT NULL,
  text        text NOT NULL CHECK (char_length(text) BETWEEN 1 AND 200),
  equipment   text[] NOT NULL DEFAULT '{{}}' CHECK (cardinality(equipment) <= 8),
  damage      text[] NOT NULL CHECK (cardinality(damage) BETWEEN 1 AND 8),
  model       text NOT NULL CHECK (char_length(model) BETWEEN 1 AND 120),
  search      tsvector NOT NULL,
  created_at  timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, photo_id),
  FOREIGN KEY (org_id, photo_id) REFERENCES app.photo (org_id, id)
);
CREATE INDEX photo_caption_search ON app.photo_caption USING gin (search);

ALTER TABLE app.photo_caption ENABLE ROW LEVEL SECURITY;
ALTER TABLE app.photo_caption FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON app.photo_caption AS PERMISSIVE FOR ALL TO fv_app
  USING (org_id = (SELECT app.current_org())) WITH CHECK (org_id = (SELECT app.current_org()));
CREATE POLICY admin_cli ON app.photo_caption AS PERMISSIVE FOR ALL TO fv_owner USING (true) WITH CHECK (true);
GRANT SELECT, INSERT, UPDATE, DELETE ON app.photo_caption TO fv_app;

ALTER TABLE app.feed_item DROP CONSTRAINT feed_item_type_check;
ALTER TABLE app.feed_item ADD CONSTRAINT feed_item_type_check CHECK (type IN ({FEED_TYPES}));
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
