"""Photos (plan 3.4, APP-PHO-1..4).

* `photo`: one image a phone took, linked to a fault, a Session or both. The bytes are AES-256-GCM
  encrypted by the api before they reach the object store (`object_key`, `key_version`); `sha256` and
  `size` are of the plaintext the phone signed.
* Time and place (`taken_at`, `geom`, `acc_m`) come from the phone's signed manifest (`manifest`,
  `manifest_jws`, verified against the device's enrolled key), never from the file's EXIF.
* `kind`: before, after or during work. An after photo may name the before photo it pairs with
  (`pair_of`, same fault).
* `layer`: a photo, or a drawing (a PNG the worker drew) on top of one (`drawing_of`). Drawings are a
  separate layer: the photo itself is never changed.
* `trail_check`: whether the manifest's place agrees with the device's own location trail at that time
  (`match`, `mismatch`, `no_trail`), and `trail_distance_m`. A mismatch is shown, not refused: the
  trail may be sparse.

Field workers see photos of faults (as they see the faults) and their own Session photos.

Revision ID: 0028
Revises: 0027
"""

from alembic import op

revision = "0028"
down_revision = "0027"
branch_labels = None
depends_on = None

SQL = r"""
CREATE TABLE app.photo (
  org_id            uuid NOT NULL REFERENCES app.org (id),
  id                text NOT NULL CHECK (id ~ '^[0-9A-HJKMNP-TV-Z]{26}$'),   -- the phone's ULID
  flag_id           text,
  session_id        text,
  kind              text NOT NULL CHECK (kind IN ('before', 'after', 'during')),
  layer             text NOT NULL DEFAULT 'photo' CHECK (layer IN ('photo', 'drawing')),
  pair_of           text,
  drawing_of        text,
  object_key        text NOT NULL,
  key_version       int NOT NULL CHECK (key_version >= 1),
  sha256            bytea NOT NULL CHECK (length(sha256) = 32),
  size              int NOT NULL CHECK (size > 0),
  content_type      text NOT NULL CHECK (content_type IN ('image/jpeg', 'image/png', 'image/webp')),
  taken_at          timestamptz NOT NULL,
  geom              geography(Point, 4326) NOT NULL,
  acc_m             real CHECK (acc_m >= 0),
  device_id         uuid NOT NULL,
  uploaded_by       uuid NOT NULL,
  manifest          jsonb NOT NULL CHECK (jsonb_typeof(manifest) = 'object'),
  manifest_jws      text NOT NULL,
  trail_check       text NOT NULL CHECK (trail_check IN ('match', 'mismatch', 'no_trail')),
  trail_distance_m  real,
  created_at        timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, id),
  FOREIGN KEY (org_id, flag_id) REFERENCES app.hazard_flag (org_id, id),
  FOREIGN KEY (org_id, session_id) REFERENCES app.session (org_id, id),
  FOREIGN KEY (org_id, pair_of) REFERENCES app.photo (org_id, id),
  FOREIGN KEY (org_id, drawing_of) REFERENCES app.photo (org_id, id),
  FOREIGN KEY (org_id, device_id) REFERENCES app.device (org_id, id),
  FOREIGN KEY (org_id, uploaded_by) REFERENCES app.app_user (org_id, id),
  CHECK (flag_id IS NOT NULL OR session_id IS NOT NULL),
  CHECK ((layer = 'drawing') = (drawing_of IS NOT NULL)),
  CHECK (layer = 'photo' OR content_type = 'image/png'),
  CHECK (pair_of IS NULL OR (kind = 'after' AND layer = 'photo'))
);
CREATE INDEX photo_flag ON app.photo (org_id, flag_id) WHERE flag_id IS NOT NULL;
CREATE INDEX photo_session ON app.photo (org_id, session_id) WHERE session_id IS NOT NULL;

ALTER TABLE app.photo ENABLE ROW LEVEL SECURITY;
ALTER TABLE app.photo FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON app.photo AS PERMISSIVE FOR ALL TO fv_app
  USING (org_id = (SELECT app.current_org())) WITH CHECK (org_id = (SELECT app.current_org()));
CREATE POLICY admin_cli ON app.photo AS PERMISSIVE FOR ALL TO fv_owner USING (true) WITH CHECK (true);
-- Field workers: photos of faults, and their own (09 §3.4, as fw_own_sessions).
CREATE POLICY fw_photos ON app.photo AS RESTRICTIVE FOR SELECT TO fv_app
  USING (NOT app.has_role('field_worker') OR app.has_role('supervisor') OR app.has_role('auditor')
         OR flag_id IS NOT NULL OR uploaded_by = (SELECT app.current_user_id()));

-- Photos are evidence: the api adds them and never changes or deletes them.
GRANT SELECT, INSERT ON app.photo TO fv_app;
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
