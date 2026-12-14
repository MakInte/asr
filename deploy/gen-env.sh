#!/usr/bin/env bash
# Writes deploy/.env with fresh random secrets (never committed). Refuses to overwrite.
set -euo pipefail
cd "$(dirname "$0")"
[[ -e .env ]] && { echo "deploy/.env exists; delete it first to regenerate" >&2; exit 1; }
hex() { openssl rand -hex "$1"; }
pw() { openssl rand -base64 24 | tr -d '/+=' ; }
umask 077
sed -e "s|^FV_DB_SUPERUSER_PASSWORD=.*|FV_DB_SUPERUSER_PASSWORD=$(pw)|" \
    -e "s|^FV_DB_MIGRATE_PASSWORD=.*|FV_DB_MIGRATE_PASSWORD=$(pw)|" \
    -e "s|^FV_DB_APP_PASSWORD=.*|FV_DB_APP_PASSWORD=$(pw)|" \
    -e "s|^KC_DB_PASSWORD=.*|KC_DB_PASSWORD=$(pw)|" \
    -e "s|^KC_ADMIN_PASSWORD=.*|KC_ADMIN_PASSWORD=$(pw)|" \
    -e "s|^FV_DEV_PASSWORD=.*|FV_DEV_PASSWORD=$(pw)|" \
    -e "s|^FV_DPOP_NONCE_SECRET=.*|FV_DPOP_NONCE_SECRET=$(hex 32)|" \
    -e "s|^GARAGE_RPC_SECRET=.*|GARAGE_RPC_SECRET=$(hex 32)|" \
    -e "s|^GARAGE_ADMIN_TOKEN=.*|GARAGE_ADMIN_TOKEN=$(pw)|" \
    -e "s|^FV_S3_ACCESS_KEY_ID=.*|FV_S3_ACCESS_KEY_ID=GK$(hex 12)|" \
    -e "s|^FV_S3_SECRET_ACCESS_KEY=.*|FV_S3_SECRET_ACCESS_KEY=$(hex 32)|" \
    .env.example > .env
echo "wrote deploy/.env; set FV_PUBLIC_URL to your tunnel's https origin before exposing it"
