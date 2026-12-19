#!/usr/bin/env bash
# Writes deploy/.env with fresh random secrets (never committed). Refuses to overwrite.
set -euo pipefail
cd "$(dirname "$0")"
[[ -e .env ]] && { echo "deploy/.env exists; delete it first to regenerate" >&2; exit 1; }
hex() { openssl rand -hex "$1"; }
pw() { openssl rand -base64 24 | tr -d '/+=' ; }
# The keystore Gradle signs debug builds with: ANDROID_USER_HOME, else the XDG location, else ~/.android.
debug_digest() {
  local ks
  for ks in "${ANDROID_USER_HOME:+$ANDROID_USER_HOME/debug.keystore}" "${XDG_CONFIG_HOME:-$HOME/.config}/.android/debug.keystore" \
            "$HOME/.android/debug.keystore"; do
    [[ -n "$ks" && -f "$ks" ]] || continue
    keytool -list -v -keystore "$ks" -storepass android 2>/dev/null | awk '/SHA256:/ {gsub(":", "", $2); print tolower($2); exit}'
    return
  done
}
digest=$(command -v keytool >/dev/null && debug_digest || true)
apps=""
[[ -n "$digest" ]] && apps="fieldvoice.app.fieldcrew:$digest,fieldvoice.capture.sdk.test:$digest"
[[ -z "$apps" ]] && echo "no keytool or debug keystore: set FV_ATTESTATION_APPS in deploy/.env by hand" >&2
umask 077
sed -e "s|^FV_DB_SUPERUSER_PASSWORD=.*|FV_DB_SUPERUSER_PASSWORD=$(pw)|" \
    -e "s|^FV_DB_MIGRATE_PASSWORD=.*|FV_DB_MIGRATE_PASSWORD=$(pw)|" \
    -e "s|^FV_DB_APP_PASSWORD=.*|FV_DB_APP_PASSWORD=$(pw)|" \
    -e "s|^KC_DB_PASSWORD=.*|KC_DB_PASSWORD=$(pw)|" \
    -e "s|^KC_ADMIN_PASSWORD=.*|KC_ADMIN_PASSWORD=$(pw)|" \
    -e "s|^FV_DEV_PASSWORD=.*|FV_DEV_PASSWORD=$(pw)|" \
    -e "s|^FV_DPOP_NONCE_SECRET=.*|FV_DPOP_NONCE_SECRET=$(hex 32)|" \
    -e "s|^FV_RECEIPT_KEY_SECRET=.*|FV_RECEIPT_KEY_SECRET=$(hex 32)|" \
    -e "s|^FV_CONTENT_KEY_SECRET=.*|FV_CONTENT_KEY_SECRET=$(hex 32)|" \
    -e "s|^FV_KC_GUESTS_SECRET=.*|FV_KC_GUESTS_SECRET=$(hex 32)|" \
    -e "s|^FV_UNWRAP_TOKEN=.*|FV_UNWRAP_TOKEN=$(hex 32)|" \
    -e "s|^FV_ATTESTATION_APPS=.*|FV_ATTESTATION_APPS=$apps|" \
    -e "s|^FV_S3_ACCESS_KEY_ID=.*|FV_S3_ACCESS_KEY_ID=fv$(hex 12)|" \
    -e "s|^FV_S3_SECRET_ACCESS_KEY=.*|FV_S3_SECRET_ACCESS_KEY=$(hex 32)|" \
    .env.example > .env
echo "wrote deploy/.env; set FV_PUBLIC_URL to your tunnel's https origin before exposing it"
