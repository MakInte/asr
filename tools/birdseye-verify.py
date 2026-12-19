#!/usr/bin/env python3
"""Check Birdseye audit records away from the appliance (plan 5.3, 5.4). Needs Python 3.10+ and the
`cryptography` package; nothing else, and no network.

  birdseye-verify.py audit --events EVENTS.jsonl --anchor DAY.jws [--anchor ...] [--org-key JWK.json ...]
                           [--tsa-cert TSA.pem]

EVENTS is the audit log as JSON lines (GET /api/v1/audit/events, every page from after_seq=0). Each
DAY.jws is a daily anchor file the records officer kept (mail, or GET /api/v1/audit/anchors/{day}). The
check:

  1. the events form an unbroken hash chain (each event's hash is sha-256 of the previous hash and the
     JCS form of its fields);
  2. each anchor file's signature verifies, by a pinned org key when --org-key is given;
  3. each checkpoint in the files is intact, follows the one before, and matches the chain: the hash of its
     last event and the Merkle root (RFC 6962) of its events;
  4. each checkpoint's RFC 3161 time-stamp token is over the checkpoint's hash and signed by the TSA
     certificate (--tsa-cert, or the one in the file).

A rewrite of a past event, even with the rest of the chain re-hashed to match, fails step 3. Exit status 0
when every check passes, 1 when one fails, 2 when the input can't be read.
"""

from __future__ import annotations

import argparse
import base64
import hashlib
import json
import math
import sys
from datetime import UTC, datetime
from decimal import Decimal
from pathlib import Path

try:
    from cryptography import x509
    from cryptography.exceptions import InvalidSignature
    from cryptography.hazmat.primitives import hashes
    from cryptography.hazmat.primitives.asymmetric import ec
    from cryptography.hazmat.primitives.asymmetric.utils import encode_dss_signature
    from cryptography.x509.oid import ExtendedKeyUsageOID
except ImportError:  # pragma: no cover
    sys.exit("birdseye-verify needs the cryptography package: pip install cryptography")

GENESIS = bytes(32)
ANCHOR_TYP = "fv-audit-anchor+jws"
CHECKPOINT_FIELDS = ("org_id", "seq", "first_seq", "last_seq", "head_hash", "merkle_root", "prev_hash", "at")
EVENT_FIELDS = ("org_id", "seq", "at", "actor", "action", "subject", "detail")
MAX_STAMP_SKEW_S = 300


class Bad(Exception):
    """Input that can't be read at all (exit 2)."""


# ---- RFC 8785 JCS ------------------------------------------------------------------------------------


def es_number(x: float) -> str:
    if math.isnan(x) or math.isinf(x):
        raise ValueError("JCS has no NaN or Infinity")
    if x == 0:
        return "0"
    sign = "-" if x < 0 else ""
    _, digits, exp = Decimal(repr(abs(x))).as_tuple()
    s = "".join(map(str, digits)).rstrip("0")
    exp += len(digits) - len(s)
    s = s.lstrip("0")
    k, n = len(s), len(s) + exp
    if k <= n <= 21:
        out = s + "0" * (n - k)
    elif 0 < n <= 21:
        out = s[:n] + "." + s[n:]
    elif -6 < n <= 0:
        out = "0." + "0" * -n + s
    else:
        e = n - 1
        out = s[0] + ("." + s[1:] if k > 1 else "") + "e" + ("+" if e >= 0 else "-") + str(abs(e))
    return sign + out


def _jcs(node, out: list[str]) -> None:
    if node is None or node is True or node is False:
        out.append("null" if node is None else "true" if node else "false")
    elif isinstance(node, str):
        out.append(json.dumps(node, ensure_ascii=False))
    elif isinstance(node, (int, float)):
        out.append(es_number(float(node)))
    elif isinstance(node, dict):
        out.append("{")
        for i, k in enumerate(sorted(node, key=lambda k: k.encode("utf-16-be", "surrogatepass"))):
            out.append(("," if i else "") + json.dumps(k, ensure_ascii=False) + ":")
            _jcs(node[k], out)
        out.append("}")
    elif isinstance(node, list):
        out.append("[")
        for i, v in enumerate(node):
            out.append("," if i else "")
            _jcs(v, out)
        out.append("]")
    else:
        raise ValueError(f"JCS can't encode {type(node).__name__}")


