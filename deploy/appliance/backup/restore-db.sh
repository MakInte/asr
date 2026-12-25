#!/bin/sh
# Puts the database back from the backup disk (plan 6.3): restore-db.sh [BACKUP|latest] [TARGET_TIME].
# Run in a one-off db container with the (empty) data volume and /backup mounted, the database stopped:
#
#   docker compose run --rm --no-deps --entrypoint /fieldvoice/backup/restore-db.sh db latest
#
# Unpacks the base backup into $PGDATA and sets it to replay the WAL archive up to its end (or TARGET_TIME,
# e.g. '2026-12-19 14:30:00+00'), then promote. The next `docker compose up -d db` does the replay.
set -eu
if [ "$(id -u)" = 0 ]; then
  mkdir -p "$PGDATA" && chown postgres:postgres "$PGDATA" && chmod 700 "$PGDATA"
  exec gosu postgres "$0" "$@"
fi
name=${1:-latest} target=${2:-}
[ "$name" = latest ] && name=$(sed -n 's/.*"name": "\([0-9TZ]*\)".*/\1/p' /backup/base/latest.json)
src="/backup/base/$name"
test -f "$src/base.tar.gz" || { echo "restore-db: no base backup $src" >&2; exit 1; }
if [ -n "$(ls -A "$PGDATA")" ]; then
  echo "restore-db: $PGDATA is not empty; move the old data away first" >&2
  exit 1
fi
tar -xzf "$src/base.tar.gz" -C "$PGDATA"
{
  echo "restore_command = '/fieldvoice/backup/restore-wal.sh %f %p'"
  echo "recovery_target_action = 'promote'"
  [ -n "$target" ] && echo "recovery_target_time = '$target'"
} >> "$PGDATA/postgresql.auto.conf"
touch "$PGDATA/recovery.signal"
chmod 700 "$PGDATA"
echo "restore-db: $name unpacked; start the db to replay the WAL archive${target:+ up to $target}"
