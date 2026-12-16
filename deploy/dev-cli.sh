#!/usr/bin/env bash
# Turns the dev realm's password-grant client `fieldvoice-dev-cli` on or off (it is imported off).
#   deploy/dev-cli.sh on     # for curl and deploy/dpop-spike.py against a local stack
#   deploy/dev-cli.sh off    # when done
# A password grant takes a user's password straight to the token endpoint, with no PKCE, no DPoP
# proof and no brute-force friendly login form in front of it, so it stays off whenever the stack is
# reachable from outside. `on` refuses when FV_PUBLIC_URL is https (a tunnel) unless FORCE=1.
set -euo pipefail
cd "$(dirname "$0")"
case "${1:-}" in on) enabled=true ;; off) enabled=false ;; *) echo "usage: $0 on|off" >&2; exit 2 ;; esac
env_value() { grep -E "^$1=" .env | tail -1 | cut -d= -f2- | sed -e 's/[[:space:]]*#.*$//' -e 's/[[:space:]]*$//'; }
if [[ $enabled == true && "$(env_value FV_PUBLIC_URL)" == https://* && "${FORCE:-}" != 1 ]]; then
  echo "FV_PUBLIC_URL is https: the stack is reachable through a tunnel. Stop the tunnel, or FORCE=1." >&2
  exit 1
fi
KC_ADMIN_PASSWORD=$(env_value KC_ADMIN_PASSWORD) docker compose exec -T -e KC_ADMIN_PASSWORD idp bash -c '
  set -euo pipefail
  kc=/opt/keycloak/bin/kcadm.sh
  $kc config credentials --server http://localhost:8080/auth --realm master --user admin \
      --password "$KC_ADMIN_PASSWORD" >/dev/null
  id=$($kc get clients -r fieldvoice -q clientId=fieldvoice-dev-cli --fields id --format csv --noquotes)
  [[ -n "$id" ]] || { echo "no fieldvoice-dev-cli client in the fieldvoice realm" >&2; exit 1; }
  $kc update "clients/$id" -r fieldvoice -s enabled='"$enabled"'
'
echo "fieldvoice-dev-cli: $1"
