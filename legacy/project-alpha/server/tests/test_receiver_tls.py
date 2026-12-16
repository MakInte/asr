"""The receiver only talks HTTPS with its own certificate, which the recorder pins.

Run from the server folder:  uv run --no-project --with pytest python -m pytest tests
(these tests need only the standard library and openssl, not the speech models).
"""

import base64
import dataclasses
import http.client
import json
import socket
import ssl
import stat
import threading
from pathlib import Path

import pytest

from vrec import config, tls
from vrec.receiver import Receiver

TOKEN = "0123456789abcdef0123"


class FakePipeline:
    def process(self, *args):
        pass


def make_cfg(tmp_path: Path, tls_dir: Path) -> config.Config:
    cfg = config.load(tmp_path / "missing.toml")  # the example config's values
    return dataclasses.replace(cfg, host="127.0.0.1", port=0, token=TOKEN,
                               inbox=tmp_path / "inbox", tls_dir=tls_dir)


@pytest.fixture
def running(tmp_path):
    """A receiver serving on a free local port, with its tls/ folder in tmp_path."""
    started = []

    def start(tls_dir: Path):
        receiver = Receiver(make_cfg(tmp_path, tls_dir), FakePipeline())
        server = receiver.make_server()
        threading.Thread(target=server.serve_forever, daemon=True).start()
        started.append(server)
        return receiver, server.server_address[1]

    yield start
    for server in started:
        server.shutdown()
        server.server_close()


def pinned_context(cert: Path) -> ssl.SSLContext:
    """What the firmware does: trust exactly this certificate, nothing from the system store."""
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)  # hostname checking on, as on the board
    ctx.load_verify_locations(cafile=str(cert))
    return ctx


def test_identity_is_private_and_stable(tmp_path):
    tls_dir = tmp_path / "tls"
    first = tls.ensure_identity(tls_dir)
    assert stat.S_IMODE(tls_dir.stat().st_mode) == 0o700
    assert stat.S_IMODE(first.key.stat().st_mode) == 0o600
    assert stat.S_IMODE(first.cert.stat().st_mode) == 0o600
    again = tls.ensure_identity(tls_dir)
    assert again.fingerprint == first.fingerprint  # not regenerated on every start


def test_firmware_line_is_the_certificate(tmp_path):
    identity = tls.ensure_identity(tmp_path / "tls")
    line = identity.firmware_line
    assert line.startswith('CONFIG_VREC_SERVER_CERT="') and line.endswith('"')
    der = base64.b64decode(line.split('"')[1])
    assert der == ssl.PEM_cert_to_DER_cert(identity.cert.read_text())
    assert "\n" not in line  # one sdkconfig line
    assert len(identity.fingerprint.split(":")) == 32


def test_upload_over_pinned_tls(running, tmp_path):
    receiver, port = running(tmp_path / "tls")
    body = b"RIFF" + b"\0" * 1000
    conn = http.client.HTTPSConnection("127.0.0.1", port, context=pinned_context(receiver.identity.cert), timeout=10)
    conn.sock = pinned_context(receiver.identity.cert).wrap_socket(
        socket.create_connection(("127.0.0.1", port), timeout=10), server_hostname=tls.SERVER_NAME)
    conn.request("PUT", "/upload?name=REC-20261215-101500-MST.wav", body=body,
                 headers={"X-Token": TOKEN, "X-Device": "alpha1", "Content-Length": str(len(body))})
    reply = conn.getresponse()
    assert reply.status == 200
    assert json.loads(reply.read()) == {"ok": True, "bytes": len(body)}
    assert (tmp_path / "inbox" / "alpha1_REC-20261215-101500-MST.wav").read_bytes() == body


def test_plain_http_gets_no_reply(running, tmp_path):
    _, port = running(tmp_path / "tls")
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=10)
    with pytest.raises((http.client.HTTPException, OSError)):
        conn.request("GET", "/status", headers={"X-Token": TOKEN})
        conn.getresponse()


def test_client_pinned_to_the_real_mac_refuses_an_impostor(running, tmp_path):
    """Someone answers the mDNS lookup with their own receiver: the handshake fails before the
    token is sent, so they learn nothing and never acknowledge an upload."""
    real = tls.ensure_identity(tmp_path / "real-tls")
    _, impostor_port = running(tmp_path / "impostor-tls")
    with socket.create_connection(("127.0.0.1", impostor_port), timeout=10) as raw:
        with pytest.raises(ssl.SSLCertVerificationError):
            pinned_context(real.cert).wrap_socket(raw, server_hostname=tls.SERVER_NAME)


def test_system_trust_store_does_not_accept_the_receiver(running, tmp_path):
    _, port = running(tmp_path / "tls")
    with socket.create_connection(("127.0.0.1", port), timeout=10) as raw:
        with pytest.raises(ssl.SSLCertVerificationError):
            ssl.create_default_context().wrap_socket(raw, server_hostname=tls.SERVER_NAME)