def jcs(node) -> bytes:
    out: list[str] = []
    _jcs(node, out)
    return "".join(out).encode()


def b64u(s: str) -> bytes:
    return base64.urlsafe_b64decode(s + "=" * (-len(s) % 4))


# ---- RFC 6962 Merkle tree ----------------------------------------------------------------------------


def merkle_root(hashes: list[bytes]) -> bytes:
    if not hashes:
        return hashlib.sha256(b"").digest()
    if len(hashes) == 1:
        return hashlib.sha256(b"\x00" + hashes[0]).digest()
    k = 1
    while k * 2 < len(hashes):
        k *= 2
    return hashlib.sha256(b"\x01" + merkle_root(hashes[:k]) + merkle_root(hashes[k:])).digest()


def root_from_proof(h: bytes, index: int, size: int, proof: list[bytes]) -> bytes:
    """RFC 9162 §2.1.3.2: the root an audit path gives."""
    if not 0 <= index < size:
        raise ValueError("index out of range")
    fn, sn, r = index, size - 1, hashlib.sha256(b"\x00" + h).digest()
    for p in proof:
        if sn == 0:
            raise ValueError("proof too long")
        if fn & 1 or fn == sn:
            r = hashlib.sha256(b"\x01" + p + r).digest()
            while not fn & 1 and fn:
                fn, sn = fn >> 1, sn >> 1
        else:
            r = hashlib.sha256(b"\x01" + r + p).digest()
        fn, sn = fn >> 1, sn >> 1
    if sn != 0:
        raise ValueError("proof too short")
    return r


# ---- RFC 3161 time-stamp tokens (only what Birdseye's TSA makes) -------------------------------------

OID_SIGNED_DATA, OID_TST_INFO = "1.2.840.113549.1.7.2", "1.2.840.113549.1.9.16.1.4"
OID_CONTENT_TYPE, OID_MESSAGE_DIGEST = "1.2.840.113549.1.9.3", "1.2.840.113549.1.9.4"
OID_SIGNING_CERT_V2, OID_SHA256 = "1.2.840.113549.1.9.16.2.47", "2.16.840.1.101.3.4.2.1"


def der_items(b: bytes) -> list[tuple[int, bytes, bytes]]:
    out, i = [], 0
    while i < len(b):
        if i + 2 > len(b):
            raise ValueError("truncated DER")
        tag, n, j = b[i], b[i + 1], i + 2
        if n & 0x80:
            k = n & 0x7F
            if not 0 < k <= 4:
                raise ValueError("bad DER length")
            n, j = int.from_bytes(b[j:j + k], "big"), j + k
        if j + n > len(b):
            raise ValueError("truncated DER")
        out.append((tag, b[j:j + n], b[i:j + n]))
        i = j + n
    return out


