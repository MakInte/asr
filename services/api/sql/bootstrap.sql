-- Run once by the platform superuser, connected to the `fieldvoice` database (09 §3.1). Not Alembic.
-- psql variables: pw_mig, pw_app. Example:
--   psql -v pw_mig="$FV_DB_MIGRATE_PASSWORD" -v pw_app="$FV_DB_APP_PASSWORD" -d fieldvoice -f bootstrap.sql
-- Tests substitute the two variables themselves (tests/conftest.py).

CREATE ROLE fv_owner NOLOGIN;                                   -- owns schema app, its tables and functions
CREATE ROLE fv_migrate LOGIN IN ROLE fv_owner PASSWORD :'pw_mig';  -- Alembic; does SET ROLE fv_owner
CREATE ROLE fv_app LOGIN NOSUPERUSER NOBYPASSRLS NOCREATEDB NOCREATEROLE NOINHERIT
                   PASSWORD :'pw_app';                          -- api; never an owner, always under RLS

CREATE EXTENSION IF NOT EXISTS postgis;
CREATE SCHEMA app AUTHORIZATION fv_owner;
CREATE SCHEMA jobs AUTHORIZATION fv_owner;                      -- the job queue (migration 0017)
GRANT USAGE ON SCHEMA app TO fv_app;
ALTER ROLE fv_app SET search_path = app, public, jobs;   -- jobs: the Procrastinate queue (migration 0017)
ALTER ROLE fv_app SET statement_timeout = '30s';
ALTER ROLE fv_app SET idle_in_transaction_session_timeout = '60s';
