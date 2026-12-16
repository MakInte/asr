#!/usr/bin/env python3
"""Send the device secrets from secrets.defaults to the board's encrypted NVS, over USB.

    source ~/esp/esp-idf/export.sh          # for pyserial (or: uv run --with pyserial ...)
    python tools/provision_secrets.py --port /dev/cu.usbmodem1101
    python tools/provision_secrets.py --dry-run     # list what would be sent, without values

Wi-Fi names and passwords, the Mac upload token, the Google client ID and secret and the tracker
token are no longer compiled into the firmware, where anyone reading the flash chip could find
them. The firmware keeps them in NVS, encrypted (README: "Flash and NVS encryption"). This script
reads them from secrets.defaults and types "secret set NAME VALUE" for each into the board's USB
console; a value left empty ("") is removed from the board. Values travel only over the USB
cable and are never printed. The board restarts at the end to use them.
"""

import argparse
import re
import sys
import time
from pathlib import Path

# secrets.defaults name -> the board's secret name (secrets.c)
SECRETS = {
    "CONFIG_VREC_WIFI_SSID": "wifi1-ssid",
    "CONFIG_VREC_WIFI_PASSWORD": "wifi1-password",
    "CONFIG_VREC_WIFI2_SSID": "wifi2-ssid",
    "CONFIG_VREC_WIFI2_PASSWORD": "wifi2-password",
    "CONFIG_VREC_WIFI3_SSID": "wifi3-ssid",
    "CONFIG_VREC_WIFI3_PASSWORD": "wifi3-password",
    "CONFIG_VREC_UPLOAD_TOKEN": "upload-token",
    "CONFIG_VREC_GOOGLE_CLIENT_ID": "google-client-id",
    "CONFIG_VREC_GOOGLE_CLIENT_SECRET": "google-client-secret",
    "CONFIG_VREC_TRACKER_TOKEN": "tracker-token",
}
MAX_LINE = 250  # the board's console line is 256 bytes
_LINE = re.compile(r'^(CONFIG_[A-Z0-9_]+)="((?:[^"\\]|\\.)*)"\s*$')


def read_secrets(path: Path) -> dict[str, str]:
    """Board secret name -> value, for each secret that appears in the file."""
    found = {}
    for line in path.read_text().splitlines():
        m = _LINE.match(line.strip())
        if m and m.group(1) in SECRETS:
            found[SECRETS[m.group(1)]] = re.sub(r"\\(.)", r"\1", m.group(2))  # Kconfig escapes
    return found


def wait_for(port, ok: str, bad: tuple[str, ...], timeout: float) -> str | None:
    """Read the board's log until a line contains `ok` (returns None) or one of `bad` (returns it)."""
    deadline = time.monotonic() + timeout
    buffer = b""
    while time.monotonic() < deadline:
        buffer += port.read(256)
        while b"\n" in buffer:
            line, buffer = buffer.split(b"\n", 1)
            text = line.decode(errors="replace")
            if ok in text:
                return None
            for b in bad:
                if b in text:
                    return b
    return "no answer"


def main() -> None:
    here = Path(__file__).resolve().parent.parent
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--port", help="the board's USB port, e.g. /dev/cu.usbmodem1101")
    parser.add_argument("--file", type=Path, default=here / "secrets.defaults")
    parser.add_argument("--dry-run", action="store_true", help="only list which secrets would be set or removed")
    parser.add_argument("--no-restart", action="store_true", help="don't restart the board afterwards")
    args = parser.parse_args()

    secrets = read_secrets(args.file)
    if not secrets:
        sys.exit(f"No device secrets found in {args.file}")
    for name, value in secrets.items():
        if len(f"secret set {name} {value}") > MAX_LINE:
            sys.exit(f"{name} is too long for the board's console")
    if secrets.get("upload-token") == "change-me":
        print("Note: upload-token is still the example value; the Mac receiver refuses it.")
    for name, value in secrets.items():
        print(f"  {name}: {'set' if value else 'remove'}")
    if args.dry_run:
        return
    if not args.port:
        sys.exit("--port is needed (ls /dev/cu.usbmodem*)")

    import serial  # pyserial: in the ESP-IDF environment

    port = serial.Serial()
    port.port, port.baudrate, port.timeout = args.port, 115200, 0.2
    port.dtr = port.rts = False  # opening the port must not reset the board
    port.open()
    time.sleep(0.5)
    port.reset_input_buffer()
    failed = []
    for name, value in secrets.items():
        command = f"secret set {name} {value}" if value else f"secret clear {name}"
        port.write(command.encode() + b"\n")
        problem = wait_for(port, f"OK: secret {name} ", ("Unknown secret", "Couldn't store secret", "Usage: secret"), 5)
        if problem:
            failed.append(f"{name} ({problem})")
    port.write(b"secrets\n")
    time.sleep(1)
    for line in port.read(4096).decode(errors="replace").splitlines():
        if "SECRET " in line:  # names and set / not set only, never values
            print(line.split("SECRET ", 1)[1])
    if failed:
        port.close()
        sys.exit("Not stored: " + ", ".join(failed))
    if not args.no_restart:
        port.write(b"restart\n")
        print("Stored. The board is restarting to use them.")
    port.close()


if __name__ == "__main__":
    main()
