"""Gives the saved SDK token to a plugged-in Muse gadget over USB. It keeps the
token and restarts. The token is never printed. Usage: send-token.py [SERIAL]"""
import os
import re
import sys
import time

import serial
from serial.tools import list_ports

HERE = os.path.dirname(os.path.abspath(__file__))
SAVED = os.path.expanduser("~/.config/muse-gadgets/sdkconfig.sdk_token")


def kept_off():
    try:
        with open(os.path.join(HERE, "config/keep-off.txt")) as f:
            return {l.partition("#")[0].strip().upper() for l in f} - {""}
    except FileNotFoundError:
        return set()


def main():
    try:
        m = re.search(r'"(mgst_[A-Za-z0-9_-]+)"', open(SAVED).read())
    except FileNotFoundError:
        m = None
    if not m:
        sys.exit("No saved token: run ./token.sh")
    want = sys.argv[1].upper() if len(sys.argv) > 1 else None
    off = kept_off()
    boards = [p for p in list_ports.comports() if (p.vid, p.pid) == (0x303A, 0x1001)
              and (p.serial_number or "").upper() not in off
              and want in (None, (p.serial_number or "").upper())]
    if len(boards) != 1:
        sys.exit("No gadget is plugged in; plug it in and run ./token.sh send" if not boards else
                 "More than one board is plugged in: ./token.sh send SERIAL (./flash.sh list shows them)")
    port = serial.Serial()
    port.port, port.baudrate, port.timeout = boards[0].device, 115200, 0.2
    port.dtr = port.rts = False
    port.open()

    def ask(command, answer, seconds):
        end, again, text = time.time() + seconds, 0, ""
        while time.time() < end:
            if time.time() >= again:
                port.write(b"\n>" + command + b"\n")
                again = time.time() + 3
            text = (text + port.read(4096).decode(errors="replace"))[-8192:]
            found = re.search(answer, text)
            if found:
                return found[1]
        return None

    # Only Muse firmware answers this, so the token goes to nothing else.
    if not ask(b"version", r"@version (\S+)", 20):
        sys.exit("That board didn't answer as a Muse gadget, so the token wasn't sent.")
    reply = ask(b"sdk_token=" + m[1].encode(), r"@sdk_token (ok|error \S+)", 20)
    if reply != "ok":
        sys.exit(f"The gadget didn't take the token ({reply or 'no answer'}).")
    print("The gadget has the token and is restarting.")


main()
