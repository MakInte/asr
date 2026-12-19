"""Customer counts, critical loads and signed data packs (plan phase 1.5).

* `app.data_import.format` gains `datapack`: a zip with a signed manifest (`manifest.jws`, typ
  `fv-datapack+jws`) and the files it lists by SHA-256, built offline by the vendor from public data (for
  example hospitals, water and wastewater plants, police and fire stations, prisons). The appliance
  checks the signature against the keys it was shipped with; `pack` keeps the verified manifest, so every
  critical load can say which pack, which public source and what date it came from.
* `customer_count.import_id` and `critical_load.import_id` point at the import that wrote them; the import
  job may delete rows a full load no longer lists.

Revision ID: 0023
Revises: 0022
"""

from alembic import op

revision = "0023"
down_revision = "0022"
branch_labels = None
depends_on = None

SQL = r"""
ALTER TABLE app.data_import DROP CONSTRAINT data_import_format_check;
ALTER TABLE app.data_import ADD CONSTRAINT data_import_format_check
  CHECK (format IN ('geojson', 'csv', 'shapefile', 'filegdb', 'gpkg', 'osm', 'datapack'));
ALTER TABLE app.data_import ADD COLUMN pack jsonb CHECK (jsonb_typeof(pack) = 'object');
CREATE INDEX critical_load_import ON app.critical_load (org_id, import_id);
-- A full load (and every newer version of a pack) removes the rows its file no longer lists.
GRANT DELETE ON app.critical_load, app.customer_count TO fv_app;
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
