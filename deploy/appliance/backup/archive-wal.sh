#!/bin/sh
# Postgres archive_command (plan 6.3): archive-wal.sh %p %f. Copies one WAL segment, gzipped, to the backup
# disk or NAS mounted at /backup. archive_timeout=60 makes Postgres hand over a segment at least once a
# minute while anything is written, so at most about a minute of commits lives only on the database disk.
#
# Never overwrites: a segment already archived with the same bytes is success (Postgres may retry after a
# crash), different bytes are an error, which Postgres keeps retrying and monitoring sees in pg_stat_archiver.
set -eu
path=$1 name=$2 dir=${FV_WAL_ARCHIVE_DIR:-/backup/wal}
test -d "$dir" || { echo "archive-wal: $dir is missing (backup disk not mounted?)" >&2; exit 1; }
if [ -f "$dir/$name.gz" ]; then
  gzip -dc "$dir/$name.gz" | cmp -s - "$path" && exit 0
  echo "archive-wal: $name is already archived with different contents" >&2
  exit 1
fi
gzip -c "$path" > "$dir/.$name.gz.tmp"
sync "$dir/.$name.gz.tmp" 2>/dev/null || sync
mv "$dir/.$name.gz.tmp" "$dir/$name.gz"
