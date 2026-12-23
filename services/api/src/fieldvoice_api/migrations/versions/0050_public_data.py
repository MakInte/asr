"""Public customer and outage-history data (Rscribe T7.33): free federal files, imported like any utility
export (0021) and kept apart from the utility's own CIS counts (`customer_count`).

* `public_county`: county outlines from the Census TIGER/Line county file, with the 2020 census housing
  units and population summed from the blocks imported, and EAGLE-I's modelled customer count.
* `public_block`: 2020 census blocks (TIGER/Line `tabblock20`) as their internal point, with housing units
  and population. Blocks with neither are not kept. Housing units are the base of the block estimate.
* `eia_utility`: EIA-861 customers per utility, state and part (A bundled, B energy only, C delivery
  only, D...), by year, from `Sales_Ult_Cust_YYYY.xlsx`.
* `eia_service_county`: EIA-861 service territories (`Service_Territory_YYYY.xlsx`): which counties each
  utility serves, by county name, matched to `public_county` where the name and state agree.
* `outage_history`: EAGLE-I county outages summed per calendar month (UTC): customer-hours out, the peak
  and when, and how many 15-minute runs had anyone out.

`data_import.kind` gains the five public kinds and `format` gains `eia861` (the f861YYYY.zip bundle).
Every table: RLS by org, like everything else, though the data is public.

Revision ID: 0050
Revises: 0049
"""

from alembic import op

revision = "0050"
down_revision = "0049"
branch_labels = None
depends_on = None

TABLES = ("public_county", "public_block", "eia_utility", "eia_service_county", "outage_history")

SQL = r"""
ALTER TABLE app.data_import DROP CONSTRAINT data_import_kind_check;
ALTER TABLE app.data_import ADD CONSTRAINT data_import_kind_check CHECK (kind IN
  ('assets', 'customer_counts', 'critical_loads',
   'census_counties', 'census_blocks', 'eia861', 'eaglei_outages', 'eaglei_customers'));
ALTER TABLE app.data_import DROP CONSTRAINT data_import_format_check;
ALTER TABLE app.data_import ADD CONSTRAINT data_import_format_check
  CHECK (format IN ('geojson', 'csv', 'shapefile', 'filegdb', 'gpkg', 'osm', 'datapack', 'eia861'));

CREATE TABLE app.public_county (
  org_id              uuid NOT NULL REFERENCES app.org (id),
  geoid               text NOT NULL CHECK (geoid ~ '^[0-9]{5}$'),
  state               text NOT NULL CHECK (state ~ '^[A-Z]{2}$'),
  name                text NOT NULL CHECK (length(name) BETWEEN 1 AND 100),
  geom                geography NOT NULL,
  vintage             int NOT NULL CHECK (vintage BETWEEN 2000 AND 2100),     -- the TIGER/Line year
  housing_units       int CHECK (housing_units >= 0),                         -- summed from public_block
  population          int CHECK (population >= 0),
  blocks              int CHECK (blocks >= 0),
  customers_modeled   int CHECK (customers_modeled >= 0),                     -- EAGLE-I MCC
  import_id           text,
  updated_at          timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, geoid)
);
CREATE INDEX public_county_geom ON app.public_county USING gist (geom);
CREATE INDEX public_county_name ON app.public_county (org_id, state, lower(name));

CREATE TABLE app.public_block (
  org_id          uuid NOT NULL REFERENCES app.org (id),
  geoid           text NOT NULL CHECK (geoid ~ '^[0-9]{15}$'),
  county_geoid    text NOT NULL CHECK (county_geoid = left(geoid, 5)),
  geom            geography(Point, 4326) NOT NULL,
  housing_units   int NOT NULL CHECK (housing_units >= 0),
  population      int NOT NULL CHECK (population >= 0),
  vintage         int NOT NULL CHECK (vintage BETWEEN 2000 AND 2100),         -- the census year
  import_id       text,
  PRIMARY KEY (org_id, geoid)
);
CREATE INDEX public_block_geom ON app.public_block USING gist (geom);
CREATE INDEX public_block_county ON app.public_block (org_id, county_geoid);

CREATE TABLE app.eia_utility (
  org_id          uuid NOT NULL REFERENCES app.org (id),
  year            int NOT NULL CHECK (year BETWEEN 1990 AND 2100),
  utility_number  int NOT NULL CHECK (utility_number >= 0),
  state           text NOT NULL CHECK (state ~ '^[A-Z]{2}$'),
  part            text NOT NULL CHECK (part ~ '^[A-Z]$'),
  service_type    text,
  name            text NOT NULL,
  ownership       text,
  residential     int CHECK (residential >= 0),
  commercial      int CHECK (commercial >= 0),
  industrial      int CHECK (industrial >= 0),
  transportation  int CHECK (transportation >= 0),
  total           int CHECK (total >= 0),
  import_id       text,
  PRIMARY KEY (org_id, year, utility_number, state, part)
);

CREATE TABLE app.eia_service_county (
  org_id          uuid NOT NULL REFERENCES app.org (id),
  year            int NOT NULL CHECK (year BETWEEN 1990 AND 2100),
  utility_number  int NOT NULL CHECK (utility_number >= 0),
  state           text NOT NULL CHECK (state ~ '^[A-Z]{2}$'),
  county          text NOT NULL,
  county_geoid    text CHECK (county_geoid ~ '^[0-9]{5}$'),   -- NULL until a county by that name is loaded
  import_id       text,
  PRIMARY KEY (org_id, year, utility_number, state, county)
);
CREATE INDEX eia_service_county_geoid ON app.eia_service_county (org_id, county_geoid);

CREATE TABLE app.outage_history (
  org_id            uuid NOT NULL REFERENCES app.org (id),
  county_geoid      text NOT NULL CHECK (county_geoid ~ '^[0-9]{5}$'),
  month             date NOT NULL CHECK (extract(day FROM month) = 1),
  customer_hours    float8 NOT NULL CHECK (customer_hours >= 0),
  peak_out          int NOT NULL CHECK (peak_out >= 0),
  peak_at           timestamptz,
  runs_out          int NOT NULL CHECK (runs_out >= 0),      -- 15-minute runs with anyone out
  customers_total   int CHECK (customers_total >= 0),        -- the file's own county total, when it has one
  import_id         text,
  PRIMARY KEY (org_id, county_geoid, month)
);
"""

POLICY = """
ALTER TABLE app.{t} ENABLE ROW LEVEL SECURITY;
ALTER TABLE app.{t} FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON app.{t} AS PERMISSIVE FOR ALL TO fv_app
  USING (org_id = (SELECT app.current_org())) WITH CHECK (org_id = (SELECT app.current_org()));
CREATE POLICY admin_cli ON app.{t} AS PERMISSIVE FOR ALL TO fv_owner USING (true) WITH CHECK (true);
GRANT SELECT, INSERT, UPDATE, DELETE ON app.{t} TO fv_app;
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)
    for t in TABLES:
        op.execute(POLICY.format(t=t))


def downgrade() -> None:
    raise NotImplementedError("forward-only")
