"""Core entities (plan phase 1.1–1.2, SRV-DM-1/2/5, T6.5).

* `storm_event`: one storm (or drill: `exercise`, plan 6.8, kept out of real KPIs and exports).
* `asset`: the register, from a utility GIS export, an OSM seed or entered by hand. `(source, external_id)`
  is the upsert key for re-imports. `parent_id` makes the hierarchy substation → circuit → span →
  pole/equipment (1.2); `app.asset_subtree()` walks it.
* `crew`, `crew_member`; `work_order` (one or more faults, a crew, a priority and an internal ETR, never
  sent to an OMS) and `work_order_flag`; `patrol_zone`; `crew_alert` (roadblock, flooding).
* `guide` + `guide_version` (files in object storage), `template` (checklists and the like, immutable
  versions), `material_item`, `sign_off` (immutable: the api may only insert).
* `critical_load` and `customer_count`, from files and offline packs (1.5). Restricted rows (residential
  critical-care, D12) are hidden from everyone but supervisors, admins and auditors by a RESTRICTIVE
  policy, so no query path shows them to a field worker.
* `entity_revision`: append-only history of edits to storm events, work orders, patrol zones and crew
  alerts (who, when, where, what changed). Faults keep their own `hazard_flag_revision`.

Faults gain `asset_id` and `storm_event_id`; storm events, work orders and faults carry an optional
`external_ref` and `source`, the seam for a later OMS or work-management adapter (plan §1 C), which needs
no schema change.

Revision ID: 0020
Revises: 0019
"""

from alembic import op

revision = "0020"
down_revision = "0019"
branch_labels = None
depends_on = None

TABLES = ["storm_event", "asset", "crew", "crew_member", "work_order", "work_order_flag", "patrol_zone",
          "crew_alert", "guide", "guide_version", "template", "material_item", "sign_off", "critical_load",
          "customer_count", "entity_revision"]

