#!/bin/bash
# ./token.sh                 save your token, and give it to the gadget plugged in
# ./token.sh send [SERIAL]   give the saved token to a gadget
# Saves your Muse SDK token where Meta's build looks for it: outside this
# project, readable only by you. Get one at
# https://gadgets.muse.ai/settings/sdk-tokens
set -euo pipefail
umask 077
cd "$(dirname "$0")"
if [ "${1:-}" = send ]; then shift; exec .venv/bin/python send-token.py "$@"; fi
D="$HOME/.config/muse-gadgets"
printf 'Paste your SDK token (it stays hidden), then press Return: '
read -rs T; echo
[[ "$T" =~ ^mgst_[A-Za-z0-9_-]+$ ]] || { echo "That isn't a token: they start with mgst_. Nothing was saved." >&2; exit 1; }
mkdir -p "$D"; chmod 700 "$D"
printf 'CONFIG_GADGET_SDK_TOKEN="%s"\n' "$T" > "$D/sdkconfig.sdk_token"
chmod 600 "$D/sdkconfig.sdk_token"
echo "Saved. Giving it to the gadget over USB..."
exec .venv/bin/python send-token.py
