#!/bin/sh
# First start of the db container only (docker-entrypoint-initdb.d): roles, schema and the Keycloak DB.
set -eu
psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d fieldvoice \
  -v pw_mig="$FV_DB_MIGRATE_PASSWORD" -v pw_app="$FV_DB_APP_PASSWORD" -f /fieldvoice/bootstrap.sql
psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d postgres -v pw_kc="$KC_DB_PASSWORD" <<'SQL'
CREATE ROLE keycloak LOGIN PASSWORD :'pw_kc';
CREATE DATABASE keycloak OWNER keycloak;   -- Keycloak's own DB and role, no app RLS (09 §3.1)
SQL
