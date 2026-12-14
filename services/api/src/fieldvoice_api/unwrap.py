"""The unwrap service: the stand-in for a KMS on the dev stack (plan 13 T5.8, 10 §4.3, 12 R3).

It alone holds the orgs' upload private keys (`<keys_dir>/<kid>.pem`, mode 0600), and answers one call:
open this HPKE-wrapped Session key. The API process never reads a private key; it sends `{kid, wrapped_dek,
info}` and gets the Session's keyset back, which it uses for one test decrypt and drops. In production the
same call goes to a KMS (its decrypt API), behind the same [Unwrapper] interface.

  fieldvoice-unwrap keygen     a new upload key in FV_UNWRAP_KEYS_DIR; prints {kid, jwk} for
                               `fieldvoice-admin add-upload-key SLUG '<that json>'`
  fieldvoice-unwrap serve      the HTTP service on :8100 (FV_UNWRAP_TOKEN required)
"""

from __future__ import annotations

import asyncio
import base64
import hmac
import json
import os
import re
import sys
import urllib.error
import urllib.request
from pathlib import Path
from typing import Protocol

from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec
from fastapi import FastAPI, Request
from fastapi.responses import JSONResponse

from .dpop import b64u, jwk_thumbprint
from .hardened import DecryptError, open_
from .signing import jwk_of

KID_RE = re.compile(r"^[A-Za-z0-9_-]{43}$")


class UnwrapUnavailable(RuntimeError):
    """The unwrap service can't be asked right now (down, misconfigured): try again later."""


class UnknownKey(DecryptError):
    """No private key for this kid."""


class Unwrapper(Protocol):
    async def unwrap(self, kid: str, wrapped: bytes, inf: bytes) -> bytes:
        """The keyset inside [wrapped]. DecryptError if it doesn't open; UnwrapUnavailable if it can't be asked."""


class KeyDirUnwrapper:
    """Private keys as files in [keys_dir]: the service's own store (and the API tests' in-process stand-in)."""

    def __init__(self, keys_dir: str | Path) -> None:
        self.dir = Path(keys_dir)

    def keygen(self) -> dict:
        """A new P-256 upload key; the private half goes to `<kid>.pem` (never overwritten). Returns {kid, jwk}."""
        self.dir.mkdir(parents=True, exist_ok=True)
        priv = ec.generate_private_key(ec.SECP256R1())
        jwk = jwk_of(priv.public_key())
        kid = jwk_thumbprint(jwk)
        fd = os.open(self.dir / f"{kid}.pem", os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(fd, "wb") as f:
            f.write(priv.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                                       serialization.NoEncryption()))
        return {"kid": kid, "jwk": jwk}

    def _key(self, kid: str) -> ec.EllipticCurvePrivateKey:
        if not KID_RE.match(kid):
            raise UnknownKey("bad kid")
        try:
            pem = (self.dir / f"{kid}.pem").read_bytes()
        except FileNotFoundError:
            raise UnknownKey(f"no upload key {kid}") from None
        key = serialization.load_pem_private_key(pem, None)
        if not isinstance(key, ec.EllipticCurvePrivateKey) or jwk_thumbprint(jwk_of(key.public_key())) != kid:
            raise UnknownKey(f"the file for {kid} holds another key")
        return key

    async def unwrap(self, kid: str, wrapped: bytes, inf: bytes) -> bytes:
        return open_(self._key(kid), wrapped, inf)


class HttpUnwrapper:
    """The API's client of the service. Blocking urllib in a thread: one call per hardened Session."""

    def __init__(self, url: str, token: str, timeout_s: float = 10.0) -> None:
        self.url, self.token, self.timeout = url.rstrip("/") + "/unwrap", token, timeout_s

    def _call(self, body: bytes) -> tuple[int, dict]:
        req = urllib.request.Request(self.url, data=body, method="POST", headers={
            "Content-Type": "application/json", "Authorization": f"Bearer {self.token}"})
        try:
            with urllib.request.urlopen(req, timeout=self.timeout) as r:
                return r.status, json.loads(r.read())
        except urllib.error.HTTPError as e:
            try:
                return e.code, json.loads(e.read() or b"{}")
            except ValueError:
                return e.code, {}
        except (urllib.error.URLError, TimeoutError, OSError) as e:
            raise UnwrapUnavailable(f"unwrap service: {e}") from e

    async def unwrap(self, kid: str, wrapped: bytes, inf: bytes) -> bytes:
        body = json.dumps({"kid": kid, "wrapped_dek": b64u(wrapped), "info": b64u(inf)}).encode()
        status, out = await asyncio.to_thread(self._call, body)
        if status == 200 and isinstance(out.get("keyset"), str):
            return base64.b64decode(out["keyset"])
        if status == 404:
            raise UnknownKey(out.get("detail", "unknown upload key"))
        if status == 422:
            raise DecryptError(out.get("detail", "the wrapped key doesn't open"))
        raise UnwrapUnavailable(f"unwrap service answered {status}")


def create_unwrap_app(keys_dir: str | Path, token: str):
    """The service. Internal only (no route through Caddy); every call needs the shared bearer token."""
    if not token:
        raise SystemExit("FV_UNWRAP_TOKEN is not set")
    keys = KeyDirUnwrapper(keys_dir)
    app = FastAPI(title="fieldvoice-unwrap", docs_url=None, redoc_url=None, openapi_url=None)

    @app.get("/healthz")
    async def healthz():
        return {"ok": True}

    @app.post("/unwrap")
    async def unwrap(request: Request):
        auth = request.headers.get("authorization", "")
        if not hmac.compare_digest(auth.encode(), f"Bearer {token}".encode()):
            return JSONResponse({"detail": "unauthorized"}, status_code=401)
        try:
            body = await request.json()
            kid, wrapped, inf = body["kid"], b64u_decode(body["wrapped_dek"]), b64u_decode(body["info"])
        except (ValueError, KeyError, TypeError):
            return JSONResponse({"detail": "bad request"}, status_code=400)
        try:
            keyset = await keys.unwrap(kid, wrapped, inf)
        except UnknownKey as e:
            return JSONResponse({"detail": str(e)}, status_code=404)
        except DecryptError as e:
            return JSONResponse({"detail": str(e)}, status_code=422)
        return {"keyset": base64.b64encode(keyset).decode()}

    return app


def b64u_decode(s: str) -> bytes:
    if not isinstance(s, str) or len(s) > 8192:
        raise ValueError("bad base64url")
    return base64.urlsafe_b64decode(s + "=" * (-len(s) % 4))


def main(argv: list[str] | None = None) -> int:
    args = sys.argv[1:] if argv is None else argv
    keys_dir = os.environ.get("FV_UNWRAP_KEYS_DIR", "/keys")
    if args == ["keygen"]:
        print(json.dumps(KeyDirUnwrapper(keys_dir).keygen()))
    elif args == ["serve"]:
        import uvicorn

        uvicorn.run(create_unwrap_app(keys_dir, os.environ.get("FV_UNWRAP_TOKEN", "")), host="0.0.0.0", port=8100,
                    log_level="info")
    else:
        print(__doc__, file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
