#!/usr/bin/env bash
# Start the dev stack and finish the one-time setup. Safe to re-run.
set -euo pipefail
cd "$(dirname "$0")"
[[ -e .env ]] || ./gen-env.sh
# A copied .env.example has known secrets (the Keycloak admin, the S3 keys, the receipt key): refuse it.
placeholders=$(grep -E '^[A-Z0-9_]+=(change-me|0{64})([[:space:]]|$)' .env | cut -d= -f1 || true)
if [[ -n "$placeholders" ]]; then
  echo "deploy/.env still has example values for: $(echo $placeholders)" >&2
  echo "run deploy/gen-env.sh (after moving the old .env away) or set them to random values" >&2
  exit 1
fi
docker compose up -d --build "$@"   # `migrate` creates the S3 buckets (fieldvoice-admin init-store)
port=$(grep -E '^FV_HTTP_PORT=' .env | cut -d= -f2); port=${port%%[[:space:]#]*}
echo "waiting for the api and Keycloak behind Caddy on 127.0.0.1:${port:-8088} ..."
for _ in $(seq 1 120); do
  if curl -fsS "http://127.0.0.1:${port:-8088}/healthz" >/dev/null 2>&1 \
     && curl -fsS "http://127.0.0.1:${port:-8088}/auth/realms/fieldvoice/.well-known/openid-configuration" >/dev/null 2>&1; then
    echo "up: http://127.0.0.1:${port:-8088} (expose it with deploy/tunnel.sh)"; exit 0
  fi
  sleep 2
done
echo "timed out; see: docker compose -f deploy/docker-compose.yml logs" >&2; exit 1
