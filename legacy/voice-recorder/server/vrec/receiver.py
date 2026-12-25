"""HTTPS endpoint the recorder uploads finished recordings to.

    PUT /upload?name=REC-20261115-101500.wav
        X-Token: <token from config.toml>
        X-Device: <device name>
        X-Recorded-At: 2026-11-15T10:15:00   (optional)
        body: the WAV file

The reply is 200 only after the whole file is safely on disk, so the recorder can delete its
copy. Recordings are then processed one by one in the background.

Only HTTPS is served, with the self-signed certificate from tls.py that the recorder pins: a
machine that answers the recorder's mDNS lookup in the Mac's place can't complete the handshake,
so it never receives the token or a recording, and never sends the 200 that lets the recorder
delete its copy. There is no plain-HTTP mode.
"""

from __future__ import annotations

import hmac
import json
import os
import queue
import re
import shutil
import ssl
import sys
import threading
import traceback
from datetime import datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import TYPE_CHECKING
from urllib.parse import parse_qs, urlparse

from . import tls
from .config import Config

if TYPE_CHECKING:
    from .pipeline import Pipeline

# The first character is a letter or digit: a name of only dots ("...wav") has the stem "..",
# which would make the output folder a parent of the day folder.
_SAFE_NAME = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,119}\.(wav|m4a|mp3|flac|ogg|opus)$", re.IGNORECASE)
_PLACEHOLDER_TOKENS = {"", "change-me"}
_MIN_TOKEN_LEN = 16
_MAX_UPLOAD = 4 * 1024 ** 3


def _meta_path(f: Path) -> Path:
    return f.with_name(f.name + ".json")


class _TLSServer(ThreadingHTTPServer):
    """ThreadingHTTPServer that only speaks TLS. The handshake runs in each connection's own
    thread (Handler.setup), so a client that stalls mid-handshake can't block new connections."""

    daemon_threads = True

    def __init__(self, address, handler, context: ssl.SSLContext):
        super().__init__(address, handler)
        self.socket = context.wrap_socket(self.socket, server_side=True, do_handshake_on_connect=False)

    def handle_error(self, request, client_address):
        exc = sys.exception()
        if isinstance(exc, (ssl.SSLError, OSError)):
            # Plain HTTP, a client that doesn't trust this certificate, or a dropped connection.
            print(f"Refused a connection from {client_address[0]}: {exc}")
        else:
            super().handle_error(request, client_address)


class Receiver:
    def __init__(self, cfg: Config, pipeline: Pipeline):
        self.cfg = cfg
        self.pipeline = pipeline
        self.jobs: queue.Queue[Path] = queue.Queue()
        for sub in ("", "done", "failed"):
            (cfg.inbox / sub).mkdir(parents=True, exist_ok=True)

    def _work(self) -> None:
        while True:
            path = self.jobs.get()
            meta = {}
            if _meta_path(path).exists():
                meta = json.loads(_meta_path(path).read_text())
            try:
                recorded_at = datetime.fromisoformat(meta["recorded_at"]) if meta.get("recorded_at") else None
                self.pipeline.process(path, recorded_at, meta.get("device", ""))
                dest = self.cfg.inbox / "done"
            except Exception:
                traceback.print_exc()
                print(f"FAILED: {path.name} (kept in inbox/failed)")
                dest = self.cfg.inbox / "failed"
            for f in (path, _meta_path(path)):
                if f.exists():
                    shutil.move(f, dest / f.name)

    def serve(self) -> None:
        server = self.make_server()
        # Pick up anything that arrived while the server was stopped.
        for leftover in sorted(self.cfg.inbox.iterdir()):
            if leftover.is_file() and _SAFE_NAME.match(leftover.name):
                self.jobs.put(leftover)
        threading.Thread(target=self._work, daemon=True).start()
        print(tls.describe(self.identity))
        print(f"Listening on https://{self.cfg.host}:{server.server_address[1]}. Clips go to {self.cfg.output}")
        server.serve_forever()

    def make_server(self) -> _TLSServer:
        """The HTTPS server, bound but not yet serving. Makes the TLS certificate on first use."""
        token = self.cfg.token
        if token in _PLACEHOLDER_TOKENS or len(token) < _MIN_TOKEN_LEN:
            raise SystemExit(
                f"Refusing to start: set [server] token in config.toml to a random value of at least "
                f"{_MIN_TOKEN_LEN} characters (e.g. `openssl rand -hex 16`) and put the same value in the firmware."
            )
        self.identity = tls.ensure_identity(self.cfg.tls_dir)
        receiver = self

        class Handler(BaseHTTPRequestHandler):
            timeout = 60  # seconds without data before a connection is dropped

            def setup(self):
                self.request.settimeout(self.timeout)
                self.request.do_handshake()  # in this connection's thread, not the accept loop
                super().setup()

            def _reply(self, code: int, body: dict) -> None:
                data = json.dumps(body).encode()
                self.send_response(code)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def _authorized(self) -> bool:
                return hmac.compare_digest(self.headers.get("X-Token", ""), receiver.cfg.token)

            def do_GET(self):
                if urlparse(self.path).path == "/status":
                    if not self._authorized():
                        return self._reply(401, {"error": "bad token"})
                    return self._reply(200, {"ok": True, "queued": receiver.jobs.qsize()})
                self._reply(404, {"error": "not found"})

            def do_PUT(self):
                url = urlparse(self.path)
                if url.path != "/upload":
                    return self._reply(404, {"error": "not found"})
                if not self._authorized():
                    return self._reply(401, {"error": "bad token"})
                name = parse_qs(url.query).get("name", [""])[0]
                device = re.sub(r"[^A-Za-z0-9_-]", "", self.headers.get("X-Device", ""))[:40]
                if not _SAFE_NAME.match(name):
                    return self._reply(400, {"error": "bad file name"})
                try:
                    length = int(self.headers.get("Content-Length", "-1"))
                except ValueError:
                    length = -1
                if not 0 < length <= _MAX_UPLOAD:
                    return self._reply(411, {"error": "Content-Length required"})

                stem = f"{device}_{name}" if device else name
                final = receiver.cfg.inbox / stem
                partial = final.with_name(final.name + ".part")
                received = 0
                with open(partial, "wb") as out:
                    while received < length:
                        chunk = self.rfile.read(min(1 << 16, length - received))
                        if not chunk:
                            break
                        out.write(chunk)
                        received += len(chunk)
                    out.flush()
                    os.fsync(out.fileno())
                if received != length:
                    partial.unlink(missing_ok=True)
                    return self._reply(400, {"error": f"incomplete upload ({received}/{length} bytes)"})

                _meta_path(final).write_text(json.dumps({
                    "device": device,
                    "recorded_at": self.headers.get("X-Recorded-At", ""),
                    "received_at": datetime.now().isoformat(timespec="seconds"),
                }))
                partial.replace(final)
                receiver.jobs.put(final)
                print(f"Received {stem} ({length / 1e6:.1f} MB)")
                self._reply(200, {"ok": True, "bytes": received})

            def log_message(self, fmt, *args):
                pass

        return _TLSServer((self.cfg.host, self.cfg.port), Handler, self.identity.server_context())
