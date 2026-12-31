#!/bin/bash
# ./build.sh              the voice firmware, and the apps
# ./build.sh handsfree    the same with the wake word (costs battery life)
# ./build.sh apps         only the apps, into out/apps
set -euo pipefail
cd "$(dirname "$0")"
. ./lib.sh
W="${1:-voice}"

mkdir -p out/apps
A=sdk/esp32/components/muse_apps/sdk
.venv/bin/python $A/build.py apps/pocket -o out/apps/pocket.wasm
for a in timer stopwatch chat; do   # Meta's own, from the SDK
    .venv/bin/python $A/build.py $A/examples/$a.c -o out/apps/$a.wasm
done
[ "$W" = apps ] && exit 0

kind "$W"
[ -f "$HOME/.config/muse-gadgets/sdkconfig.sdk_token" ] ||
    echo "Note: no SDK token yet, so this build can't pair with Muse until you run ./token.sh with the gadget plugged in."
D=$(bash sdk/esp32/tools/muse/board.sh dir s3)
# The build asks Espressif's component server about versions: wait out a short
# network dropout rather than fail on it.
for try in 1 2 3; do
    for _ in 1 2 3 4 5 6; do
        curl -sf -m 5 -o /dev/null https://components-file.espressif.com/components/espressif/cjson.json && break
        sleep 3
    done
    bash sdk/esp32/tools/muse/board.sh build s3 && break
    [ $try -lt 3 ] && grep -q "Cannot establish a connection" "$D/muse_build.log" ||
        { echo "The build failed: see $D/muse_build.log" >&2; exit 1; }
    echo "The network dropped out; trying again in 20 seconds." >&2
    sleep 20
done
echo "$W firmware: $(($(stat -f %z "$D/muse-gadget.bin") / 1024)) KB of the 4096 KB slot, in $D"
