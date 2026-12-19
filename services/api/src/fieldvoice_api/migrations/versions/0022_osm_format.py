"""OSM seed imports (plan phase 1.4, SRV-DM-4): `app.data_import.format` gains `osm` (an offline
Geofabrik `.osm.pbf` extract, or `.osm` XML). Its power features become assets with source `osm`.

Revision ID: 0022
Revises: 0021
"""

from alembic import op

revision = "0022"
down_revision = "0021"
branch_labels = None
depends_on = None

SQL = r"""
ALTER TABLE app.data_import DROP CONSTRAINT data_import_format_check;
ALTER TABLE app.data_import ADD CONSTRAINT data_import_format_check
  CHECK (format IN ('geojson', 'csv', 'shapefile', 'filegdb', 'gpkg', 'osm'));
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
