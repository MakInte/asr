#!/bin/sh
# Postgres restore_command (plan 6.3): restore-wal.sh %f %p. Fails when the archive has no such file, which
# is how Postgres learns it has reached the end of the archive.
set -eu
dir=${FV_WAL_ARCHIVE_DIR:-/backup/wal}
test -f "$dir/$1.gz" || exit 1
gzip -dc "$dir/$1.gz" > "$2"
