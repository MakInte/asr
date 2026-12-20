#!/bin/sh
# The backup service (plan 6.3). As root: makes /backup/wal and /backup/base, owned by postgres, so the db
# container's archive_command can write, and /backup/objects for objects-backup (the api image's uid 10001;
# `birdseye install` makes all three too); then, as postgres, takes a base backup whenever the newest one is
# older than $FV_BASE_BACKUP_EVERY seconds (default 86400) and checks again every 5 minutes. A failed backup
# is retried on the next check; the age of latest.json alarms in monitoring meanwhile.
set -eu
if [ "$(id -u)" = 0 ]; then
  mkdir -p /backup/wal /backup/base /backup/objects
  chown postgres:postgres /backup/wal /backup/base
  chown 10001 /backup/objects
  chmod 700 /backup/wal /backup/objects
  chmod 711 /backup/base   # the ops exporter reads base/latest.json by name
  exec gosu postgres "$0" "$@"
fi
every=${FV_BASE_BACKUP_EVERY:-86400}
while :; do
  last=0
  [ -f /backup/base/latest.json ] && last=$(stat -c %Y /backup/base/latest.json)
  if [ $(( $(date +%s) - last )) -ge "$every" ]; then
    /fieldvoice/backup/base-backup.sh || echo "base backup failed; retrying in 5 minutes" >&2
  fi
  sleep 300
done
