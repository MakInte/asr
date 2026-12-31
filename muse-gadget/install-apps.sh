#!/bin/bash
# ./install-apps.sh [PORT] [APP...]   puts the built apps on the gadget over USB
# (all of them, or those named: pocket timer stopwatch chat). First turn on
# Run apps in the gadget's Settings.
set -euo pipefail
cd "$(dirname "$0")"
P=()
case "${1:-}" in /dev/*) P=(--port "$1"); shift ;; esac
[ $# -gt 0 ] || set -- pocket timer stopwatch chat
for a in "$@"; do
    [ -f "out/apps/$a.wasm" ] || { echo "No out/apps/$a.wasm: run ./build.sh apps" >&2; exit 1; }
    .venv/bin/python sdk/esp32/tools/muse/app.py ${P[@]+"${P[@]}"} --install-file "out/apps/$a.wasm"
done
