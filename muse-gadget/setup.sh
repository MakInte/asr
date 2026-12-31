#!/bin/bash
# Gets what this project builds with. Safe to run again.
#   - Meta's Muse Gadget SDK at the commit in sdk.lock, into sdk/ (not committed)
#   - ESP-IDF v6.0.3 in ~/.espressif/esp-idf-v6.0.3, beside any other version
#   - the compiler for on-screen apps, in .venv/
# Needs: git, cmake, ninja, python3 (brew install cmake ninja python3). For
# test.sh also: brew install sdl2-compat
set -euo pipefail
cd "$(dirname "$0")"
. ./sdk.lock

[ -d sdk/.git ] || { git init -q sdk; git -C sdk remote add origin "$SDK_URL"; }
if [ "$(git -C sdk rev-parse -q --verify HEAD || true)" != "$SDK_COMMIT" ]; then
    git -C sdk fetch -q --depth 1 origin "$SDK_COMMIT"
    for p in patches/*.patch; do   # off for the new commit, and on again below
        git -C sdk apply -R --check "../$p" 2> /dev/null && git -C sdk apply -R "../$p"
    done
    git -C sdk -c advice.detachedHead=false checkout -q "$SDK_COMMIT"
fi
# This project's own changes to Meta's screens.
for p in patches/*.patch; do
    git -C sdk apply -R --check "../$p" 2> /dev/null || git -C sdk apply "../$p"
done
echo "SDK: $(git -C sdk log -1 --format='%h, %cs')"
# board.sh adds this file to a wake word build of the 1.75C, by its name.
cp config/handsfree-waveshare-s3-175c sdk/esp32/devices/sdkconfig.muse-waveshare-s3-175c-wakeword

IDF="$HOME/.espressif/esp-idf-$IDF_TAG"
if [ ! -f "$IDF/export.sh" ]; then
    git clone -q -b "$IDF_TAG" --depth 1 --recursive --shallow-submodules -j 8 \
        https://github.com/espressif/esp-idf.git "$IDF"
fi
( . "$IDF/export.sh" ) > /dev/null 2>&1 || "$IDF/install.sh" esp32s3
echo "ESP-IDF: $IDF"

[ -x .venv/bin/python ] || python3 -m venv .venv
.venv/bin/pip -q --disable-pip-version-check install --require-hashes -r sdk/esp32/components/muse_apps/sdk/zig.txt
.venv/bin/pip -q --disable-pip-version-check install "pyserial>=3.5,<4"
echo "Ready. Next: ./token.sh, then ./build.sh"
