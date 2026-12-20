"""The egress lab's logging resolver (plan 6.7): every query is answered NXDOMAIN and written down."""

import json
import socket
import struct
import threading

from birdseye import dnslog


def query(name: str, qtype: int = 1, qid: int = 0x1234) -> bytes:
    q = b"".join(bytes([len(p)]) + p.encode() for p in name.split(".")) + b"\0"
    return struct.pack(">HHHHHH", qid, 0x0100, 1, 0, 0, 0) + q + struct.pack(">HH", qtype, 1)


def test_parse_and_answer():
    data = query("Grafana.COM", 28)
    name, qtype, end = dnslog.parse_query(data)
    assert (name, qtype, end) == ("grafana.com", 28, len(data))
    answer = dnslog.nxdomain(data, end)
    qid, flags, qd, an, ns, ar = struct.unpack(">HHHHHH", answer[:12])
    assert qid == 0x1234 and flags & 0x8000 and flags & 0x0100 and flags & 0x0080 and flags & 0xF == 3
    assert (qd, an, ns, ar) == (1, 0, 0, 0) and answer[12:] == data[12:]


def test_every_query_is_answered_and_logged_over_udp_and_tcp(tmp_path):
    log = tmp_path / "dns.jsonl"
    udp, tcp = dnslog.servers(dnslog.Log(str(log)), 0, host="127.0.0.1")
    for s in (udp, tcp):
        threading.Thread(target=s.serve_forever, daemon=True).start()
    port = udp.server_address[1]
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.settimeout(5)
            s.sendto(query("usage.example.com"), ("127.0.0.1", port))
            answer, _ = s.recvfrom(512)
            assert answer[3] & 0xF == 3
            s.sendto(b"\x00\x01garbage", ("127.0.0.1", port))      # logged, not answered
        with socket.create_connection(("127.0.0.1", port), timeout=5) as s:
            q = query("10.0.0.1.in-addr.arpa", 12, qid=7)
            s.sendall(len(q).to_bytes(2, "big") + q)
            size = int.from_bytes(s.recv(2), "big")
            assert struct.unpack(">H", s.recv(size)[:2])[0] == 7
    finally:
        udp.shutdown()
        tcp.shutdown()
    lines = [json.loads(ln) for ln in log.read_text().splitlines()]
    assert [(e.get("name"), e.get("type"), e["proto"]) for e in lines] == [
        ("usage.example.com", "A", "udp"), (None, None, "udp"), ("10.0.0.1.in-addr.arpa", "PTR", "tcp")]
    assert lines[1]["error"] == "unparsable query" and all(e["client"] == "127.0.0.1" for e in lines)
