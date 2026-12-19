"""File imports (plan phase 1.3, 1.5; SRV-DM-3, T6.26): `app.data_import` records each upload of a utility
export (assets, customer counts, critical loads) and what became of it.

An admin uploads a file with a column mapping; a job on the `import` queue reads it and upserts on the
rows' external ids. A dry run does the same work and rolls it back, so its counts and rejects are exactly
what a real run would give. `rejects` keeps the first rows refused and why; `counts` has the totals.

`app.try_geography` parses one staged geometry and returns NULL instead of failing, so one bad row is a
reject, not a failed import.

Revision ID: 0021
Revises: 0020
"""

from alembic import op

revision = "0021"
down_revision = "0020"
branch_labels = None
depends_on = None

SQL = r"""
CREATE TABLE app.data_import (
  org_id       uuid NOT NULL REFERENCES app.org (id),
  id           text NOT NULL DEFAULT app.new_id('imp') CHECK (id ~ '^imp_[0-9a-f]{32}$'),
  kind         text NOT NULL CHECK (kind IN ('assets', 'customer_counts', 'critical_loads')),
  source       text NOT NULL CHECK (source ~ '^[a-z][a-z0-9_]{0,31}$'),
  format       text NOT NULL CHECK (format IN ('geojson', 'csv', 'shapefile', 'filegdb', 'gpkg')),
  filename     text NOT NULL CHECK (length(filename) BETWEEN 1 AND 255),
  mapping      jsonb NOT NULL CHECK (jsonb_typeof(mapping) = 'object'),
  dry_run      boolean NOT NULL DEFAULT false,
  full_load    boolean NOT NULL DEFAULT false,   -- retire what the file no longer lists
  status       text NOT NULL DEFAULT 'awaiting_file' CHECK (status IN
                 ('awaiting_file', 'queued', 'running', 'done', 'failed')),
  object_key   text,
  sha256       bytea CHECK (length(sha256) = 32),
  size         bigint CHECK (size >= 0),
  counts       jsonb,
  rejects      jsonb,
  error        text,
  created_by   uuid,                            -- NULL: the admin CLI
  created_at   timestamptz NOT NULL DEFAULT now(),
  started_at   timestamptz,
  finished_at  timestamptz,
  PRIMARY KEY (org_id, id),
  FOREIGN KEY (org_id, created_by) REFERENCES app.app_user (org_id, id)
);

ALTER TABLE app.data_import ENABLE ROW LEVEL SECURITY;
ALTER TABLE app.data_import FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON app.data_import AS PERMISSIVE FOR ALL TO fv_app
  USING (org_id = (SELECT app.current_org())) WITH CHECK (org_id = (SELECT app.current_org()));
CREATE POLICY admin_cli ON app.data_import AS PERMISSIVE FOR ALL TO fv_owner USING (true) WITH CHECK (true);
GRANT SELECT, INSERT, UPDATE ON app.data_import TO fv_app;

-- One staged geometry, as WKT or WKB in `srid`, to WGS 84; NULL if it doesn't parse or isn't valid.
CREATE FUNCTION app.try_geography(wkt text, wkb bytea, srid int) RETURNS geography
  LANGUAGE plpgsql IMMUTABLE PARALLEL SAFE AS
$$ DECLARE g geometry;
BEGIN
  IF wkt IS NULL AND wkb IS NULL THEN RETURN NULL; END IF;
  g := CASE WHEN wkb IS NOT NULL THEN ST_GeomFromWKB(wkb, srid) ELSE ST_GeomFromText(wkt, srid) END;
  IF g IS NULL OR ST_IsEmpty(g) THEN RETURN NULL; END IF;
  IF NOT ST_IsValid(g) THEN g := ST_MakeValid(g); END IF;
  IF srid <> 4326 THEN g := ST_Transform(g, 4326); END IF;
  IF ST_XMin(g) < -180 OR ST_XMax(g) > 180 OR ST_YMin(g) < -90 OR ST_YMax(g) > 90 THEN RETURN NULL; END IF;
  RETURN g::geography;
EXCEPTION WHEN others THEN
  RETURN NULL;
END $$;
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