SQL = r"""
CREATE FUNCTION app.new_id(prefix text) RETURNS text LANGUAGE sql VOLATILE AS
$$ SELECT prefix || '_' || replace(uuidv7()::text, '-', '') $$;

CREATE TABLE app.storm_event (
  org_id        uuid NOT NULL REFERENCES app.org (id),
  id            text NOT NULL DEFAULT app.new_id('stm') CHECK (id ~ '^stm_[0-9a-f]{32}$'),
  version       int NOT NULL DEFAULT 1 CHECK (version >= 1),
  name          text NOT NULL CHECK (length(name) BETWEEN 1 AND 100),
  status        text NOT NULL DEFAULT 'active' CHECK (status IN ('active', 'closed')),
  exercise      boolean NOT NULL DEFAULT false,
  started_at    timestamptz NOT NULL DEFAULT now(),
  ended_at      timestamptz CHECK (ended_at >= started_at),
  external_ref  text CHECK (length(external_ref) <= 200),
  source        text NOT NULL DEFAULT 'birdseye' CHECK (source ~ '^[a-z][a-z0-9_]{0,31}$'),
  created_by    uuid,
  created_at    timestamptz NOT NULL DEFAULT now(),
  updated_at    timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, id),
  FOREIGN KEY (org_id, created_by) REFERENCES app.app_user (org_id, id),
  CHECK ((status = 'closed') = (ended_at IS NOT NULL))
);

CREATE TABLE app.asset (
  org_id       uuid NOT NULL REFERENCES app.org (id),
  id           text NOT NULL DEFAULT app.new_id('ast') CHECK (id ~ '^ast_[0-9a-f]{32}$'),
  source       text NOT NULL CHECK (source ~ '^[a-z][a-z0-9_]{0,31}$'),   -- gis, osm, manual...
  external_id  text NOT NULL CHECK (length(external_id) BETWEEN 1 AND 200),
  asset_type   text NOT NULL CHECK (asset_type ~ '^[a-z][a-z0-9_]{0,47}$'),
  name         text CHECK (length(name) <= 200),
  parent_id    text,
  geom         geography(Geometry, 4326),
  attributes   jsonb NOT NULL DEFAULT '{}' CHECK (jsonb_typeof(attributes) = 'object'),
  import_id    text,                                -- the import that last wrote it (1.3)
  retired_at   timestamptz,                         -- gone from the latest full import
  created_at   timestamptz NOT NULL DEFAULT now(),
  updated_at   timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, id),
  UNIQUE (org_id, source, external_id),
  FOREIGN KEY (org_id, parent_id) REFERENCES app.asset (org_id, id) ON DELETE SET NULL (parent_id),
  CHECK (parent_id IS DISTINCT FROM id)
);
CREATE INDEX asset_geom ON app.asset USING gist (geom);
CREATE INDEX asset_parent ON app.asset (org_id, parent_id) WHERE parent_id IS NOT NULL;
CREATE INDEX asset_type ON app.asset (org_id, asset_type);

CREATE TABLE app.crew (
  org_id          uuid NOT NULL REFERENCES app.org (id),
  id              text NOT NULL DEFAULT app.new_id('crw') CHECK (id ~ '^crw_[0-9a-f]{32}$'),
  name            text NOT NULL CHECK (length(name) BETWEEN 1 AND 100),
  storm_event_id  text,                               -- NULL: a standing crew
  work_function   text,
  territory_id    text,
  mutual_aid      boolean NOT NULL DEFAULT false,
  active          boolean NOT NULL DEFAULT true,
  external_ref    text CHECK (length(external_ref) <= 200),
  created_at      timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, id),
  FOREIGN KEY (org_id, storm_event_id) REFERENCES app.storm_event (org_id, id),
  FOREIGN KEY (org_id, work_function) REFERENCES app.work_function (org_id, code),
  FOREIGN KEY (org_id, territory_id) REFERENCES app.territory (org_id, id)
);

CREATE TABLE app.crew_member (
  org_id     uuid NOT NULL,
  crew_id    text NOT NULL,
  user_id    uuid NOT NULL,
  lead       boolean NOT NULL DEFAULT false,
  joined_at  timestamptz NOT NULL DEFAULT now(),
  left_at    timestamptz CHECK (left_at >= joined_at),
  PRIMARY KEY (org_id, crew_id, user_id, joined_at),
  FOREIGN KEY (org_id, crew_id) REFERENCES app.crew (org_id, id),
  FOREIGN KEY (org_id, user_id) REFERENCES app.app_user (org_id, id)
);
-- One crew at a time per user.
CREATE UNIQUE INDEX crew_member_current ON app.crew_member (org_id, user_id) WHERE left_at IS NULL;

CREATE TABLE app.work_order (
  org_id          uuid NOT NULL REFERENCES app.org (id),
  id              text NOT NULL DEFAULT app.new_id('wo') CHECK (id ~ '^wo_[0-9a-f]{32}$'),
  version         int NOT NULL DEFAULT 1 CHECK (version >= 1),
  storm_event_id  text,
  crew_id         text,
  status          text NOT NULL DEFAULT 'open' CHECK (status IN
                    ('open', 'assigned', 'in_progress', 'complete', 'cancelled')),
  priority        int NOT NULL DEFAULT 3 CHECK (priority BETWEEN 1 AND 5),   -- 1 is most urgent
  etr             timestamptz,                      -- internal estimate; nothing sends it out
  note            text CHECK (length(note) <= 1000),
  external_ref    text CHECK (length(external_ref) <= 200),
  source          text NOT NULL DEFAULT 'birdseye' CHECK (source ~ '^[a-z][a-z0-9_]{0,31}$'),
  created_by      uuid NOT NULL,
  created_at      timestamptz NOT NULL DEFAULT now(),
  updated_at      timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, id),
  FOREIGN KEY (org_id, storm_event_id) REFERENCES app.storm_event (org_id, id),
  FOREIGN KEY (org_id, crew_id) REFERENCES app.crew (org_id, id),
  FOREIGN KEY (org_id, created_by) REFERENCES app.app_user (org_id, id),
  CHECK (status IN ('open', 'cancelled') OR crew_id IS NOT NULL)
);

CREATE TABLE app.work_order_flag (
  org_id         uuid NOT NULL,
  work_order_id  text NOT NULL,
  flag_id        text NOT NULL,
  PRIMARY KEY (org_id, work_order_id, flag_id),
  FOREIGN KEY (org_id, work_order_id) REFERENCES app.work_order (org_id, id) ON DELETE CASCADE,
  FOREIGN KEY (org_id, flag_id) REFERENCES app.hazard_flag (org_id, id)
);
CREATE INDEX work_order_flag_flag ON app.work_order_flag (org_id, flag_id);

CREATE TABLE app.patrol_zone (
  org_id          uuid NOT NULL REFERENCES app.org (id),
  id              text NOT NULL DEFAULT app.new_id('pz') CHECK (id ~ '^pz_[0-9a-f]{32}$'),
  version         int NOT NULL DEFAULT 1 CHECK (version >= 1),
  storm_event_id  text NOT NULL,
  name            text NOT NULL CHECK (length(name) BETWEEN 1 AND 100),
  geom            geography(MultiPolygon, 4326) NOT NULL,
  crew_id         text,
  status          text NOT NULL DEFAULT 'open' CHECK (status IN ('open', 'assigned', 'patrolled', 'closed')),
  created_by      uuid NOT NULL,
  created_at      timestamptz NOT NULL DEFAULT now(),
  updated_at      timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, id),
  FOREIGN KEY (org_id, storm_event_id) REFERENCES app.storm_event (org_id, id),
  FOREIGN KEY (org_id, crew_id) REFERENCES app.crew (org_id, id),
  FOREIGN KEY (org_id, created_by) REFERENCES app.app_user (org_id, id)
);
CREATE INDEX patrol_zone_geom ON app.patrol_zone USING gist (geom);

CREATE TABLE app.crew_alert (
  org_id          uuid NOT NULL REFERENCES app.org (id),
  id              text NOT NULL DEFAULT app.new_id('alr') CHECK (id ~ '^alr_[0-9a-f]{32}$'),
  version         int NOT NULL DEFAULT 1 CHECK (version >= 1),
  alert_type      text NOT NULL CHECK (alert_type IN ('roadblock', 'flooding')),
  geom            geography(Point, 4326) NOT NULL,
  note            text CHECK (length(note) <= 500),
  storm_event_id  text,
  created_by      uuid NOT NULL,
  expires_at      timestamptz NOT NULL,
  cleared_by      uuid,
  cleared_at      timestamptz,
  create_key      text,
  created_at      timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, id),
  FOREIGN KEY (org_id, storm_event_id) REFERENCES app.storm_event (org_id, id),
  FOREIGN KEY (org_id, created_by) REFERENCES app.app_user (org_id, id),
  FOREIGN KEY (org_id, cleared_by) REFERENCES app.app_user (org_id, id),
  CHECK ((cleared_by IS NULL) = (cleared_at IS NULL)),
  CHECK (expires_at > created_at)
);
CREATE INDEX crew_alert_geom ON app.crew_alert USING gist (geom);
CREATE UNIQUE INDEX crew_alert_create_key ON app.crew_alert (org_id, created_by, create_key)
  WHERE create_key IS NOT NULL;

CREATE TABLE app.guide (
  org_id          uuid NOT NULL REFERENCES app.org (id),
  id              text NOT NULL DEFAULT app.new_id('gde') CHECK (id ~ '^gde_[0-9a-f]{32}$'),
  title           text NOT NULL CHECK (length(title) BETWEEN 1 AND 200),
  work_functions  text[] NOT NULL DEFAULT '{}',     -- empty: every work function
  current_version int,
  retired_at      timestamptz,
  created_at      timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, id)
);

CREATE TABLE app.guide_version (
  org_id        uuid NOT NULL,
  guide_id      text NOT NULL,
  version       int NOT NULL CHECK (version >= 1),
  object_key    text NOT NULL,
  sha256        bytea NOT NULL CHECK (length(sha256) = 32),
  size          bigint NOT NULL CHECK (size >= 0),
  content_type  text NOT NULL,
  created_by    uuid,
  created_at    timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, guide_id, version),
  FOREIGN KEY (org_id, guide_id) REFERENCES app.guide (org_id, id)
);

CREATE TABLE app.template (
  org_id      uuid NOT NULL REFERENCES app.org (id),
  code        text NOT NULL CHECK (code ~ '^[a-z][a-z0-9_]{0,47}$'),
  version     int NOT NULL CHECK (version >= 1),
  kind        text NOT NULL CHECK (kind IN ('checklist', 'briefing')),
  name        text NOT NULL CHECK (length(name) BETWEEN 1 AND 200),
  body        jsonb NOT NULL CHECK (jsonb_typeof(body) = 'object'),
  created_by  uuid,
  created_at  timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, code, version)
);

CREATE TABLE app.material_item (
  org_id    uuid NOT NULL REFERENCES app.org (id),
  code      text NOT NULL CHECK (code ~ '^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$'),
  name      text NOT NULL CHECK (length(name) BETWEEN 1 AND 200),
  unit      text NOT NULL CHECK (length(unit) BETWEEN 1 AND 20),
  category  text CHECK (length(category) <= 100),
  active    boolean NOT NULL DEFAULT true,
  PRIMARY KEY (org_id, code)
);

CREATE TABLE app.sign_off (
  org_id            uuid NOT NULL REFERENCES app.org (id),
  id                text NOT NULL DEFAULT app.new_id('sgn') CHECK (id ~ '^sgn_[0-9a-f]{32}$'),
  kind              text NOT NULL CHECK (kind ~ '^[a-z][a-z0-9_]{0,47}$'),   -- safe_to_reenergize...
  flag_id           text,
  work_order_id     text,
  template_code     text,
  template_version  int,
  answers           jsonb NOT NULL DEFAULT '{}' CHECK (jsonb_typeof(answers) = 'object'),
  signer            uuid NOT NULL,
  signer_name       text NOT NULL CHECK (length(signer_name) BETWEEN 1 AND 200),
  geom              geography(Point, 4326),
  request_sha256    bytea NOT NULL CHECK (length(request_sha256) = 32),
  signed_at         timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, id),
  FOREIGN KEY (org_id, flag_id) REFERENCES app.hazard_flag (org_id, id),
  FOREIGN KEY (org_id, work_order_id) REFERENCES app.work_order (org_id, id),
  FOREIGN KEY (org_id, template_code, template_version) REFERENCES app.template (org_id, code, version),
  FOREIGN KEY (org_id, signer) REFERENCES app.app_user (org_id, id),
  CHECK (flag_id IS NOT NULL OR work_order_id IS NOT NULL),
  CHECK ((template_code IS NULL) = (template_version IS NULL))
);

CREATE TABLE app.critical_load (
  org_id       uuid NOT NULL REFERENCES app.org (id),
  id           text NOT NULL DEFAULT app.new_id('crl') CHECK (id ~ '^crl_[0-9a-f]{32}$'),
  category     text NOT NULL CHECK (category ~ '^[a-z][a-z0-9_]{0,47}$'),   -- hospital, water...
  name         text NOT NULL CHECK (length(name) BETWEEN 1 AND 200),
  geom         geography(Point, 4326) NOT NULL,
  restricted   boolean NOT NULL DEFAULT false,      -- residential critical care (D12)
  asset_id     text,                                -- the circuit or transformer that feeds it
  source       text NOT NULL CHECK (length(source) BETWEEN 1 AND 100),
  source_date  date NOT NULL,
  external_id  text NOT NULL CHECK (length(external_id) BETWEEN 1 AND 200),
  import_id    text,
  created_at   timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, id),
  UNIQUE (org_id, source, external_id),
  FOREIGN KEY (org_id, asset_id) REFERENCES app.asset (org_id, id) ON DELETE SET NULL (asset_id)
);
CREATE INDEX critical_load_geom ON app.critical_load USING gist (geom);

CREATE TABLE app.customer_count (
  org_id     uuid NOT NULL REFERENCES app.org (id),
  asset_id   text NOT NULL,                         -- a circuit or transformer
  customers  int NOT NULL CHECK (customers >= 0),
  as_of      date NOT NULL,
  source     text NOT NULL CHECK (length(source) BETWEEN 1 AND 100),
  import_id  text,
  PRIMARY KEY (org_id, asset_id),
  FOREIGN KEY (org_id, asset_id) REFERENCES app.asset (org_id, id) ON DELETE CASCADE
);

CREATE TABLE app.entity_revision (
  org_id          uuid NOT NULL REFERENCES app.org (id),
  entity          text NOT NULL CHECK (entity IN ('storm_event', 'work_order', 'patrol_zone', 'crew_alert')),
  entity_id       text NOT NULL,
  version         int NOT NULL CHECK (version >= 1),   -- the version this change produced
  actor           uuid,                                -- NULL: a job
  changes         jsonb NOT NULL CHECK (jsonb_typeof(changes) = 'object'),   -- field: [old, new]
  geom            geography(Point, 4326),
  idempotency_key text,
  request_sha256  bytea CHECK (length(request_sha256) = 32),
  created_at      timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, entity, entity_id, version),
  UNIQUE (org_id, entity, entity_id, idempotency_key),
  FOREIGN KEY (org_id, actor) REFERENCES app.app_user (org_id, id)
);

ALTER TABLE app.hazard_flag
  ADD COLUMN asset_id text,
  ADD COLUMN storm_event_id text,
  ADD COLUMN external_ref text CHECK (length(external_ref) <= 200),
  ADD COLUMN source text NOT NULL DEFAULT 'birdseye' CHECK (source ~ '^[a-z][a-z0-9_]{0,31}$'),
  ADD FOREIGN KEY (org_id, asset_id) REFERENCES app.asset (org_id, id),
  ADD FOREIGN KEY (org_id, storm_event_id) REFERENCES app.storm_event (org_id, id);
CREATE INDEX hazard_flag_asset ON app.hazard_flag (org_id, asset_id) WHERE asset_id IS NOT NULL;

DO $$
DECLARE t text;
BEGIN
  FOREACH t IN ARRAY __TABLES__ LOOP
    EXECUTE format('ALTER TABLE app.%I ENABLE ROW LEVEL SECURITY', t);
    EXECUTE format('ALTER TABLE app.%I FORCE ROW LEVEL SECURITY', t);
    EXECUTE format($p$CREATE POLICY tenant_isolation ON app.%I AS PERMISSIVE FOR ALL TO fv_app
                      USING (org_id = (SELECT app.current_org()))
                      WITH CHECK (org_id = (SELECT app.current_org()))$p$, t);
    -- fieldvoice-admin and the importer (fv_owner) load and manage them.
    EXECUTE format($p$CREATE POLICY admin_cli ON app.%I AS PERMISSIVE FOR ALL TO fv_owner
                      USING (true) WITH CHECK (true)$p$, t);
  END LOOP;
END $$;

CREATE POLICY restricted_layer ON app.critical_load AS RESTRICTIVE FOR SELECT TO fv_app
  USING (NOT restricted OR app.has_role('supervisor') OR app.has_role('admin') OR app.has_role('auditor'));

GRANT SELECT, INSERT, UPDATE ON app.storm_event, app.asset, app.crew, app.work_order, app.patrol_zone,
  app.crew_alert, app.guide, app.material_item, app.critical_load, app.customer_count TO fv_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON app.crew_member, app.work_order_flag TO fv_app;
GRANT SELECT, INSERT ON app.guide_version, app.template, app.sign_off, app.entity_revision TO fv_app;

-- Every asset under `root` (itself included), down the parent links. Cycle-safe.
CREATE FUNCTION app.asset_subtree(root text) RETURNS TABLE (id text, depth int)
  LANGUAGE sql STABLE AS
$$ WITH RECURSIVE t(id, depth, seen) AS (
     SELECT a.id, 0, ARRAY[a.id] FROM app.asset a WHERE a.id = root
     UNION ALL
     SELECT c.id, t.depth + 1, t.seen || c.id FROM app.asset c JOIN t ON c.parent_id = t.id
     WHERE c.org_id = (SELECT app.current_org()) AND NOT c.id = ANY (t.seen) AND t.depth < 32)
   SELECT id, depth FROM t $$;
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    array = "ARRAY[" + ",".join(f"'{t}'" for t in TABLES) + "]"
    op.execute(SQL.replace("__TABLES__", array))


def downgrade() -> None:
    raise NotImplementedError("forward-only")
