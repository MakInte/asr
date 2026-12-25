"""Load for the GPU sizing runs (plan 2.5, Rscribe T8.16): synthetic reports uploaded through the real API.

One dev user, one device key, one enrolled device: each session is opened, given a position fix, sent as
FLAC chunks (the `evals/stt` clips, synthetic speech), given its events and finalized with a signed manifest,
exactly as the phone does it (DPoP-bound tokens, proofs with nonces). Sessions start at a fixed rate; a poller
then reads each one's result until a report is on the map (a report with a location) or the session ended
without one. The figure this exists for: the share of reports on the map within 5 minutes of upload.

Run it on the server host, against the dev stack (deploy/docker-compose.yml) with `--profile ai`, the
password-grant client on (`deploy/dev-cli.sh on`; it refuses while a tunnel is up) and the scouter check off
for the org, or every report waits for the check (`verify_required`):

    cd services/api
    uv run python ../../evals/gpu-sizing/loadgen.py --sessions 60 --rate 12 --out run-12pm.json

The figures to record come from the server (`fieldvoice-admin pipeline-stats`); this script's own are the
upload-to-map times. Nothing leaves the host: it talks to `--base` only.
"""

from __future__ import annotations

import argparse
import base64
import copy
import hashlib
import json
import os
import random
import statistics
import sys
import threading
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import httpx
import jwt
import soundfile
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec

from fieldvoice_api.digest import jcs
from fieldvoice_api.dpop import ath, b64u, jwk_thumbprint
from fieldvoice_api.signing import MANIFEST_TYP, sign_jws

REPO = Path(__file__).resolve().parents[2]
EXAMPLE = next((REPO / "schemas" / "examples").glob("session-*"))
CLIPS = sorted((REPO / "evals" / "stt" / "clips").glob("*.flac"))
CLIENT = "fieldvoice-dev-cli"
ON_MAP_S = 300  # the target: 95% on the map within 5 minutes


def env_file() -> dict[str, str]:
    path = REPO / "deploy" / ".env"
    if not path.exists():
        return {}
    return dict(line.split("=", 1) for line in path.read_text().splitlines() if "=" in line and not line.startswith("#"))


def ulid() -> str:
    alphabet = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    n = (int(time.time() * 1000) << 80) | int.from_bytes(os.urandom(10), "big")
    return "".join(alphabet[(n >> (5 * i)) & 31] for i in reversed(range(26)))


def repr_digest(data: bytes) -> str:
    return f"sha-256=:{base64.b64encode(hashlib.sha256(data).digest()).decode()}:"


class DeviceKey:
    """K_dev as the phone holds it: P-256, its SPKI for enrolment, proofs and manifest signatures."""

    def __init__(self, pem: bytes | None = None) -> None:
        self.priv = serialization.load_pem_private_key(pem, None) if pem else ec.generate_private_key(ec.SECP256R1())
        pub = self.priv.public_key()
        self.spki = pub.public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
        n = pub.public_numbers()
        self.jwk = {"kty": "EC", "crv": "P-256", "x": b64u(n.x.to_bytes(32, "big")), "y": b64u(n.y.to_bytes(32, "big"))}
        self.jkt = jwk_thumbprint(self.jwk)

    def pem(self) -> str:
        return self.priv.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                                       serialization.NoEncryption()).decode()

    def proof(self, method: str, uri: str, token: str | None = None, nonce: str | None = None) -> str:
        claims = {"jti": uuid.uuid4().hex, "htm": method, "htu": uri, "iat": int(time.time())}
        if token:
            claims["ath"] = ath(token)
        if nonce:
            claims["nonce"] = nonce
        return jwt.encode(claims, self.priv, algorithm="ES256", headers={"typ": "dpop+jwt", "jwk": self.jwk})


