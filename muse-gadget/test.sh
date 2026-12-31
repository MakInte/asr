#!/bin/bash
# Tests the Pocket app on this Mac, with no gadget: the SDK's real screen code,
# a pretend finger, and the clock checked against the Mac's time zone data.
# Pictures of each page land in out/pictures.
set -euo pipefail
cd "$(dirname "$0")"
[ -d sdk/esp32 ] || { echo "Run ./setup.sh first." >&2; exit 1; }
B=out/test
# LVGL 9.6.0, checked against the hash the SDK pins. CMake's own download of
# it can stall, so fetch it here.
SHA=b20ee3acc1bba13c62d854f9ebd62e4c51e0b443b1e0225892e86442defa84df
L=out/deps/lvgl
if [ ! -f $L/lvgl.h ]; then
    mkdir -p $L
    curl -fL --retry 5 --speed-limit 20000 --speed-time 15 -sS -o out/deps/lvgl.tgz \
        https://codeload.github.com/lvgl/lvgl/tar.gz/refs/tags/v9.6.0
    echo "$SHA  out/deps/lvgl.tgz" | shasum -a 256 -c -
    tar -xzf out/deps/lvgl.tgz -C $L --strip-components 1
    rm out/deps/lvgl.tgz
fi
mkdir -p $B out/pictures
cmake -S tests -B $B -G Ninja -DCMAKE_BUILD_TYPE=Debug -DFETCHCONTENT_SOURCE_DIR_LVGL="$PWD/$L" > $B/log 2>&1 &&
    cmake --build $B --target pocket_test >> $B/log 2>&1 || { grep -E -A6 "error|Error" $B/log | head -40; exit 1; }
$B/pocket_test out/pictures
for p in out/pictures/*.ppm; do
    .venv/bin/python tests/ppm2png.py "$p" "${p%.ppm}.png" && rm "$p"
done
echo "pictures: out/pictures"
