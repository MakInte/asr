"""Minimum slice (plan 13 T2.4): org, user, device, session, chunks, events, trail, with forced RLS.

A subset of 09 §3.3/§3.4. Every tenant table has `org_id` leading its primary key (12 R9) and the
`tenant_isolation` policy; `tests/test_rls.py` finds the tables from the catalog, so a new table that
forgets the policy fails the build.

Revision ID: 0001
Revises:
"""

from alembic import op

revision = "0001"
down_revision = None
branch_labels = None
depends_on = None

HELPERS = r"""
CREATE FUNCTION app.current_org() RETURNS uuid
  LANGUAGE sql STABLE PARALLEL SAFE AS
$$ SELECT nullif(current_setting('app.org_id', true), '')::uuid $$;

CREATE FUNCTION app.current_user_id() RETURNS uuid
  LANGUAGE sql STABLE PARALLEL SAFE AS
$$ SELECT nullif(current_setting('app.user_id', true), '')::uuid $$;

CREATE FUNCTION app.has_role(r text) RETURNS boolean
  LANGUAGE sql STABLE PARALLEL SAFE AS
$$ SELECT r = ANY (string_to_array(coalesce(current_setting('app.roles', true), ''), ',')) $$;
"""

TABLES = r"""
CREATE TABLE app.org (
  id          uuid PRIMARY KEY DEFAULT uuidv7(),
  slug        text NOT NULL UNIQUE CHECK (slug ~ '^[a-z0-9-]{2,40}$'),   -- Keycloak organization alias
  name        text NOT NULL,
  kc_org_id   text UNIQUE,                                             -- Keycloak organization id
  settings    jsonb NOT NULL DEFAULT '{}',
  created_at  timestamptz NOT NULL DEFAULT now(),
  disabled_at timestamptz
);

CREATE TABLE app.app_user (
  org_id       uuid NOT NULL REFERENCES app.org,
  id           uuid NOT NULL DEFAULT uuidv7(),
  kc_sub       text NOT NULL,
  display_name text NOT NULL,
  roles        text[] NOT NULL DEFAULT '{field_worker}',
  status       text NOT NULL DEFAULT 'active' CHECK (status IN ('active','disabled')),
  created_at   timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, id),
  UNIQUE (org_id, kc_sub)
);

CREATE TABLE app.device (
  org_id       uuid NOT NULL REFERENCES app.org,
  id           uuid NOT NULL DEFAULT uuidv7(),
  user_id      uuid NOT NULL,
  install_id   text NOT NULL,
  platform     text NOT NULL DEFAULT 'android',
  manufacturer text, model text, os_sdk int, app_version text,
  public_key   bytea,                          -- SPKI; tier-2 security decides its use (ADR-0002)
  attestation  jsonb,
  push_token   text,
  enrolled_at  timestamptz NOT NULL DEFAULT now(),
  revoked_at   timestamptz,
  PRIMARY KEY (org_id, id),
  UNIQUE (org_id, install_id),
  FOREIGN KEY (org_id, user_id) REFERENCES app.app_user (org_id, id)
);

CREATE TYPE app.session_state AS ENUM
  ('receiving','queued','processing','processed','failed','abandoned','purged');

CREATE TABLE app.session (
  org_id           uuid NOT NULL REFERENCES app.org,
  id               text NOT NULL CHECK (id ~ '^[0-9A-HJKMNP-TV-Z]{26}$'),   -- phone ULID
  user_id          uuid NOT NULL,
  device_id        uuid NOT NULL,
  shift_id         text NOT NULL,
  purpose          text NOT NULL,
  tool_id          text NOT NULL,
  pipeline_id      text NOT NULL,
  schema_version   text NOT NULL,
  trigger          text NOT NULL,
  tz               text NOT NULL,
  t0_utc           timestamptz NOT NULL,
  open_body        jsonb NOT NULL,             -- PUT /sessions body (session-open)
  manifest         jsonb,                      -- sealed manifest, from finalize
  manifest_sha256  bytea CHECK (length(manifest_sha256) = 32),   -- over the JCS form
  expected_chunks  int,
  events_parts     int,
  state            app.session_state NOT NULL DEFAULT 'receiving',
  stage            text,
  outcome          text,
  urgent_hint      boolean NOT NULL DEFAULT false,
  urgent           boolean NOT NULL DEFAULT false,
  urgent_throttled boolean NOT NULL DEFAULT false,
  created_at       timestamptz NOT NULL DEFAULT now(),
  finalized_at     timestamptz,
  completed_at     timestamptz,                -- every part stored: the receipt's stored_at
  PRIMARY KEY (org_id, id),
  FOREIGN KEY (org_id, user_id)   REFERENCES app.app_user (org_id, id),
  FOREIGN KEY (org_id, device_id) REFERENCES app.device (org_id, id)
);
CREATE INDEX session_user_time ON app.session (org_id, user_id, t0_utc DESC);
CREATE INDEX session_urgent_by_device ON app.session (org_id, device_id, created_at) WHERE urgent_hint;

CREATE TABLE app.audio_chunk (
  org_id      uuid NOT NULL,
  session_id  text NOT NULL,
  seq         int NOT NULL CHECK (seq BETWEEN 1 AND 9999),
  object_key  text NOT NULL,
  sha256      bytea NOT NULL CHECK (length(sha256) = 32),
  bytes       int NOT NULL,
  codec       text NOT NULL DEFAULT 'flac',
  offset_ms   bigint NOT NULL,
  dur_ms      bigint NOT NULL,
  received_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, session_id, seq),
  FOREIGN KEY (org_id, session_id) REFERENCES app.session (org_id, id) ON DELETE CASCADE
);

CREATE TABLE app.session_events_part (       -- idempotency ledger for putEvents
  org_id      uuid NOT NULL,
  session_id  text NOT NULL,
  part        int NOT NULL CHECK (part >= 1),
  object_key  text NOT NULL,
  sha256      bytea NOT NULL CHECK (length(sha256) = 32),
  n_events    int NOT NULL,
  received_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, session_id, part),
  FOREIGN KEY (org_id, session_id) REFERENCES app.session (org_id, id) ON DELETE CASCADE
);

CREATE TABLE app.context_event (
  org_id     uuid NOT NULL,
  session_id text NOT NULL,
  kind       text NOT NULL,                  -- the event `type`
  t_mono_ns  bigint NOT NULL,
  boot       int NOT NULL,
  seq        bigint NOT NULL,
  utc        timestamptz,                    -- phone wall clock if sent; the clock fit comes later
  payload    jsonb NOT NULL,
  accuracy_m real,
  geom       geography(Point, 4326),         -- kind = 'location'
  PRIMARY KEY (org_id, session_id, kind, t_mono_ns),   -- re-upload is a no-op
  FOREIGN KEY (org_id, session_id) REFERENCES app.session (org_id, id) ON DELETE CASCADE
);

CREATE TABLE app.device_trail (               -- rolling trail per device, independent of sessions
  org_id      uuid NOT NULL,
  device_id   uuid NOT NULL,
  boot        int NOT NULL,
  t_mono_ns   bigint NOT NULL,
  t_utc       timestamptz,                    -- fix_utc_ms when the phone had it
  geom        geography(Point, 4326) NOT NULL,
  accuracy_m  real, speed_mps real, bearing_deg real, alt_m real,
  provider    text, tier text NOT NULL,
  cum_dist_m  double precision,
  payload     jsonb NOT NULL,
  PRIMARY KEY (org_id, device_id, boot, t_mono_ns),
  FOREIGN KEY (org_id, device_id) REFERENCES app.device (org_id, id)
);
CREATE INDEX device_trail_geom ON app.device_trail USING gist (geom);

CREATE TABLE app.trail_batch (               -- idempotency ledger for putTrailBatch
  org_id      uuid NOT NULL,
  device_id   uuid NOT NULL,
  batch_id    text NOT NULL,
  sha256      bytea NOT NULL CHECK (length(sha256) = 32),
  n_points    int NOT NULL,
  received_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, device_id, batch_id),
  FOREIGN KEY (org_id, device_id) REFERENCES app.device (org_id, id)
);
"""

