"""The job queue (plan phase 0.2): Procrastinate 3.12.0 in schema `jobs`, without NOTIFY; `app.job_step`.

Procrastinate's own schema fires two `pg_notify` calls for every job it inserts (and two when an abort is
requested), from AFTER triggers on `procrastinate_jobs`. NOTIFY takes a cluster-wide lock at commit, so
every transaction that enqueues would queue behind every other one under a burst (architecture report,
M2). The two notify triggers are dropped here; workers poll instead (`jobqueue.py`, `listen_notify=False`,
a short interval for the `safety` class). `tests/test_jobqueue.py` fails if a trigger on a `jobs` table
calls `pg_notify` again, e.g. after a Procrastinate schema upgrade.

The schema is vendored (`migrations/sql/procrastinate-3.12.0-schema.sql`), so this migration replays the
same on a new install whatever Procrastinate version is installed later; a Procrastinate upgrade gets its
own migration with Procrastinate's migration SQL, followed by the same trigger check.

The schema itself comes from `sql/bootstrap.sql` (fv_owner can't create schemas). Its functions name their tables without a schema, so each gets `search_path = jobs, pg_catalog`; the
worker's own unqualified queries rely on fv_app's search path (`sql/bootstrap.sql` adds `jobs`). Jobs hold
ids only, never content, and no RLS: a task sets the tenant context from its `org_id` argument.

`app.job_step` records each step done for a subject (an upload, an import), so a redelivered job does
nothing twice: a step's effects, its row here and the next step's job commit together.

Revision ID: 0017
Revises: 0016
"""

from pathlib import Path

from alembic import op

revision = "0017"
down_revision = "0016"
branch_labels = None
depends_on = None

SCHEMA_SQL = Path(__file__).resolve().parents[1] / "sql" / "procrastinate-3.12.0-schema.sql"

AFTER = r"""
DROP TRIGGER procrastinate_jobs_notify_queue_job_inserted_v1 ON jobs.procrastinate_jobs;
DROP TRIGGER procrastinate_jobs_notify_queue_job_aborted_v1 ON jobs.procrastinate_jobs;
DROP FUNCTION jobs.procrastinate_notify_queue_job_inserted_v1();
DROP FUNCTION jobs.procrastinate_notify_queue_abort_job_v1();

DO $$
DECLARE f regprocedure;
BEGIN
  FOR f IN SELECT p.oid::regprocedure FROM pg_proc p WHERE p.pronamespace = 'jobs'::regnamespace LOOP
    EXECUTE format('ALTER FUNCTION %s SET search_path = jobs, pg_catalog', f);
  END LOOP;
END $$;

GRANT USAGE ON SCHEMA jobs TO fv_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA jobs TO fv_app;
GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA jobs TO fv_app;
GRANT EXECUTE ON ALL FUNCTIONS IN SCHEMA jobs TO fv_app;

CREATE TABLE app.job_step (
  org_id   uuid NOT NULL REFERENCES app.org (id),
  subject  text NOT NULL CHECK (length(subject) BETWEEN 1 AND 128),   -- e.g. a session id or an import id
  step     text NOT NULL CHECK (step ~ '^[a-z][a-z0-9_]{0,47}$'),
  done_at  timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, subject, step)
);
ALTER TABLE app.job_step ENABLE ROW LEVEL SECURITY;
ALTER TABLE app.job_step FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON app.job_step AS PERMISSIVE FOR ALL TO fv_app
  USING (org_id = (SELECT app.current_org())) WITH CHECK (org_id = (SELECT app.current_org()));
GRANT SELECT, INSERT ON app.job_step TO fv_app;
"""


def upgrade() -> None:
    op.execute(r"""DO $$ BEGIN
      IF NOT EXISTS (SELECT 1 FROM pg_namespace WHERE nspname = 'jobs' AND nspowner = 'fv_owner'::regrole) THEN
        RAISE EXCEPTION 'schema jobs is missing: as the superuser run '
          '"CREATE SCHEMA jobs AUTHORIZATION fv_owner; ALTER ROLE fv_app SET search_path = app, public, jobs;" '
          '(sql/bootstrap.sql does both on a new install)';
      END IF;
    END $$""")
    op.execute("SET LOCAL ROLE fv_owner")
    op.execute("SET LOCAL search_path = jobs, pg_catalog")
    op.execute(SCHEMA_SQL.read_text())
    op.execute("SET LOCAL search_path = app, public")
    op.execute(AFTER)


def downgrade() -> None:
    raise NotImplementedError("forward-only")
