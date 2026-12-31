#!/bin/bash
# ./flash.sh list                       the boards plugged in
# ./flash.sh voice|handsfree SERIAL     back up that board, then flash it
#
# The first flash replaces whatever the board runs now. Boards named in
# config/keep-off.txt are refused.
set -euo pipefail
cd "$(dirname "$0")"
boards() {
    .venv/bin/python - <<'PY'
import os
from serial.tools import list_ports
off = {}
if os.path.exists("config/keep-off.txt"):
    for line in open("config/keep-off.txt"):
        serial, _, name = line.partition("#")
        if serial.strip():
            off[serial.strip().upper()] = name.strip() or "kept off"
for p in list_ports.comports():
    if (p.vid, p.pid) == (0x303A, 0x1001):
        s = (p.serial_number or "").upper()
        print(s, p.device, "OFF " + off[s] if s in off else "ok")
PY
}
if [ "${1:-list}" = list ]; then
    L=$(boards); [ -n "$L" ] && echo "$L" || echo "No ESP32-S3 board is plugged in."
    exit 0
fi
. ./lib.sh
kind "$1"
SERIAL=$(printf %s "${2:-}" | tr a-f A-F)
[ -n "$SERIAL" ] || { echo "Which board? ./flash.sh list shows them." >&2; exit 2; }
LINE=$(boards | awk -v s="$SERIAL" '$1 == s')
[ -n "$LINE" ] || { echo "No board with serial $SERIAL is plugged in." >&2; exit 1; }
case "$LINE" in *" OFF "*) echo "Refused: ${LINE#* OFF } (config/keep-off.txt)." >&2; exit 1 ;; esac
PORT=$(echo "$LINE" | awk '{print $2}')
D=$(bash sdk/esp32/tools/muse/board.sh dir s3)
[ -f "$D/muse-gadget.bin" ] || { echo "Build it first: ./build.sh $1" >&2; exit 1; }

echo "This replaces the firmware on board $SERIAL ($PORT) with Muse ($1)."
read -rp "Type yes to go on: " Y
[ "$Y" = yes ] || { echo "Nothing was changed."; exit 1; }

# The board as it is now, once per board. Its size also tells a 1.75C (32 MB)
# from a 1.75 (16 MB), which is wired differently.
BK="$HOME/.local/share/muse-gadgets/backups"
[ ! -L "$BK" ] || [ -d "$BK" ] || { echo "Backups go to $(readlink "$BK"): connect that drive first." >&2; exit 1; }
echo "Backing up the board first (a few minutes)..."
. "$IDF_EXPORT" > /dev/null 2>&1
MAC=$(printf %s "$SERIAL" | tr -d : | tr A-F a-f)
B="$BK/waveshare-175c-$MAC.bin"
[ -f "$B" ] || python sdk/esp32/tools/flash_backup.py waveshare-175c --chip esp32s3 -p "$PORT" -b 460800
[ "$(stat -f %z "$B")" = 33554432 ] || { echo "This board doesn't have 32 MB of flash, so it isn't a 1.75C. Not flashed." >&2; exit 1; }
echo "Backup: $B"
bash sdk/esp32/tools/muse/board.sh flash s3 "$SERIAL"
