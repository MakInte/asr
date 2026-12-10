#!/usr/bin/env bash
# One-time Garage setup for the single dev node: layout, the api's key (from .env) and bucket fv-audio.
# Idempotent. The Garage image has no shell, so this drives its CLI through `docker compose exec`.
set -euo pipefail
cd "$(dirname "$0")"
set -a; source .env; set +a
g() { docker compose exec -T s3 /garage "$@"; }

for _ in $(seq 1 30); do g status >/dev/null 2>&1 && break; sleep 1; done
node=$(g node id -q | cut -d@ -f1)
if g layout show 2>/dev/null | grep -q "No nodes currently have a role"; then
  g layout assign -z dev -c 10G "$node"
  g layout apply --version 1
fi
g key info fv-api >/dev/null 2>&1 || g key import --yes -n fv-api "$FV_S3_ACCESS_KEY_ID" "$FV_S3_SECRET_ACCESS_KEY"
g bucket info fv-audio >/dev/null 2>&1 || g bucket create fv-audio
g bucket allow --read --write fv-audio --key fv-api
echo "garage: bucket fv-audio ready for key fv-api"
