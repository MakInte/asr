"""The events outbox (plan phase 0.4, replaces FCM, T5.15): `app.event` and `app.event_head`.

An event says only that something of a kind changed for someone: `{"t": "sync", "type": "crew_alert"}` on
the wire, never ids, names, places or text (10 §0.8). Phones and dashboards hold a Server-Sent Events
stream (`GET /events/device`, `GET /events/dashboard`) and fetch over their authenticated API calls when
told to. Later adapters (an OMS, a webhook sender) read the same table.

`seq` is per org, gapless, and committed in order: each insert bumps the org's row in `app.event_head`,
whose row lock is held until the transaction ends, so a second writer waits until the first commits or
rolls back. A stream that has delivered `seq` n therefore never sees a later commit with a smaller `seq`,
and `Last-Event-ID` replay is exact. The cost is that event-writing transactions of one org serialize from
the insert to the commit, so callers emit last.

`app.event_heads()` gives the api's single poller every org's head without content or tenant context.

Revision ID: 0016
Revises: 0015
"""

from alembic import op

revision = "0016"
down_revision = "0015"
branch_labels = None
depends_on = None

SQL = r"""
CREATE TABLE app.event_head (
  org_id  uuid PRIMARY KEY REFERENCES app.org (id),
  seq     bigint NOT NULL CHECK (seq >= 0),       -- the org's newest event
  oldest  bigint NOT NULL DEFAULT 1                -- the oldest kept; older ones were pruned
);

CREATE TABLE app.event (
  org_id     uuid NOT NULL REFERENCES app.org (id),
  seq        bigint NOT NULL CHECK (seq >= 1),
  audience   text NOT NULL CHECK (audience IN ('device', 'dashboard')),
  user_id    uuid,                                 -- only this user's streams; NULL: everyone in the audience
  device_id  uuid,                                 -- only this device's stream (audience 'device')
  type       text NOT NULL CHECK (type ~ '^[a-z][a-z0-9_]{0,47}$'),
  high       boolean NOT NULL DEFAULT false,       -- something to review now (08 F9)
  created_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, seq),
  FOREIGN KEY (org_id, user_id) REFERENCES app.app_user (org_id, id),
  FOREIGN KEY (org_id, device_id) REFERENCES app.device (org_id, id),
  CHECK (device_id IS NULL OR audience = 'device')
);
CREATE INDEX event_created ON app.event (org_id, created_at);

DO $$
DECLARE t text;
BEGIN
  FOREACH t IN ARRAY ARRAY['event_head', 'event'] LOOP
    EXECUTE format('ALTER TABLE app.%I ENABLE ROW LEVEL SECURITY', t);
    EXECUTE format('ALTER TABLE app.%I FORCE ROW LEVEL SECURITY', t);
    EXECUTE format($p$CREATE POLICY tenant_isolation ON app.%I AS PERMISSIVE FOR ALL TO fv_app
                      USING (org_id = (SELECT app.current_org()))
                      WITH CHECK (org_id = (SELECT app.current_org()))$p$, t);
  END LOOP;
END $$;
GRANT SELECT, INSERT, UPDATE ON app.event_head TO fv_app;
GRANT SELECT, INSERT, DELETE ON app.event TO fv_app;   -- DELETE: pruning; events are notices, not records

-- The poller's view: counters only. Runs as fv_owner, which may read every org's head and nothing else.
CREATE POLICY head_poll ON app.event_head AS PERMISSIVE FOR SELECT TO fv_owner USING (true);
CREATE FUNCTION app.event_heads() RETURNS TABLE (org_id uuid, seq bigint)
  LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, app, pg_temp AS
$$ SELECT org_id, seq FROM app.event_head $$;
REVOKE ALL ON FUNCTION app.event_heads() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION app.event_heads() TO fv_app;
"""


def upgrade() -> None:
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute(SQL)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
