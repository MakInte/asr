"""A DNS server that answers nothing and writes down everything (plan 6.7, the egress lab).

    python dnslog.py LOG.jsonl [--port 53]

Every query, over UDP or TCP, gets NXDOMAIN and one JSON line in LOG: time, client address, name, type. In the
lab every appliance container uses this server as its resolver. Docker's embedded DNS answers the Compose
service names itself and forwards only the rest here, so each line is a lookup of a name outside the
appliance. Standard library only: the lab mounts this one file into an image that has Python.
"""

from __future__ import annotations

import json
import socketserver
import sys
import threading
from datetime import UTC, datetime

TYPES = {1: "A", 2: "NS", 5: "CNAME", 6: "SOA", 12: "PTR", 15: "MX", 16: "TXT", 28: "AAAA", 33: "SRV",
         64: "SVCB", 65: "HTTPS", 255: "ANY"}


def parse_query(data: bytes) -> tuple[str, int, int]:
    """(name, type, end of the question section). Raises ValueError on anything that isn't a plain query."""
    if len(data) < 17 or int.from_bytes(data[4:6], "big") < 1:
        raise ValueError("no question")
    i, labels = 12, []
    while True:
        n = data[i]
        i += 1
        if n == 0:
            break
        if n & 0xC0 or i + n > len(data):
            raise ValueError("bad name")
        labels.append(data[i:i + n].decode("ascii", "replace"))
        i += n
    if i + 4 > len(data):
        raise ValueError("short question")
    return ".".join(labels).lower(), int.from_bytes(data[i:i + 2], "big"), i + 4


def nxdomain(data: bytes, end: int) -> bytes:
    """The answer to the query in data: same id, opcode and RD; QR, RA, NXDOMAIN; the question echoed."""
    flags = 0x8000 | ((data[2] & 0x79) << 8) | 0x0080 | 3
    return data[0:2] + flags.to_bytes(2, "big") + (1).to_bytes(2, "big") + bytes(6) + data[12:end]


class Log:
    def __init__(self, path: str):
        self.path, self.lock = path, threading.Lock()

    def write(self, client: str, proto: str, data: bytes) -> bytes | None:
        try:
            name, qtype, end = parse_query(data)
        except (ValueError, IndexError):
            entry, answer = {"error": "unparsable query", "bytes": len(data)}, None
        else:
            entry, answer = {"name": name, "type": TYPES.get(qtype, str(qtype))}, nxdomain(data, end)
        line = json.dumps({"at": datetime.now(UTC).isoformat(timespec="milliseconds"), "client": client,
                           "proto": proto, **entry})
        with self.lock, open(self.path, "a") as f:
            f.write(line + "\n")
        return answer


def servers(log: Log, port: int, host: str = "0.0.0.0"):
    class Udp(socketserver.BaseRequestHandler):
        def handle(self):
            data, sock = self.request
            answer = log.write(self.client_address[0], "udp", data)
            if answer:
                sock.sendto(answer, self.client_address)

    class Tcp(socketserver.StreamRequestHandler):
        def handle(self):
            size = int.from_bytes(self.rfile.read(2), "big")
            answer = log.write(self.client_address[0], "tcp", self.rfile.read(size))
            if answer:
                self.wfile.write(len(answer).to_bytes(2, "big") + answer)

    socketserver.ThreadingUDPServer.allow_reuse_address = True
    socketserver.ThreadingTCPServer.allow_reuse_address = True
    udp = socketserver.ThreadingUDPServer((host, port), Udp)
    tcp = socketserver.ThreadingTCPServer((host, udp.server_address[1]), Tcp)
    return udp, tcp


def main(argv: list[str] | None = None) -> int:
    args = list(sys.argv[1:] if argv is None else argv)
    port = 53
    if "--port" in args:
        i = args.index("--port")
        port = int(args[i + 1])
        del args[i:i + 2]
    if len(args) != 1:
        print(__doc__, file=sys.stderr)
        return 2
    udp, tcp = servers(Log(args[0]), port)
    threading.Thread(target=tcp.serve_forever, daemon=True).start()
    print(f"dnslog: answering NXDOMAIN on :{port}, writing {args[0]}", flush=True)
    udp.serve_forever()
    return 0


if __name__ == "__main__":
    sys.exit(main())
