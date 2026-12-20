# Restore drill (plan 6.3, SRV-OPS-2)

**Target:** RPO 15 min, RTO 4 h. **Result on the dev box, 2026-12-20: RPO 45.6 s, RTO 27.4 s. Pass.**
Full record: [2026-12-20-9b7e8f.json](2026-12-20-9b7e8f.json). All data is synthetic.

## What it does

`birdseye-restore-drill` (packages/birdseye/src/birdseye/restoredrill.py) runs throwaway containers set up
like the appliance (deploy/appliance/docker-compose.yml), using the same scripts:

1. A primary Postgres (postgis/postgis:18-3.7) with `archive_mode=on`, `archive_timeout=60` and
   `deploy/appliance/backup/archive-wal.sh`, plus the `fv_backup` replication role from
   `deploy/initdb/20-backup.sh`. Loaded with `pgbench -i -s 20` (2,000,000 accounts, synthetic).
2. The `backup` service (`backup-loop.sh`), which takes the first base backup with `base-backup.sh`
   (pg_basebackup, then pg_verifybackup).
3. A SeaweedFS with 500 random 64 KiB objects plus 5 Object-Locked evidence objects (synthetic).
4. For 600 s: a client outside the database container commits a marker row about once a second and logs
   each id and commit time it sees; pgbench adds 20 tps. Halfway through, one object-mirror pass
   (`fieldvoice-admin backup-objects`).
5. **Disaster:** `docker kill` on the primary and the object store; both volumes are deleted.
6. **Restore:** `restore-db.sh latest` into a fresh volume, start Postgres, wait until WAL replay ends and
   the server promotes; a fresh SeaweedFS, then `fieldvoice-admin restore-objects`.

- **RPO** = commit time of the last marker the client saw − time of the newest marker in the restored
  database.
- **RTO** = time from the kill until both the database and the object store answer with the restored data.

## Results

| | |
|---|---|
| Last committed marker / newest restored | 414 / 380 (34 lost, no gaps) |
| RPO | 45.6 s (target 900 s) |
| WAL segments archived | 12 |
| Base backup | 22.5 MB compressed, 31 s to take |
| Database answering after the kill | 10.6 s (unpack 4.2 s, then WAL replay) |
| Object store back, 505 objects / 32.8 MB | 27.4 s after the kill = RTO (target 14,400 s) |

Machine: Apple silicon Mac (Darwin 25.6.0 arm64). Docker Desktop VM with 2 CPUs and 1.9 GiB. The Postgres
image is amd64 and ran under emulation.

## What this does and doesn't show

- The RPO comes from `archive_timeout=60`. Only WAL not yet handed to the archive is lost: up to about a
  minute of commits.
- Objects use a separate RPO. The mirror runs hourly (`FV_OBJECT_BACKUP_EVERY`, default 3600 s), so an
  object written after the last pass is lost. No objects were written after this drill's pass, so this
  run doesn't measure that loss. By design it can be up to an hour. That is beyond the 15-minute target
  if the target covers audio. Setting `FV_OBJECT_BACKUP_EVERY=600` meets 15 minutes at the cost of more listing.
- The database here is small (about 320 MB on disk). The RTO shows the procedure works and how its time
  splits. It doesn't show that a production-size database restores within 4 h. Restore time grows with
  the size of the base backup and with the WAL written since it (at most a day's worth with daily base
  backups). Re-run the drill on the customer's hardware with a realistic `--scale` before quoting an RTO
  for it.
- The "second disk" was a separate Docker volume on the same VM disk. On an appliance,
  `birdseye preflight` refuses a `BIRDSEYE_BACKUP_DIR` on the same device as /srv/birdseye.

## Re-run

    cd packages/birdseye
    uv run --locked birdseye-restore-drill --scale 20 --write-seconds 600 --objects 500 --out ../../evals/backup-drill

It needs `fieldvoice/api:dev` built from the working tree (`docker build -f deploy/api.Dockerfile -t
fieldvoice/api:dev .`). It removes every container and volume it made (`--keep` leaves them).