class Scouter:
    """The dev user's two token slots (read, upload), refreshed by logging in again before they lapse."""

    SCOPES = {"read": "openid read organization", "upload": "upload organization"}

    def __init__(self, base: str, public: str, user: str, password: str, state: Path) -> None:
        self.base, self.public = base.rstrip("/"), public.rstrip("/")
        self.user, self.password = user, password
        # The test device lives in [state]: the appliance lets an unattested install enrol once, after an admin
        # allowed it, so the key, install id and device id are kept for the next runs.
        self.state = state
        self.saved = json.loads(state.read_text()) if state.exists() else {}
        self.key = DeviceKey(self.saved["key"].encode() if "key" in self.saved else None)
        self.http = httpx.Client(base_url=self.base, timeout=60)
        self.lock = threading.Lock()
        self.tokens: dict[str, tuple[str, float]] = {}
        self.nonce: str | None = None
        self.sub = ""

    def _login(self, slot: str) -> tuple[str, float]:
        url = f"{self.public}/auth/realms/fieldvoice/protocol/openid-connect/token"
        form = {"client_id": CLIENT, "grant_type": "password", "username": self.user, "password": self.password,
                "scope": self.SCOPES[slot]}
        nonce = None
        for _ in range(2):
            r = self.http.post(f"{self.base}/auth/realms/fieldvoice/protocol/openid-connect/token", data=form,
                               headers={"DPoP": self.key.proof("POST", url, nonce=nonce)})
            if r.status_code == 400 and r.json().get("error") == "use_dpop_nonce" and nonce is None:
                nonce = r.headers.get("dpop-nonce")
                continue
            break
        if r.status_code != 200:
            sys.exit(f"token request refused ({r.status_code}): {r.text[:300]}\n"
                     "Is the password-grant client on (deploy/dev-cli.sh on)?")
        body = r.json()
        claims = jwt.decode(body["access_token"], options={"verify_signature": False})
        self.sub = claims["sub"]
        return body["access_token"], time.time() + body.get("expires_in", 300) - 30

    def token(self, slot: str) -> str:
        with self.lock:
            tok = self.tokens.get(slot)
            if tok is None or time.time() > tok[1]:
                tok = self.tokens[slot] = self._login(slot)
            return tok[0]

    def call(self, method: str, path: str, slot: str = "read", headers: dict | None = None, **kw) -> httpx.Response:
        """Like the phone: a proof with the last nonce, one retry on `use_dpop_nonce`."""
        for _ in range(2):
            tok = self.token(slot)
            h = {**(headers or {}), "Authorization": f"DPoP {tok}",
                 "DPoP": self.key.proof(method, self.public + path, tok, self.nonce)}
            r = self.http.request(method, path, headers=h, **kw)
            self.nonce = r.headers.get("dpop-nonce", self.nonce)
            if not (r.status_code == 401 and "use_dpop_nonce" in r.text):
                return r
        return r

    def save(self, **kw) -> None:
        self.saved.update(kw, key=self.key.pem())
        self.state.write_text(json.dumps(self.saved))
        self.state.chmod(0o600)

    def enrol(self) -> str:
        self.token("upload")  # sessions name the caller's subject, known after the first login
        if "device_id" in self.saved:
            return self.saved["device_id"]
        install = self.saved.get("install_id") or f"loadgen-{uuid.uuid4()}"
        self.save(install_id=install)
        body = {"install_id": install, "platform": "android", "manufacturer": "Rscribe", "model": "loadgen",
                "os_sdk": 36, "app_version": "0.1.0", "public_key_spki": base64.b64encode(self.key.spki).decode()}
        r = self.call("POST", "/api/v1/devices", json=body)
        if r.status_code == 403 and "attestation" in r.text:
            sys.exit(f"{r.json().get('detail')}\nThen run this script again (the install id is kept in {self.state}).")
        if r.status_code != 201:
            sys.exit(f"device enrolment refused ({r.status_code}): {r.text[:300]}")
        self.save(device_id=r.json()["device_id"])
        return self.saved["device_id"]


class Session:
    def __init__(self, n: int, clips: list[Path], urgent: bool, where: tuple[float, float]) -> None:
        self.n, self.clips, self.urgent, self.where = n, clips, urgent, where
        self.sid = ulid()
        self.chunks = [c.read_bytes() for c in clips]
        self.seconds = sum(soundfile.info(str(c)).duration for c in clips)
        self.t_start = self.t_final = self.t_map = None
        self.state = self.outcome = self.error = None

    def row(self) -> dict:
        def since(t):
            return None if t is None or self.t_final is None else round(t - self.t_final, 2)
        return {"n": self.n, "sid": self.sid, "urgent": self.urgent, "audio_s": round(self.seconds, 2),
                "upload_s": None if self.t_final is None else round(self.t_final - self.t_start, 2),
                "on_map_after_upload_s": since(self.t_map), "state": self.state, "outcome": self.outcome,
                "error": self.error}


