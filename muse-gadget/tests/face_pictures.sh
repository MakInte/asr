#!/bin/bash
# Draws the gadget's main screen on this Mac in several states, with the
# firmware's own screen code: ./tests/face_pictures.sh [OUT_DIR]
set -euo pipefail
cd "$(dirname "$0")/.."
O="${1:-out/pictures/face}"; B=out/sim
[ -f out/deps/lvgl/lvgl.h ] || { echo "Run ./test.sh first: it fetches LVGL." >&2; exit 1; }
mkdir -p "$O" $B
{ cmake -S sdk/esp32/simulator -B $B -G Ninja -DCMAKE_BUILD_TYPE=Release -DCMAKE_C_FLAGS=-DMUSE_SIM_PLAIN_FACE \
    -DFETCHCONTENT_SOURCE_DIR_LVGL="$PWD/out/deps/lvgl" && cmake --build $B --target muse_simulator; } > $B/log 2>&1 ||
    { grep -E "error:" $B/log | head -20; exit 1; }
shot() {
    printf 'face=idle\ncaption=\nwifi=connected\nble=connected\npaired=true\nbattery=72\nusb=false\nclock=10:09\n%b\nadvance=2500\n' "$2" > "$O/$1.txt"
    MUSE_SIM_BOARD=w175 SDL_VIDEODRIVER=dummy SDL_AUDIODRIVER=dummy $B/muse_simulator --headless \
        --scenario "$O/$1.txt" --screenshot "$O/$1.ppm" > "$O/$1.log" 2>&1 || { cat "$O/$1.log"; exit 1; }
    .venv/bin/python tests/ppm2png.py "$O/$1.ppm" "$O/$1.png"; rm "$O/$1".{ppm,txt,log}
}
shot ready "" & shot unpaired 'paired=false\nble=advertising\nble_name=MuseGadget-123456' &
shot charging 'battery=64\ncharging=true\nusb=true' & shot low 'battery=18' & shot very_low 'battery=7' &
shot full 'battery=100\nusb=true\ncharging=true\nspeaker=false' & shot offline 'wifi=off\nble=off' &
shot listening 'face=listening\nring=true' & shot caption 'face=speaking\ncaption=You have two meetings today' &
shot no_battery 'battery=-1\nusb=true' &
for j in $(jobs -p); do wait "$j"; done
echo "pictures: $O"
