"""The access model (plan phase 0.5, SRV-SEC-3, T6.4): permission role × work function × territory.

* Permission role: from the token, as before (`field_worker`, `supervisor`, `admin`, `auditor`); what each
  may do is the one table in `access.py`, provisional until 14 Q1 / D6 is answered.
* Work function (`app.work_function`): what kind of work a user does (line, vegetation, damage
  assessment...). A rule in `access.py` may require one.
* Territory (`app.territory`): a named area (PostGIS multipolygon).

`app.user_access` assigns a user work functions and, optionally, territories. A user with no territories
(no row, or `territory_ids` NULL) is unrestricted: that keeps today's behaviour for every existing user,
and jobs that run with no user context see everything. A user with territories sees only faults and
reports inside them, plus their own (a mutual-aid crew still sees the fault it filed outside its area).
Those rules are RESTRICTIVE policies, AND-ed with tenant isolation, so no query path skips them.

Revision ID: 0018
Revises: 0017
"""

from alembic import op

revision = "0018"
down_revision = "0017"
branch_labels = None
depends_on = None

SQL = r"""
CREATE TABLE app.work_function (
  org_id  uuid NOT NULL REFERENCES app.org (id),
  code    text NOT NULL CHECK (code ~ '^[a-z][a-z0-9_]{0,47}$'),
  name    text NOT NULL CHECK (length(name) BETWEEN 1 AND 100),
  PRIMARY KEY (org_id, code)
);

CREATE TABLE app.territory (
  org_id     uuid NOT NULL REFERENCES app.org (id),
  id         text NOT NULL DEFAULT 'ter_' || replace(uuidv7()::text, '-', '') CHECK (id ~ '^ter_[0-9a-f]{32}$'),
  name       text NOT NULL CHECK (length(name) BETWEEN 1 AND 100),
  geom       geography(MultiPolygon, 4326) NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, id),
  UNIQUE (org_id, name)
);
CREATE INDEX territory_geom ON app.territory USING gist (geom);

CREATE TABLE app.user_access (
  org_id          uuid NOT NULL,
  user_id         uuid NOT NULL,
  work_functions  text[] NOT NULL DEFAULT '{}',
  territory_ids   text[],                         -- NULL: every territory (unrestricted)
  expires_at      timestamptz,                    -- storm guests (plan 3.7); NULL: no end
  updated_at      timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, user_id),
  FOREIGN KEY (org_id, user_id) REFERENCES app.app_user (org_id, id)
);

DO $$
DECLARE t text;
BEGIN
  FOREACH t IN ARRAY ARRAY['work_function', 'territory', 'user_access'] LOOP
    EXECUTE format('ALTER TABLE app.%I ENABLE ROW LEVEL SECURITY', t);
    EXECUTE format('ALTER TABLE app.%I FORCE ROW LEVEL SECURITY', t);
    EXECUTE format($p$CREATE POLICY tenant_isolation ON app.%I AS PERMISSIVE FOR ALL TO fv_app
                      USING (org_id = (SELECT app.current_org()))
                      WITH CHECK (org_id = (SELECT app.current_org()))$p$, t);
  END LOOP;
END $$;
GRANT SELECT ON app.work_function, app.territory, app.user_access TO fv_app;
-- fieldvoice-admin (fv_owner) manages them, and looks users up by their Keycloak subject.
CREATE POLICY admin_cli ON app.work_function AS PERMISSIVE FOR ALL TO fv_owner USING (true) WITH CHECK (true);
CREATE POLICY admin_cli ON app.territory AS PERMISSIVE FOR ALL TO fv_owner USING (true) WITH CHECK (true);
CREATE POLICY admin_cli ON app.user_access AS PERMISSIVE FOR ALL TO fv_owner USING (true) WITH CHECK (true);
CREATE POLICY admin_cli ON app.app_user AS PERMISSIVE FOR SELECT TO fv_owner USING (true);

-- Whether the current user may see something at `g` (NULL: no location). Unrestricted users, and calls
-- with no user (jobs), see everything; a restricted user sees what lies in one of their territories.
CREATE FUNCTION app.in_my_territory(g geography) RETURNS boolean
  LANGUAGE sql STABLE PARALLEL SAFE AS
$$ SELECT CASE
     WHEN app.current_user_id() IS NULL THEN true
     WHEN NOT EXISTS (SELECT 1 FROM app.user_access ua
                      WHERE ua.user_id = app.current_user_id() AND ua.territory_ids IS NOT NULL) THEN true
     WHEN g IS NULL THEN false
     ELSE EXISTS (SELECT 1 FROM app.user_access ua JOIN app.territory t ON t.id = ANY (ua.territory_ids)
                  WHERE ua.user_id = app.current_user_id() AND ST_Covers(t.geom, g))
   END $$;

-- A report's pin or cloud centre, from its body (`location.point`), kept in step by Postgres.
ALTER TABLE app.report ADD COLUMN geom geography(Point, 4326) GENERATED ALWAYS AS (
  CASE WHEN jsonb_typeof(body #> '{location,point,coordinates}') = 'array'
       THEN ST_SetSRID(ST_MakePoint((body #>> '{location,point,coordinates,0}')::float8,
                                    (body #>> '{location,point,coordinates,1}')::float8), 4326)::geography
  END) STORED;
CREATE INDEX report_geom ON app.report USING gist (geom);

CREATE POLICY territory ON app.hazard_flag AS RESTRICTIVE FOR ALL TO fv_app
  USING (identified_by = (SELECT app.current_user_id()) OR app.in_my_territory(geom))
  WITH CHECK (true);
CREATE POLICY territory ON app.report AS RESTRICTIVE FOR ALL TO fv_app
  USING (user_id = (SELECT app.current_user_id()) OR app.in_my_territory(geom))
  WITH CHECK (true);
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