def upload(s: Scouter, device: str, sess: Session) -> None:
    sess.t_start = time.time()
    opened = json.loads((EXAMPLE / "open.json").read_text())
    opened.update(session_id=sess.sid, urgent_hint=sess.urgent, user_id=s.sub)
    opened["device"]["device_id"] = device
    r = s.call("PUT", f"/api/v1/sessions/{sess.sid}", "upload", json=opened)
    if r.status_code not in (200, 201):
        raise RuntimeError(f"open {r.status_code}: {r.json().get('detail', r.text)[:300]}")
    t = opened["start"]["mono_ns"] - 10**9
    fix = (f'{{"t_mono_ns":{t},"boot":{opened["boot"]},"lat":{sess.where[1]},"lon":{sess.where[0]},'
           f'"acc_m":8,"provider":"gps","tier":"raw"}}\n').encode()
    r = s.call("PUT", f"/api/v1/devices/{device}/trail/{sess.sid}", "upload", content=fix,
               headers={"Repr-Digest": repr_digest(fix), "Content-Type": "application/x-ndjson"})
    if r.status_code not in (200, 201):
        raise RuntimeError(f"trail {r.status_code}: {r.text[:200]}")
    offset = 0
    for seq, (data, clip) in enumerate(zip(sess.chunks, sess.clips, strict=True), start=1):
        ms = round(soundfile.info(str(clip)).duration * 1000)
        r = s.call("PUT", f"/api/v1/sessions/{sess.sid}/chunks/{seq}", "upload", content=data,
                   headers={"Repr-Digest": repr_digest(data), "X-Chunk-Offset-Ms": str(offset),
                            "X-Chunk-Duration-Ms": str(ms), "Content-Type": "audio/flac"})
        if r.status_code not in (200, 201):
            raise RuntimeError(f"chunk {seq} {r.status_code}: {r.text[:200]}")
        offset += ms
    events = (EXAMPLE / "events.jsonl").read_bytes()
    r = s.call("PUT", f"/api/v1/sessions/{sess.sid}/events/1", "upload", content=events,
               headers={"Repr-Digest": repr_digest(events), "Content-Type": "application/x-ndjson"})
    if r.status_code not in (200, 201):
        raise RuntimeError(f"events {r.status_code}: {r.text[:200]}")
    m = json.loads((EXAMPLE / "manifest.json").read_text())
    for k in ("session_id", "shift_id", "purpose", "tool", "device", "user_id", "start", "urgent_hint"):
        m[k] = copy.deepcopy(opened[k])
    template, frame = m["audio"]["chunks"][0], opened["start"]["frame"]
    m["audio"]["chunks"] = []
    for i, (data, clip) in enumerate(zip(sess.chunks, sess.clips, strict=True), start=1):
        frames = soundfile.info(str(clip)).frames
        m["audio"]["chunks"].append({**template, "seq": i, "file": f"audio/{i:04d}.flac", "start_frame": frame,
                                     "frames": frames, "bytes": len(data), "sha256": hashlib.sha256(data).hexdigest()})
        frame += frames
    m["files"]["events"].update(bytes=len(events), sha256=hashlib.sha256(events).hexdigest())
    jws = sign_jws(s.key.priv, {"typ": MANIFEST_TYP}, jcs(m), detached=True)
    r = s.call("POST", f"/api/v1/sessions/{sess.sid}/finalize", "upload",
               json={"manifest": m, "manifest_jws": jws, "events_parts": 1})
    if r.status_code != 200:
        raise RuntimeError(f"finalize {r.status_code}: {r.text[:200]}")
    sess.t_final = time.time()


def settled(s: Scouter, sess: Session) -> bool:
    r = s.call("GET", f"/api/v1/sessions/{sess.sid}/result")
    if r.status_code != 200:
        return False
    body = r.json()
    sess.state, sess.outcome = body["session"].get("state"), body["session"].get("outcome")
    if any(rep.get("location") for rep in body.get("reports") or []):
        sess.t_map = sess.t_map or time.time()
        return True
    return sess.state in ("processed", "failed", "abandoned")


def pct(xs: list[float], p: float) -> float | None:
    if not xs:
        return None
    xs = sorted(xs)
    return round(xs[min(len(xs) - 1, int(round(p / 100 * (len(xs) - 1))))], 2)