# 09 §3.4, verbatim loop. Later migrations that add a tenant table re-run it for that table.
RLS_LOOP = r"""
DO $$
DECLARE t regclass;
BEGIN
  FOR t IN
    SELECT c.oid::regclass FROM pg_class c
    JOIN pg_namespace n ON n.oid = c.relnamespace
    JOIN pg_attribute a ON a.attrelid = c.oid AND a.attname = 'org_id' AND NOT a.attisdropped
    WHERE n.nspname = 'app' AND c.relkind IN ('r','p')
      AND NOT EXISTS (SELECT 1 FROM pg_policies p WHERE p.schemaname = 'app'
                      AND p.tablename = c.relname AND p.policyname = 'tenant_isolation')
  LOOP
    EXECUTE format('ALTER TABLE %s ENABLE ROW LEVEL SECURITY', t);
    EXECUTE format('ALTER TABLE %s FORCE ROW LEVEL SECURITY', t);
    EXECUTE format($p$CREATE POLICY tenant_isolation ON %s AS PERMISSIVE FOR ALL TO fv_app
                      USING (org_id = (SELECT app.current_org()))
                      WITH CHECK (org_id = (SELECT app.current_org()))$p$, t);
    EXECUTE format('GRANT SELECT, INSERT, UPDATE, DELETE ON %s TO fv_app', t);
  END LOOP;
END $$;
"""

POLICIES = r"""
-- org has no org_id column. RLS is ENABLED but deliberately not FORCED (deviation from 09 §3.4):
-- with FORCE, the SECURITY DEFINER lookup below (owned by fv_owner) would see no rows either.
-- fv_app is not the owner, so it is still limited to its own org row.
ALTER TABLE app.org ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON app.org FOR SELECT TO fv_app USING (id = (SELECT app.current_org()));
GRANT SELECT ON app.org TO fv_app;

-- The only way from a token's organization claim (a selector, 11 §3.1) to an org id before any
-- tenant context exists. Returns NULL for unknown or disabled orgs.
CREATE FUNCTION app.resolve_org(p_kc_org_id text, p_alias text) RETURNS uuid
  LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, app, pg_temp AS
$$ SELECT id FROM app.org
   WHERE disabled_at IS NULL
     AND ((p_kc_org_id IS NOT NULL AND kc_org_id = p_kc_org_id) OR (p_alias IS NOT NULL AND slug = p_alias))
   ORDER BY (kc_org_id = p_kc_org_id) DESC NULLS LAST
   LIMIT 1 $$;
REVOKE ALL ON FUNCTION app.resolve_org(text, text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION app.resolve_org(text, text) TO fv_app;

-- Field workers see only their own sessions (restrictive = AND-ed with tenant_isolation; 09 §3.4).
CREATE POLICY fw_own_sessions ON app.session AS RESTRICTIVE FOR SELECT TO fv_app
  USING (NOT app.has_role('field_worker') OR app.has_role('supervisor') OR app.has_role('auditor')
         OR user_id = (SELECT app.current_user_id()));

-- Ledgers are append-only for the api.
REVOKE UPDATE, DELETE ON app.audio_chunk, app.session_events_part, app.trail_batch FROM fv_app;
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(HELPERS)
    op.execute(TABLES)
    op.execute(RLS_LOOP)
    op.execute(POLICIES)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
