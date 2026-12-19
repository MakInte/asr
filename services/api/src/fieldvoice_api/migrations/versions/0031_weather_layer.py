"""Weather overlays from a manual import (plan 4.6).

The server never fetches weather: no feed, no tile service. A supervisor or admin uploads a GeoJSON
FeatureCollection they got from their own forecaster or the NWS by hand (warning polygons, wind swaths,
a forecast track), with its source and when it was issued; the map shows it as a layer.

* `weather_layer`: one upload: name, kind, source, issued, the period it is valid for, the storm it
  belongs to, who uploaded it, and when it was retired (hidden from the map; kept for the record).
* `weather_feature`: its features, numbered in file order, geometry in WGS 84, scalar properties only.

Revision ID: 0031
Revises: 0030
"""

from alembic import op

revision = "0031"
down_revision = "0030"
branch_labels = None
depends_on = None

SQL = r"""
CREATE TABLE app.weather_layer (
  org_id          uuid NOT NULL REFERENCES app.org (id),
  id              text NOT NULL DEFAULT app.new_id('wx') CHECK (id ~ '^wx_[0-9a-f]{32}$'),
  name            text NOT NULL CHECK (length(name) BETWEEN 1 AND 200),
  kind            text NOT NULL CHECK (kind ~ '^[a-z][a-z0-9_]{0,31}$'),
  source          text NOT NULL CHECK (length(source) BETWEEN 1 AND 100),
  issued_at       timestamptz NOT NULL,
  valid_from      timestamptz,
  valid_to        timestamptz,
  storm_event_id  text,
  feature_count   int NOT NULL CHECK (feature_count BETWEEN 1 AND 5000),
  created_by      uuid NOT NULL,
  created_at      timestamptz NOT NULL DEFAULT now(),
  retired_at      timestamptz,
  PRIMARY KEY (org_id, id),
  FOREIGN KEY (org_id, storm_event_id) REFERENCES app.storm_event (org_id, id),
  FOREIGN KEY (org_id, created_by) REFERENCES app.app_user (org_id, id),
  CHECK (valid_to IS NULL OR valid_from IS NULL OR valid_to > valid_from)
);
CREATE INDEX weather_layer_current ON app.weather_layer (org_id, issued_at DESC) WHERE retired_at IS NULL;

CREATE TABLE app.weather_feature (
  org_id      uuid NOT NULL,
  layer_id    text NOT NULL,
  n           int NOT NULL CHECK (n >= 0),
  geom        geography(Geometry, 4326) NOT NULL,
  properties  jsonb NOT NULL DEFAULT '{}' CHECK (jsonb_typeof(properties) = 'object'),
  PRIMARY KEY (org_id, layer_id, n),
  FOREIGN KEY (org_id, layer_id) REFERENCES app.weather_layer (org_id, id) ON DELETE CASCADE
);
CREATE INDEX weather_feature_geom ON app.weather_feature USING gist (geom);

DO $$
DECLARE t text;
BEGIN
  FOREACH t IN ARRAY ARRAY['weather_layer', 'weather_feature'] LOOP
    EXECUTE format('ALTER TABLE app.%I ENABLE ROW LEVEL SECURITY', t);
    EXECUTE format('ALTER TABLE app.%I FORCE ROW LEVEL SECURITY', t);
    EXECUTE format('CREATE POLICY tenant_isolation ON app.%I AS PERMISSIVE FOR ALL TO fv_app '
                   'USING (org_id = (SELECT app.current_org())) WITH CHECK (org_id = (SELECT app.current_org()))', t);
    EXECUTE format('CREATE POLICY admin_cli ON app.%I AS PERMISSIVE FOR ALL TO fv_owner USING (true) WITH CHECK (true)', t);
  END LOOP;
END $$;
GRANT SELECT, INSERT, UPDATE ON app.weather_layer TO fv_app;
GRANT SELECT, INSERT ON app.weather_feature TO fv_app;
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