def main() -> int:
    env = env_file()
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--base", default="http://localhost:8088", help="where this host reaches the stack")
    ap.add_argument("--public-url", default=env.get("FV_PUBLIC_URL"), help="FV_PUBLIC_URL (the proofs' htu)")
    ap.add_argument("--user", default="worker")
    ap.add_argument("--password", default=os.environ.get("FV_DEV_PASSWORD", env.get("FV_DEV_PASSWORD")))
    ap.add_argument("--sessions", type=int, default=20)
    ap.add_argument("--rate", type=float, default=6.0, help="sessions started per minute")
    ap.add_argument("--clips", default="1-4", help="clips per session, MIN-MAX (each about 4 to 6 s)")
    ap.add_argument("--urgent", type=float, default=0.1, help="share of sessions marked urgent")
    ap.add_argument("--lon", type=float, default=-89.6621)
    ap.add_argument("--lat", type=float, default=39.8121)
    ap.add_argument("--wait", type=int, default=900, help="seconds to wait for the last results")
    ap.add_argument("--seed", type=int, default=7)
    ap.add_argument("--out", type=Path)
    ap.add_argument("--device", type=Path, default=Path.home() / ".cache" / "rscribe-loadgen-device.json",
                    help="the test device's key and ids, kept between runs (private key: mode 0600)")
    a = ap.parse_args()
    if not a.password:
        sys.exit("no password: --password, FV_DEV_PASSWORD, or deploy/.env")
    lo, hi = (int(x) for x in a.clips.split("-"))
    rnd = random.Random(a.seed)

    a.device.parent.mkdir(parents=True, exist_ok=True)
    s = Scouter(a.base, a.public_url or a.base, a.user, a.password, a.device)
    device = s.enrol()
    sessions = [Session(i, [rnd.choice(CLIPS) for _ in range(rnd.randint(lo, hi))], rnd.random() < a.urgent,
                        (a.lon + rnd.uniform(-0.01, 0.01), a.lat + rnd.uniform(-0.01, 0.01)))
                for i in range(a.sessions)]
    print(f"{a.sessions} sessions at {a.rate}/min, {sum(x.seconds for x in sessions) / 60:.1f} min of audio, "
          f"device {device}", flush=True)

    def send(sess: Session) -> None:
        try:
            upload(s, device, sess)
        except Exception as e:  # noqa: BLE001 - recorded per session, the run goes on
            sess.error = str(e)[:300]

    # Sending has its own thread, so results are watched from the first session on: a poller that starts after the
    # last one is sent charges every early report the rest of the sending time.
    t0 = time.time()

    def send_all() -> None:
        with ThreadPoolExecutor(max_workers=8) as pool:
            for i, sess in enumerate(sessions):
                time.sleep(max(0.0, t0 + i * 60.0 / a.rate - time.time()))
                pool.submit(send, sess)

    sender = threading.Thread(target=send_all, daemon=True)
    sender.start()
    pending, shown = list(sessions), len(sessions)
    deadline = t0 + a.sessions * 60.0 / a.rate + a.wait
    while pending and time.time() < deadline:
        time.sleep(1)
        pending = [x for x in pending if x.error is None and not (x.t_final and settled(s, x))]
        if len(pending) != shown:
            shown = len(pending)
            print(f"{time.time() - t0:6.0f} s  {len(sessions) - shown}/{len(sessions)} settled", flush=True)
    print()

    done = [x for x in sessions if x.t_map is not None]
    lat = [x.t_map - x.t_final for x in done]
    urgent = [x.t_map - x.t_final for x in done if x.urgent]
    routine = [x.t_map - x.t_final for x in done if not x.urgent]
    summary = {
        "sessions": a.sessions, "rate_per_min": a.rate, "uploaded": sum(x.t_final is not None for x in sessions),
        "errors": sum(x.error is not None for x in sessions), "on_map": len(done),
        "no_report": sum(x.t_map is None and x.state in ("processed", "failed") for x in sessions),
        "upload_to_map_s": {"p50": pct(lat, 50), "p95": pct(lat, 95), "max": pct(lat, 100),
                            "mean": round(statistics.mean(lat), 2) if lat else None},
        # Urgent reports are on the map from the fast path (before speech to text); routine ones after extraction.
        "urgent_p95_s": pct(urgent, 95), "routine_p95_s": pct(routine, 95),
        "share_on_map_within_5_min": round(sum(t <= ON_MAP_S for t in lat) / max(1, a.sessions), 3),
        "audio_s_total": round(sum(x.seconds for x in sessions), 1),
    }
    print(json.dumps(summary, indent=2))
    if a.out:
        a.out.write_text(json.dumps({"summary": summary, "sessions": [x.row() for x in sessions]}, indent=1))
    return 0


if __name__ == "__main__":
    sys.exit(main())
