"""Weather pull (Rscribe T7.32): NWS alerts and observations and IEM storm reports, fetched every 5 minutes.

With the org setting `weather_pull` on and something to pull configured, the `fv:weather_pull` job writes
what it fetches as weather layers (0031), each pull its own `pull` kind. A pull that changed nothing
writes nothing; one that changed something adds a new version and retires the one before, which stays
readable by id: the archive, as NWS keeps alerts only seven days.

* `weather_layer.created_by` may be null now, for a pulled layer (`pull` set); an upload still names who.
* `weather_layer.pull` and `content_sha256`: which pull wrote it, and a digest of what it holds.
* `weather_pull_config`: per org, the NWS areas (state or marine codes) whose active alerts to read, the
  observation stations, and the result of the last attempt per pull (`status`), so the console can say
  "weather as of …" when a pull is failing and the last copy is served.
* `nws_zone`: NWS zone outlines. Many alerts name zones instead of a polygon; a zone is fetched once and
  kept. Public data, but kept per org like every table here (RLS, `org_id` first in the key).

Revision ID: 0049
Revises: 0048
"""

from alembic import op

revision = "0049"
down_revision = "0048"
branch_labels = None
depends_on = None

SQL = r"""
ALTER TABLE app.weather_layer ALTER COLUMN created_by DROP NOT NULL;
ALTER TABLE app.weather_layer
  ADD COLUMN pull text CHECK (pull IN ('nws_alerts', 'nws_observations', 'iem_lsr')),
  ADD COLUMN content_sha256 text CHECK (content_sha256 ~ '^[0-9a-f]{64}$'),
  ADD CONSTRAINT weather_layer_who CHECK (created_by IS NOT NULL OR pull IS NOT NULL);
CREATE INDEX weather_layer_pull ON app.weather_layer (org_id, pull, created_at DESC) WHERE pull IS NOT NULL;

CREATE TABLE app.weather_pull_config (
  org_id      uuid PRIMARY KEY REFERENCES app.org (id),   -- one row per org
  nws_areas   text[] NOT NULL DEFAULT '{}'
              CHECK (cardinality(nws_areas) <= 20 AND array_to_string(nws_areas, ',') ~ '^([A-Z]{2}(,[A-Z]{2})*)?$'),
  stations    text[] NOT NULL DEFAULT '{}'
              CHECK (cardinality(stations) <= 50 AND array_to_string(stations, ',') ~ '^([A-Z0-9]{3,5}(,[A-Z0-9]{3,5})*)?$'),
  status      jsonb NOT NULL DEFAULT '{}' CHECK (jsonb_typeof(status) = 'object'),
  updated_by  uuid,
  updated_at  timestamptz NOT NULL DEFAULT now(),
  FOREIGN KEY (org_id, updated_by) REFERENCES app.app_user (org_id, id)
);
ALTER TABLE app.weather_pull_config ENABLE ROW LEVEL SECURITY;
ALTER TABLE app.weather_pull_config FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON app.weather_pull_config AS PERMISSIVE FOR ALL TO fv_app
  USING (org_id = (SELECT app.current_org())) WITH CHECK (org_id = (SELECT app.current_org()));
CREATE POLICY admin_cli ON app.weather_pull_config AS PERMISSIVE FOR ALL TO fv_owner USING (true) WITH CHECK (true);
GRANT SELECT, INSERT, UPDATE ON app.weather_pull_config TO fv_app;

CREATE TABLE app.nws_zone (
  org_id      uuid NOT NULL REFERENCES app.org (id),
  id          text NOT NULL CHECK (id ~ '^[A-Z]{2}[CZ][0-9]{3}$'),
  name        text,
  geom        geography(Geometry, 4326) NOT NULL,
  fetched_at  timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, id)
);
ALTER TABLE app.nws_zone ENABLE ROW LEVEL SECURITY;
ALTER TABLE app.nws_zone FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON app.nws_zone AS PERMISSIVE FOR ALL TO fv_app
  USING (org_id = (SELECT app.current_org())) WITH CHECK (org_id = (SELECT app.current_org()));
CREATE POLICY admin_cli ON app.nws_zone AS PERMISSIVE FOR ALL TO fv_owner USING (true) WITH CHECK (true);
GRANT SELECT, INSERT, UPDATE ON app.nws_zone TO fv_app;
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
