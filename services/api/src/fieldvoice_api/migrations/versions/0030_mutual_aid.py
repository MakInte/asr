"""Mutual-aid onboarding (plan 3.7).

* `enrolment_code`: a supervisor's time-limited code for one storm event and one territory, with the
  work functions (and optionally the crew) its guests get, how long their accounts last and how many
  may use it. Only the code's SHA-256 is stored.
* `guest_account`: a "storm guest" made from a code: the Keycloak-local account, who they said they are,
  and when it ends. The hourly job disables ended accounts in Keycloak.
* `app.redeem_enrolment_code(sha256)`: the only way a code is read without an org context (the guest has
  no token yet). SECURITY DEFINER like `app.resolve_org`: it finds the code, says why it can't be used
  (`unknown`, `expired`, `revoked`, `used_up`, `storm_closed`) or counts the use and returns what it grants.
* The api may now write `user_access`, but only guest rows (with an end and a territory), so no request
  can widen a normal user's access; the admin CLI (fv_owner) still sets everything else.

Revision ID: 0030
Revises: 0029
"""

from alembic import op

revision = "0030"
down_revision = "0029"
branch_labels = None
depends_on = None

SQL = r"""
CREATE TABLE app.enrolment_code (
  org_id          uuid NOT NULL REFERENCES app.org (id),
  id              text NOT NULL DEFAULT app.new_id('enr') CHECK (id ~ '^enr_[0-9a-f]{32}$'),
  code_sha256     bytea NOT NULL UNIQUE CHECK (length(code_sha256) = 32),
  storm_event_id  text NOT NULL,
  territory_id    text NOT NULL,
  work_functions  text[] NOT NULL DEFAULT '{}',
  crew_id         text,
  guest_hours     int NOT NULL CHECK (guest_hours BETWEEN 1 AND 720),
  max_uses        int NOT NULL CHECK (max_uses BETWEEN 1 AND 500),
  uses            int NOT NULL DEFAULT 0 CHECK (uses >= 0),
  expires_at      timestamptz NOT NULL,
  revoked_at      timestamptz,
  note            text CHECK (length(note) <= 200),
  created_by      uuid NOT NULL,
  created_at      timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, id),
  FOREIGN KEY (org_id, storm_event_id) REFERENCES app.storm_event (org_id, id),
  FOREIGN KEY (org_id, territory_id) REFERENCES app.territory (org_id, id),
  FOREIGN KEY (org_id, crew_id) REFERENCES app.crew (org_id, id),
  FOREIGN KEY (org_id, created_by) REFERENCES app.app_user (org_id, id),
  CHECK (uses <= max_uses),
  CHECK (expires_at > created_at)
);

CREATE TABLE app.guest_account (
  org_id       uuid NOT NULL REFERENCES app.org (id),
  user_id      uuid NOT NULL,
  code_id      text NOT NULL,
  kc_user_id   text NOT NULL,
  username     text NOT NULL,
  company      text NOT NULL CHECK (length(company) BETWEEN 1 AND 200),
  expires_at   timestamptz NOT NULL,
  disabled_at  timestamptz,
  created_at   timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, user_id),
  UNIQUE (org_id, username),
  FOREIGN KEY (org_id, user_id) REFERENCES app.app_user (org_id, id),
  FOREIGN KEY (org_id, code_id) REFERENCES app.enrolment_code (org_id, id)
);
CREATE INDEX guest_account_ending ON app.guest_account (expires_at) WHERE disabled_at IS NULL;

DO $$
DECLARE t text;
BEGIN
  FOREACH t IN ARRAY ARRAY['enrolment_code', 'guest_account'] LOOP
    EXECUTE format('ALTER TABLE app.%I ENABLE ROW LEVEL SECURITY', t);
    EXECUTE format('ALTER TABLE app.%I FORCE ROW LEVEL SECURITY', t);
    EXECUTE format('CREATE POLICY tenant_isolation ON app.%I AS PERMISSIVE FOR ALL TO fv_app '
                   'USING (org_id = (SELECT app.current_org())) WITH CHECK (org_id = (SELECT app.current_org()))', t);
    EXECUTE format('CREATE POLICY admin_cli ON app.%I AS PERMISSIVE FOR ALL TO fv_owner USING (true) WITH CHECK (true)', t);
  END LOOP;
END $$;
GRANT SELECT, INSERT, UPDATE ON app.enrolment_code, app.guest_account TO fv_app;

-- Guest rows only (an end and a territory): the api can't widen anyone else's access.
GRANT INSERT, UPDATE ON app.user_access TO fv_app;
CREATE POLICY guest_rows_insert ON app.user_access AS RESTRICTIVE FOR INSERT TO fv_app
  WITH CHECK (expires_at IS NOT NULL AND territory_ids IS NOT NULL);
CREATE POLICY guest_rows_update ON app.user_access AS RESTRICTIVE FOR UPDATE TO fv_app
  USING (expires_at IS NOT NULL AND territory_ids IS NOT NULL)
  WITH CHECK (expires_at IS NOT NULL AND territory_ids IS NOT NULL);

CREATE FUNCTION app.redeem_enrolment_code(p_sha256 bytea)
  RETURNS TABLE (status text, org_id uuid, code_id text, storm_event_id text, territory_id text,
                 work_functions text[], crew_id text, guest_hours int)
  LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = pg_catalog, app, pg_temp AS
$$
DECLARE c app.enrolment_code;
BEGIN
  SELECT * INTO c FROM app.enrolment_code e WHERE e.code_sha256 = p_sha256 FOR UPDATE;
  IF NOT FOUND THEN
    RETURN QUERY SELECT 'unknown'::text, NULL::uuid, NULL::text, NULL::text, NULL::text, NULL::text[], NULL::text, NULL::int;
    RETURN;
  END IF;
  status := CASE
    WHEN c.revoked_at IS NOT NULL THEN 'revoked'
    WHEN c.expires_at <= now() THEN 'expired'
    WHEN c.uses >= c.max_uses THEN 'used_up'
    WHEN EXISTS (SELECT 1 FROM app.org o WHERE o.id = c.org_id AND o.disabled_at IS NOT NULL) THEN 'unknown'
    WHEN NOT EXISTS (SELECT 1 FROM app.storm_event s WHERE s.org_id = c.org_id AND s.id = c.storm_event_id
                     AND s.status = 'active') THEN 'storm_closed'
    ELSE 'ok' END;
  IF status = 'ok' THEN
    UPDATE app.enrolment_code e SET uses = e.uses + 1 WHERE e.org_id = c.org_id AND e.id = c.id;
  END IF;
  RETURN QUERY SELECT status, c.org_id, c.id, c.storm_event_id, c.territory_id, c.work_functions, c.crew_id,
                      c.guest_hours;
END
$$;
REVOKE ALL ON FUNCTION app.redeem_enrolment_code(bytea) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION app.redeem_enrolment_code(bytea) TO fv_app;
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