def oid_str(c: bytes) -> str:
    nums, n = [], 0
    for x in c:
        n = (n << 7) | (x & 0x7F)
        if not x & 0x80:
            nums.append(n)
            n = 0
    first = min(nums[0] // 40, 2)
    return ".".join(map(str, [first, nums[0] - 40 * first, *nums[1:]]))


def verify_token(token: bytes, digest: bytes, cert: x509.Certificate) -> datetime:
    """genTime, if [token] is a time-stamp over [digest] by [cert]'s key; ValueError otherwise."""
    from cryptography.hazmat.primitives import serialization

    cert_der = cert.public_bytes(serialization.Encoding.DER)
    ci = der_items(der_items(token)[0][1])
    if oid_str(ci[0][1]) != OID_SIGNED_DATA:
        raise ValueError("not CMS SignedData")
    sd = der_items(der_items(ci[1][1])[0][1])
    encap = der_items(sd[2][1])
    if oid_str(encap[0][1]) != OID_TST_INFO:
        raise ValueError("the content is not a TSTInfo")
    tst_der = der_items(encap[1][1])[0][1]
    si = der_items(der_items(sd[-1][1])[0][1])
    attrs_el = next((e for e in si if e[0] == 0xA0), None)
    if attrs_el is None:
        raise ValueError("no signed attributes")
    got = {}
    for a in der_items(attrs_el[1]):
        a_oid, a_vals = der_items(a[1])
        got[oid_str(a_oid[1])] = der_items(a_vals[1])[0][1]
    if OID_CONTENT_TYPE not in got or oid_str(got[OID_CONTENT_TYPE]) != OID_TST_INFO:
        raise ValueError("the contentType attribute is not TSTInfo")
    if got.get(OID_MESSAGE_DIGEST) != hashlib.sha256(tst_der).digest():
        raise ValueError("the messageDigest attribute doesn't match the TSTInfo")
    if OID_SIGNING_CERT_V2 not in got:
        raise ValueError("no signingCertificateV2 attribute")
    ess = der_items(der_items(der_items(got[OID_SIGNING_CERT_V2])[0][1])[0][1])
    cert_hash = next(e[1] for e in ess if e[0] == 0x04)
    if cert_hash != hashlib.sha256(cert_der).digest():
        raise ValueError("the token names another TSA certificate")
    eku = cert.extensions.get_extension_for_class(x509.ExtendedKeyUsage)
    if not eku.critical or list(eku.value) != [ExtendedKeyUsageOID.TIME_STAMPING]:
        raise ValueError("the certificate is not a TSA certificate")
    try:
        cert.public_key().verify(si[-1][1], b"\x31" + attrs_el[2][1:], ec.ECDSA(hashes.SHA256()))
    except InvalidSignature as e:
        raise ValueError("the token's signature does not verify") from e
    tst = der_items(der_items(tst_der)[0][1])
    imprint = der_items(tst[2][1])
    if oid_str(der_items(imprint[0][1])[0][1]) != OID_SHA256 or imprint[1][1] != digest:
        raise ValueError("the token is over another digest")
    s = tst[4][1].decode()
    main, _, frac = s.rstrip("Z").partition(".")
    at = datetime.strptime(main, "%Y%m%d%H%M%S").replace(tzinfo=UTC)
    return at.replace(microsecond=int((frac + "000000")[:6])) if frac else at


# ---- JWS ---------------------------------------------------------------------------------------------


def jwk_key(jwk: dict) -> ec.EllipticCurvePublicKey:
    if jwk.get("kty") != "EC" or jwk.get("crv") != "P-256":
        raise ValueError("not a P-256 JWK")
    x, y = (int.from_bytes(b64u(jwk[c]), "big") for c in ("x", "y"))
    return ec.EllipticCurvePublicNumbers(x, y, ec.SECP256R1()).public_key()


def thumbprint(jwk: dict) -> str:
    """RFC 7638."""
    body = json.dumps({k: jwk[k] for k in ("crv", "kty", "x", "y")}, separators=(",", ":"), sort_keys=True)
    return base64.urlsafe_b64encode(hashlib.sha256(body.encode()).digest()).rstrip(b"=").decode()


def open_jws(compact: str, typ: str) -> tuple[dict, dict]:
    """(header, payload) after checking the ES256 signature by the header's own `jwk`."""
    parts = compact.strip().split(".")
    if len(parts) != 3:
        raise ValueError("not a compact JWS")
    header = json.loads(b64u(parts[0]))
    if header.get("alg") != "ES256" or header.get("typ") != typ:
        raise ValueError(f"expected an ES256 JWS of typ {typ}")
    sig = b64u(parts[2])
    if len(sig) != 64:
        raise ValueError("ES256 signatures are 64 bytes")
    der = encode_dss_signature(int.from_bytes(sig[:32], "big"), int.from_bytes(sig[32:], "big"))
    try:
        jwk_key(header["jwk"]).verify(der, f"{parts[0]}.{parts[1]}".encode(), ec.ECDSA(hashes.SHA256()))
    except (InvalidSignature, KeyError) as e:
        raise ValueError("the signature does not verify") from e
    if thumbprint(header["jwk"]) != header.get("kid"):
        raise ValueError("the kid is not the key's thumbprint")
    return header, json.loads(b64u(parts[1]))


# ---- audit -------------------------------------------------------------------------------------------


class Report:
    def __init__(self, out=sys.stdout) -> None:
        self.failures: list[str] = []
        self.out = out

    def ok(self, msg: str) -> None:
        print(f"ok    {msg}", file=self.out)

    def note(self, msg: str) -> None:
        print(f"note  {msg}", file=self.out)

    def fail(self, msg: str) -> None:
        self.failures.append(msg)
        print(f"FAIL  {msg}", file=self.out)


def event_hash(prev: bytes, e: dict) -> bytes:
    return hashlib.sha256(prev + jcs({k: e[k] for k in EVENT_FIELDS})).digest()


def check_chain(events: list[dict], r: Report) -> dict[int, bytes]:
    """seq → hash as recomputed, for the events that chain; stops at the first break."""
    hashes: dict[int, bytes] = {}
    if not events:
        r.note("the event file is empty")
        return hashes
    first = events[0]["seq"]
    prev = GENESIS if first == 1 else bytes.fromhex(events[0]["prev_hash"])
    if first != 1:
        r.note(f"the events start at {first}, so the chain is checked from there")
    for i, e in enumerate(events):
        if e["seq"] != first + i:
            r.fail(f"event {first + i} is missing (next is {e['seq']})")
            return hashes
        if bytes.fromhex(e["prev_hash"]) != prev:
            r.fail(f"event {e['seq']}: prev_hash is not event {e['seq'] - 1}'s hash")
            return hashes
        h = event_hash(prev, e)
        if h.hex() != e["hash"]:
            r.fail(f"event {e['seq']} was changed after it was written")
            return hashes
        hashes[e["seq"]] = h
        prev = h
    r.ok(f"events {first}..{events[-1]['seq']} form an unbroken hash chain")
    return hashes


def check_audit(events: list[dict], anchors: list[str], org_keys: list[dict], tsa_cert: x509.Certificate | None,
                r: Report) -> None:
    hashes = check_chain(events, r)
    orgs = {e["org_id"] for e in events}
    if len(orgs) > 1:
        r.fail("the event file mixes orgs")
    pinned = {thumbprint(k) for k in org_keys}
    checkpoints: dict[int, dict] = {}
    cert_from_files: set[bytes] = set()
    for i, compact in enumerate(anchors, 1):
        try:
            header, payload = open_jws(compact, ANCHOR_TYP)
        except ValueError as e:
            r.fail(f"anchor file {i}: {e}")
            continue
        day = payload.get("day")
        if pinned and header["kid"] not in pinned:
            r.fail(f"anchor {day}: signed by key {header['kid']}, not a pinned org key")
            continue
        if payload.get("type") != "birdseye-audit-anchor" or (orgs and payload.get("org_id") not in orgs):
            r.fail(f"anchor {day}: not an anchor file for this org")
            continue
        r.ok(f"anchor {day}: signature by {header['kid']}" + ("" if pinned else " (not pinned: pass --org-key)"))
        if payload.get("tsa_certificate"):
            cert_from_files.add(base64.b64decode(payload["tsa_certificate"]))
        for c in payload["checkpoints"]:
            if c["seq"] in checkpoints and checkpoints[c["seq"]] != c:
                r.fail(f"checkpoint {c['seq']} differs between anchor files")
            checkpoints[c["seq"]] = c
    if tsa_cert is None and len(cert_from_files) == 1:
        tsa_cert = x509.load_der_x509_certificate(cert_from_files.pop())
        r.note("using the TSA certificate in the anchor files (pin it with --tsa-cert)")
    elif tsa_cert is None and cert_from_files:
        r.fail("the anchor files carry different TSA certificates: pass --tsa-cert")
    if not checkpoints:
        r.note("no checkpoints to check")
        return
    lo = min(hashes) if hashes else None
    prev = None
    for n in sorted(checkpoints):
        c = checkpoints[n]
        h = hashlib.sha256(jcs({k: c[k] for k in CHECKPOINT_FIELDS})).digest()
        bad = []
        if h.hex() != c["hash"]:
            bad.append("its hash doesn't match its fields")
        if prev is not None and prev["seq"] + 1 == n and (c["prev_hash"] != prev["hash"]
                                                          or c["first_seq"] != prev["last_seq"] + 1):
            bad.append(f"it doesn't follow checkpoint {prev['seq']}")
        span = range(c["first_seq"], c["last_seq"] + 1)
        if lo is not None and c["last_seq"] < lo:
            r.note(f"checkpoint {n}: events {span.start}..{span.stop - 1} are before the export; skipped")
        elif any(s not in hashes for s in span):
            bad.append(f"events {span.start}..{span.stop - 1} are missing from the chain (removed, or the "
                       "export is incomplete)")
        elif hashes[c["last_seq"]].hex() != c["head_hash"]:
            bad.append(f"the chain's hash at event {c['last_seq']} differs: events were rewritten")
        elif merkle_root([hashes[s] for s in span]).hex() != c["merkle_root"]:
            bad.append(f"the Merkle root of events {span.start}..{span.stop - 1} differs: events were rewritten")
        if tsa_cert is not None:
            if not c.get("tst"):
                bad.append("it has no time-stamp")
            else:
                try:
                    at = verify_token(base64.b64decode(c["tst"]), h, tsa_cert)
                    made = datetime.fromisoformat(c["at"].replace("Z", "+00:00"))
                    if abs((at - made).total_seconds()) > MAX_STAMP_SKEW_S:
                        bad.append(f"its time-stamp ({at.isoformat()}) is far from its time")
                except (ValueError, IndexError, StopIteration) as e:
                    bad.append(f"time-stamp: {e}")
        if bad:
            r.fail(f"checkpoint {n}: " + "; ".join(bad))
        else:
            r.ok(f"checkpoint {n} (events {span.start}..{span.stop - 1}, {c['at']})"
                 + (", time-stamped" if tsa_cert is not None else ""))
        prev = c
    last = max(c["last_seq"] for c in checkpoints.values())
    if hashes and max(hashes) > last:
        r.note(f"events {last + 1}..{max(hashes)} are after the last checkpoint in these files")


def main(argv: list[str] | None = None, out=sys.stdout) -> int:
    ap = argparse.ArgumentParser(prog="birdseye-verify", description=__doc__.split("\n\n")[0])
    sub = ap.add_subparsers(dest="cmd", required=True)
    a = sub.add_parser("audit", help="check an audit log export against daily anchor files")
    a.add_argument("--events", required=True, type=Path)
    a.add_argument("--anchor", action="append", default=[], type=Path)
    a.add_argument("--org-key", action="append", default=[], type=Path, help="a pinned org key (JWK JSON)")
    a.add_argument("--tsa-cert", type=Path)
    args = ap.parse_args(argv)
    r = Report(out)
    try:
        if args.cmd == "audit":
            events = [json.loads(line) for line in args.events.read_text().splitlines() if line.strip()]
            anchors = [p.read_text() for p in args.anchor]
            keys = [json.loads(p.read_text()) for p in args.org_key]
            cert = x509.load_pem_x509_certificate(args.tsa_cert.read_bytes()) if args.tsa_cert else None
            check_audit(events, anchors, keys, cert, r)
    except (OSError, ValueError, KeyError) as e:
        print(f"error: {e}", file=sys.stderr)
        return 2
    print(f"{'FAILED' if r.failures else 'PASSED'}: {len(r.failures)} problem(s)", file=out)
    return 1 if r.failures else 0


if __name__ == "__main__":
    raise SystemExit(main())
