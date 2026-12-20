#!/bin/sh
# First start of the db container only: the replication role the backup service connects as (plan 6.3).
# Skipped when FV_DB_BACKUP_PASSWORD is unset (the development stack has no backup service).
set -eu
[ -n "${FV_DB_BACKUP_PASSWORD:-}" ] || exit 0
psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d postgres -v pw="$FV_DB_BACKUP_PASSWORD" <<'SQL'
CREATE ROLE fv_backup LOGIN REPLICATION PASSWORD :'pw';
SQL
echo "host replication fv_backup all scram-sha-256" >> "$PGDATA/pg_hba.conf"
