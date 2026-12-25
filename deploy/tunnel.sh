#!/usr/bin/env bash
# Expose the dev stack (Caddy on 127.0.0.1:$FV_HTTP_PORT) over HTTPS for the phone (plan 13 P9, 08 F15:
# no LAN IPs). No secrets live in this repo: they come from deploy/.env or the environment.
#
#   deploy/tunnel.sh cloudflare   Named Cloudflare Tunnel. Needs CLOUDFLARE_TUNNEL_TOKEN (Zero Trust >
#                                 Networks > Tunnels > your tunnel > token) and a public hostname on that
#                                 tunnel routed to http://caddy:80. Runs cloudflared as the compose
#                                 `tunnel` service, so it reaches Caddy on the Compose network.
#   deploy/tunnel.sh tailscale    Tailscale Funnel on this Mac (needs `tailscale` logged in and Funnel
#                                 enabled for the tailnet). URL: https://<machine>.<tailnet>.ts.net
#   deploy/tunnel.sh stop         Stop whichever is running.
#
# FV_PUBLIC_URL in deploy/.env must be the tunnel's https origin BEFORE `up.sh`: Keycloak writes it into
# every token's `iss` and the api checks it. Changing it means `docker compose up -d` again.
# Quick tunnels (trycloudflare.com) get a new hostname each run, so they are not supported.
set -euo pipefail
cd "$(dirname "$0")"
[[ -e .env ]] && { set -a; source .env; set +a; }
port="${FV_HTTP_PORT:-8088}"

check_public_url() {
  [[ "${FV_PUBLIC_URL:-}" == https://* ]] || {
    echo "set FV_PUBLIC_URL in deploy/.env to the tunnel's https origin, then re-run deploy/up.sh" >&2; exit 1; }
}

case "${1:-}" in
  cloudflare)
    check_public_url
    [[ -n "${CLOUDFLARE_TUNNEL_TOKEN:-}" ]] || { echo "CLOUDFLARE_TUNNEL_TOKEN is not set" >&2; exit 1; }
    docker compose --profile tunnel up -d tunnel
    echo "cloudflared running; the phone uses ${FV_PUBLIC_URL}/api/v1 and ${FV_PUBLIC_URL}/auth"
    ;;
  tailscale)
    check_public_url
    command -v tailscale >/dev/null || { echo "tailscale CLI not found" >&2; exit 1; }
    tailscale funnel --bg "http://127.0.0.1:${port}"
    tailscale funnel status
    ;;
  stop)
    docker compose --profile tunnel stop tunnel 2>/dev/null || true
    command -v tailscale >/dev/null && tailscale funnel reset 2>/dev/null || true
    ;;
  *)
    sed -n '2,17p' "$0"; exit 2 ;;
esac
