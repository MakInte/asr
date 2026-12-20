#!/bin/sh
# One full backup (plan 6.3) into /backup/base/<UTC time>/: pg_basebackup in tar format, gzipped, without WAL
# (the WAL comes from the archive), checked with pg_verifybackup. Keeps the newest $FV_BASE_BACKUP_KEEP
# (default 7) and drops archived WAL older than the oldest one kept. Writes /backup/base/latest.json, which
# monitoring reads for the backup's age (plan 6.4).
#
# Connects as the replication role fv_backup ($PGPASSWORD) to $PGHOST (default db).
set -eu
base=/backup/base keep=${FV_BASE_BACKUP_KEEP:-7}
ts=$(date -u +%Y%m%dT%H%M%SZ)
work="$base/.$ts.partial"
mkdir -p "$work"
started=$(date -u +%Y-%m-%dT%H:%M:%SZ)
pg_basebackup -h "${PGHOST:-db}" -U fv_backup -w -D "$work" -Ft -z -X none -c fast -l "birdseye $ts"
pg_verifybackup -n "$work"
start_wal=$(tar -xzOf "$work/base.tar.gz" backup_label | sed -n 's/^START WAL LOCATION: .* (file \([0-9A-F]*\))$/\1/p')
test -n "$start_wal"
bytes=$(du -sk "$work" | cut -f1)
finished=$(date -u +%Y-%m-%dT%H:%M:%SZ)
printf '{"name": "%s", "started_at": "%s", "finished_at": "%s", "start_wal": "%s", "kbytes": %s}\n' \
  "$ts" "$started" "$finished" "$start_wal" "$bytes" > "$work/meta.json"
mv "$work" "$base/$ts"
# latest.json is world-readable in a 0711 directory: the ops exporter (plan 6.4) reads it by name for the
# backup-age alarm and can neither list the directory nor open a backup.
cp "$base/$ts/meta.json" "$base/.latest.json.tmp" && chmod 644 "$base/.latest.json.tmp" \
  && mv "$base/.latest.json.tmp" "$base/latest.json"

# Retention: the newest $keep backups; WAL before the oldest kept one's start is no longer needed.
ls -1 "$base" | grep -E '^[0-9]{8}T[0-9]{6}Z$' | sort -r | tail -n +"$((keep + 1))" | while read -r old; do
  rm -rf "${base:?}/$old"
done
oldest=$(ls -1 "$base" | grep -E '^[0-9]{8}T[0-9]{6}Z$' | sort | head -n 1)
oldest_wal=$(sed -n 's/.*"start_wal": "\([0-9A-F]*\)".*/\1/p' "$base/$oldest/meta.json")
pg_archivecleanup -x .gz "${FV_WAL_ARCHIVE_DIR:-/backup/wal}" "$oldest_wal"
rm -rf "$base"/.*.partial 2>/dev/null || true
echo "base backup $ts done ($bytes kB, WAL from $start_wal)"
