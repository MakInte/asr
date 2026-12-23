"""Location clouds on the map (Rscribe plan T7.29): `app.report.cloud68` and `cloud95`.

The report body's `location.region68` / `region95` (GeoJSON polygons from clouds.py), kept in step by
Postgres as geographies so the `report_clouds` tile layer can find them with a GIST index. A region that
doesn't parse, isn't a polygon or is out of range is NULL: a bad body never fails the write.
`ST_MakeValid` repairs a self-touching outline (a band that folds back on a sharp corner), keeping only
the polygonal part. Expand-only: the body stays the source of truth.

RLS: `app.report`'s existing tenant and territory policies.

Revision ID: 0048
Revises: 0047
"""

from alembic import op

revision = "0048"
down_revision = "0047"
branch_labels = None
depends_on = None

SQL = r"""
-- A GeoJSON Polygon or MultiPolygon in WGS 84 as a valid geography; NULL if it is anything else.
CREATE FUNCTION app.region_geography(j jsonb) RETURNS geography
  LANGUAGE plpgsql IMMUTABLE PARALLEL SAFE AS
$$ DECLARE g geometry;
BEGIN
  IF j IS NULL OR jsonb_typeof(j) <> 'object' OR j->>'type' NOT IN ('Polygon', 'MultiPolygon') THEN
    RETURN NULL;
  END IF;
  g := ST_SetSRID(ST_GeomFromGeoJSON(j::text), 4326);
  IF g IS NULL OR ST_IsEmpty(g) THEN RETURN NULL; END IF;
  IF NOT ST_IsValid(g) THEN g := ST_CollectionExtract(ST_MakeValid(g), 3); END IF;
  IF g IS NULL OR ST_IsEmpty(g) THEN RETURN NULL; END IF;
  IF ST_XMin(g) < -180 OR ST_XMax(g) > 180 OR ST_YMin(g) < -90 OR ST_YMax(g) > 90 THEN RETURN NULL; END IF;
  RETURN g::geography;
EXCEPTION WHEN others THEN
  RETURN NULL;
END $$;

ALTER TABLE app.report
  ADD COLUMN cloud68 geography GENERATED ALWAYS AS (app.region_geography(body #> '{location,region68}')) STORED,
  ADD COLUMN cloud95 geography GENERATED ALWAYS AS (app.region_geography(body #> '{location,region95}')) STORED;
CREATE INDEX report_cloud95 ON app.report USING gist (cloud95);
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
