#!/usr/bin/env bash
# Start the dev stack and finish the one-time setup. Safe to re-run.
set -euo pipefail
cd "$(dirname "$0")"
[[ -e .env ]] || ./gen-env.sh
docker compose up -d --build "$@"
./garage-init.sh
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
