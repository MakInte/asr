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

A rewrite of a past event, even with the rest of the chain re-hashed to match, fails step 3.

  birdseye-verify.py pack PACK.zip [--anchor DAY.jws ...] [--org-key JWK.json ...] [--tsa-cert TSA.pem]
                          [--events EVENTS.jsonl]

PACK is a work order's evidence pack (GET /api/v1/work-orders/{id}/evidence-pack). The check:

  1. manifest.jws is the org key's signature over manifest.json, and every file in the zip is listed there
     with its SHA-256 (and nothing else is in the zip);
  2. each session's manifest hashes to the digest its receipt names, is signed by the device's key, and
     each audio file hashes to the receipt's digest for its chunk;
  3. each photo hashes to the digest in its device-signed photo manifest;
  4. each audit event in the pack is intact, sits in its checkpoint by an RFC 9162 inclusion proof, and the
     checkpoint is time-stamped by the TSA and, where an anchor file covers it, matches that file;
  5. the audit events vouch for the content: the session's finalization names its manifest digest, each
     report Revision its request digest, and each photo and sign-off was logged.

A checkpoint made the day the pack was made is in the next day's anchor file: pass that with --anchor.
With --events (the full audit export), the pack's own `evidence_pack.made` event is found and checked too.

Exit status 0 when every check passes, 1 when one fails, 2 when the input can't be read.
"""

from __future__ import annotations

import argparse
import base64
import hashlib
import json
import math
import sys
import zipfile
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
PACK_TYP, RECEIPT_TYP = "fv-evidence-pack+jws", "fv-receipt+jws"
MANIFEST_TYP, PHOTO_TYP = "fv-manifest+jws", "fv-photo+jws"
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


def verify_jws(key: ec.EllipticCurvePublicKey | None, compact: str, typ: str,
               detached: bytes | None = None) -> tuple[dict, bytes]:
    """(header, payload) of an ES256 compact JWS by [key] (None: the header's own `jwk`, whose thumbprint
    must be the kid). With [detached], the payload segment is empty and the signature is over those bytes."""
    parts = compact.strip().split(".")
    if len(parts) != 3:
        raise ValueError("not a compact JWS")
    header = json.loads(b64u(parts[0]))
    if header.get("alg") != "ES256" or header.get("typ") != typ:
        raise ValueError(f"expected an ES256 JWS of typ {typ}")
    if key is None:
        if "jwk" not in header or thumbprint(header["jwk"]) != header.get("kid"):
            raise ValueError("the kid is not the key's thumbprint")
        key = jwk_key(header["jwk"])
    if detached is not None:
        if parts[1]:
            raise ValueError("the payload should be detached")
        parts[1] = base64.urlsafe_b64encode(detached).rstrip(b"=").decode()
    sig = b64u(parts[2])
    if len(sig) != 64:
        raise ValueError("ES256 signatures are 64 bytes")
    der = encode_dss_signature(int.from_bytes(sig[:32], "big"), int.from_bytes(sig[32:], "big"))
    try:
        key.verify(der, f"{parts[0]}.{parts[1]}".encode(), ec.ECDSA(hashes.SHA256()))
    except InvalidSignature as e:
        raise ValueError("the signature does not verify") from e
    return header, b64u(parts[1])


def open_jws(compact: str, typ: str) -> tuple[dict, dict]:
    """(header, payload) after checking the ES256 signature by the header's own `jwk`."""
    header, payload = verify_jws(None, compact, typ)
    return header, json.loads(payload)


def spki_key(b64: str) -> ec.EllipticCurvePublicKey:
    from cryptography.hazmat.primitives import serialization

    key = serialization.load_der_public_key(base64.b64decode(b64))
    if not isinstance(key, ec.EllipticCurvePublicKey) or key.curve.name != "secp256r1":
        raise ValueError("the device key is not P-256")
    return key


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
        h = checkpoint_hash(c)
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
        if tsa_cert is not None and (why := stamp_problem(c, h, tsa_cert)):
            bad.append(why)
        if bad:
            r.fail(f"checkpoint {n}: " + "; ".join(bad))
        else:
            r.ok(f"checkpoint {n} (events {span.start}..{span.stop - 1}, {c['at']})"
                 + (", time-stamped" if tsa_cert is not None else ""))
        prev = c
    last = max(c["last_seq"] for c in checkpoints.values())
    if hashes and max(hashes) > last:
        r.note(f"events {last + 1}..{max(hashes)} are after the last checkpoint in these files")


def checkpoint_hash(c: dict) -> bytes:
    return hashlib.sha256(jcs({k: c[k] for k in CHECKPOINT_FIELDS})).digest()


def stamp_problem(c: dict, h: bytes, cert: x509.Certificate) -> str | None:
    if not c.get("tst"):
        return "it has no time-stamp"
    try:
        at = verify_token(base64.b64decode(c["tst"]), h, cert)
    except (ValueError, IndexError, StopIteration) as e:
        return f"time-stamp: {e}"
    if abs((at - datetime.fromisoformat(c["at"].replace("Z", "+00:00"))).total_seconds()) > MAX_STAMP_SKEW_S:
        return f"its time-stamp ({at.isoformat()}) is far from its time"
    return None


class PackFiles:
    def __init__(self, z: zipfile.ZipFile) -> None:
        self.z, self.names = z, set(z.namelist())

    def has(self, name: str) -> bool:
        return name in self.names

    def bytes(self, name: str) -> bytes:
        return self.z.read(name)

    def json(self, name: str):
        return json.loads(self.z.read(name))

    def under(self, prefix: str, suffix: str = "") -> list[str]:
        return sorted(n for n in self.names if n.startswith(prefix) and n.endswith(suffix))


def check_pack(path: Path, extra_anchors: list[str], org_keys: list[dict], tsa_cert: x509.Certificate | None,
               export: list[dict] | None, r: Report) -> None:
    try:
        z = zipfile.ZipFile(path)
    except zipfile.BadZipFile as e:
        raise Bad(f"not a zip file: {e}") from e
    if len(z.namelist()) != len(set(z.namelist())):
        r.fail("the zip has two entries with the same name")
    f = PackFiles(z)
    for name in ("manifest.json", "manifest.jws"):
        if not f.has(name):
            raise Bad(f"no {name}: not an evidence pack")

    # 1. the signed manifest and the files it lists
    body = f.bytes("manifest.json")
    try:
        header, signed = verify_jws(None, f.bytes("manifest.jws").decode(), PACK_TYP)
    except ValueError as e:
        r.fail(f"manifest.jws: {e}")
        return
    if signed != body:
        r.fail("manifest.jws signs other content than manifest.json")
        return
    m = json.loads(body)
    if m.get("type") != "birdseye-evidence-pack":
        r.fail("manifest.json is not an evidence pack manifest")
        return
    pinned = {thumbprint(k) for k in org_keys}
    keys = {}
    for k in m.get("org_keys", []):
        if thumbprint(k["jwk"]) != k["kid"]:
            r.fail(f"org key {k['kid']}: the kid is not its thumbprint")
        keys[k["kid"]] = jwk_key(k["jwk"])
    if header["kid"] not in keys:
        r.fail(f"the pack is signed by {header['kid']}, which is not among its org keys")
    if pinned and header["kid"] not in pinned:
        r.fail(f"the pack is signed by key {header['kid']}, not a pinned org key")
        return
    r.ok(f"work order {m['work_order_id']}: pack made {m['made_at']}, signed by {header['kid']}"
         + ("" if pinned else " (not pinned: pass --org-key)"))
    listed = {x["path"]: x for x in m["files"]}
    for name in sorted(f.names - {"manifest.json", "manifest.jws"}):
        if name not in listed:
            r.fail(f"{name} is in the zip but not in the manifest")
    bad_files = 0
    for name, x in listed.items():
        if not f.has(name):
            r.fail(f"{name} is in the manifest but not in the zip")
            bad_files += 1
            continue
        data = f.bytes(name)
        if hashlib.sha256(data).hexdigest() != x["sha256"] or len(data) != x["bytes"]:
            r.fail(f"{name} was changed: its SHA-256 differs from the manifest's")
            bad_files += 1
    if not bad_files:
        r.ok(f"all {len(listed)} files match the manifest")
    for note in m.get("notes", []):
        r.note(note)

    org = m["org_id"]
    events = [json.loads(x) for x in f.bytes("audit/events.jsonl").decode().splitlines() if x.strip()] \
        if f.has("audit/events.jsonl") else []
    by_subject: dict[str, list[dict]] = {}
    for e in events:
        by_subject.setdefault(e["subject"], []).append(e)

    def logged(subject: str, action: str, **detail) -> bool:
        return any(e["action"] == action and all((e.get("detail") or {}).get(k) == v for k, v in detail.items())
                   for e in by_subject.get(subject, []))

    # 2. sessions: manifest, device signature, receipt, audio
    for sj in f.under("sessions/", "/session.json"):
        sid = sj.split("/")[1]
        s = f.json(sj)
        man, digest = s["session"].get("manifest"), s.get("manifest_sha256")
        problems: list[str] = []
        if man is None or hashlib.sha256(jcs(man)).hexdigest() != digest:
            problems.append("its manifest doesn't hash to the stored digest")
        if man is not None and s["session"].get("manifest_jws") and s.get("device_public_key"):
            try:
                verify_jws(spki_key(s["device_public_key"]), s["session"]["manifest_jws"], MANIFEST_TYP, jcs(man))
            except ValueError as e:
                problems.append(f"device signature: {e}")
        else:
            r.note(f"session {sid}: the manifest is not device-signed (baseline mode, or no device key)")
        expected = {c["seq"]: c["sha256"] for c in (man or {}).get("audio", {}).get("chunks", [])}
        rj = f"sessions/{sid}/receipt.jws"
        receipt = None
        if f.has(rj):
            try:
                rh = json.loads(b64u(f.bytes(rj).decode().split(".")[0]))
                if rh.get("kid") not in keys:
                    raise ValueError(f"signed by {rh.get('kid')}, not an org key in the pack")
                receipt = json.loads(verify_jws(keys[rh["kid"]], f.bytes(rj).decode(), RECEIPT_TYP)[1])
            except ValueError as e:
                problems.append(f"receipt: {e}")
        if receipt is not None:
            if receipt.get("session_id") != sid or receipt.get("manifest_sha256") != digest:
                problems.append("the receipt names another session or manifest")
            for c in receipt.get("chunks", []):
                if expected and expected.get(c["seq"]) != c["sha256"]:
                    problems.append(f"chunk {c['seq']}: the receipt and the manifest disagree")
                audio = [n for n in f.under(f"sessions/{sid}/audio/{c['seq']:05d}.")]
                if not audio:
                    r.note(f"session {sid}: chunk {c['seq']}'s audio is not in the pack")
                elif hashlib.sha256(f.bytes(audio[0])).hexdigest() != c["sha256"]:
                    problems.append(f"chunk {c['seq']}: the audio doesn't match the receipt")
        if digest and not logged(sid, "session.finalized", manifest_sha256=digest):
            problems.append("no audit event records its finalization with this manifest digest")
        if problems:
            r.fail(f"session {sid}: " + "; ".join(problems))
        else:
            n = len(receipt["chunks"]) if receipt else 0
            r.ok(f"session {sid}: manifest, receipt and {n} audio chunk(s) agree, finalization logged")

    # 3. photos
    for pj in f.under("photos/", ".json"):
        ph = f.json(pj)["photo"]
        dev = f.json(pj).get("device_public_key")
        pid, problems = ph["id"], []
        content = [n for n in f.under(f"photos/{pid}.") if not n.endswith(".json")]
        if not content:
            r.note(f"photo {pid}: the image is not in the pack")
        elif hashlib.sha256(f.bytes(content[0])).hexdigest() != ph["sha256"]:
            problems.append("the image doesn't match its digest")
        if (ph.get("manifest") or {}).get("sha256") != ph["sha256"]:
            problems.append("its manifest names another digest")
        if ph.get("manifest_jws") and dev:
            try:
                verify_jws(spki_key(dev), ph["manifest_jws"], PHOTO_TYP, jcs(ph["manifest"]))
            except ValueError as e:
                problems.append(f"device signature: {e}")
        else:
            problems.append("its manifest is not device-signed")
        if not logged(pid, "photo.stored"):
            problems.append("no audit event records it")
        if problems:
            r.fail(f"photo {pid} ({ph.get('kind')}): " + "; ".join(problems))
        else:
            r.ok(f"photo {pid} ({ph.get('kind')}): image, device-signed manifest and audit event agree")

    # 5 (part). reports, sign-offs, the work order: the log vouches for them
    for rp in f.under("reports/", ".json"):
        doc = f.json(rp)
        rid = doc["report"]["id"]
        missing = [str(v["version"]) for v in doc["revisions"]
                   if not logged(rid, f"report.{v['kind']}", revision_id=str(v["id"]),
                                 request_sha256=v["request_sha256"])]
        if missing:
            r.fail(f"report {rid}: revision(s) {', '.join(missing)} are not in the audit log as stored")
        else:
            r.ok(f"report {rid}: {len(doc['revisions'])} revision(s) match the audit log")
    for so in f.under("sign_offs/", ".json"):
        sid = f.json(so)["sign_off"]["id"]
        (r.ok if logged(sid, "sign_off.signed") else r.fail)(
            f"sign-off {sid}: " + ("logged" if logged(sid, "sign_off.signed") else "no audit event records it"))
    wo = m["work_order_id"]
    (r.ok if logged(wo, "work_order.created") else r.fail)(
        f"work order {wo}: " + ("creation logged" if logged(wo, "work_order.created") else "no creation event"))

    # 4. the audit events, their proofs, checkpoints, anchors
    proofs = {p["seq"]: p for p in (f.json("audit/proofs.json") if f.has("audit/proofs.json") else [])}
    checkpoints = {c["seq"]: c for c in (f.json("audit/checkpoints.json") if f.has("audit/checkpoints.json")
                                         else [])}
    if tsa_cert is None and f.has("audit/tsa.pem"):
        tsa_cert = x509.load_pem_x509_certificate(f.bytes("audit/tsa.pem"))
        r.note("using the TSA certificate in the pack (pin it with --tsa-cert)")
    bad = 0
    for e in events:
        h = event_hash(bytes.fromhex(e["prev_hash"]), e)
        pr = proofs.get(e["seq"])
        c = checkpoints.get(pr["checkpoint"]) if pr else None
        why = None
        if e["org_id"] != org:
            why = "it belongs to another org"
        elif h.hex() != e["hash"]:
            why = "it was changed after it was written"
        elif c is None:
            why = "no checkpoint covers it"
        elif not (pr["index"] == e["seq"] - c["first_seq"] and pr["size"] == c["last_seq"] - c["first_seq"] + 1):
            why = f"its proof doesn't fit checkpoint {c['seq']}"
        else:
            try:
                if root_from_proof(h, pr["index"], pr["size"], [bytes.fromhex(x) for x in pr["path"]]).hex() \
                        != c["merkle_root"]:
                    why = f"it is not in checkpoint {c['seq']}'s Merkle tree"
            except ValueError as err:
                why = f"its proof: {err}"
        if why:
            r.fail(f"audit event {e['seq']} ({e['action']}): {why}")
            bad += 1
    if events and not bad:
        r.ok(f"{len(events)} audit event(s) are intact and each is in its checkpoint")
    anchored: dict[int, str] = {}
    anchor_texts = [f.bytes(n).decode() for n in f.under("audit/anchors/", ".jws")] + extra_anchors
    for compact in anchor_texts:
        try:
            ah, ap = open_jws(compact, ANCHOR_TYP)
        except ValueError as e:
            r.fail(f"anchor file: {e}")
            continue
        if ah["kid"] not in keys or (pinned and ah["kid"] not in pinned) or ap.get("org_id") != org:
            r.fail(f"anchor {ap.get('day')}: not this org's (key {ah['kid']})")
            continue
        for ac in ap["checkpoints"]:
            mine = checkpoints.get(ac["seq"])
            if mine is not None and ac["hash"] != mine["hash"]:
                r.fail(f"checkpoint {ac['seq']} differs from the one in anchor {ap['day']}: the log was rewritten")
            elif mine is not None:
                anchored[ac["seq"]] = ap["day"]
    for n, c in sorted(checkpoints.items()):
        h, problems = checkpoint_hash(c), []
        if h.hex() != c["hash"]:
            problems.append("its hash doesn't match its fields")
        if tsa_cert is not None and (why := stamp_problem(c, h, tsa_cert)):
            problems.append(why)
        if problems:
            r.fail(f"checkpoint {n}: " + "; ".join(problems))
            continue
        stamped = ", time-stamped" if tsa_cert is not None else ""
        if n in anchored:
            r.ok(f"checkpoint {n} ({c['at']}){stamped}, in anchor file {anchored[n]}")
        else:
            r.note(f"checkpoint {n} ({c['at']}){stamped}: in no anchor file given; pass the one for "
                   f"{c['at'][:10]} with --anchor")

    # The pack's own event, in the full export.
    if export is not None:
        check_chain(export, r)
        made = hashlib.sha256(body).hexdigest()
        if any(e["action"] == "evidence_pack.made" and e["subject"] == wo
               and (e.get("detail") or {}).get("manifest_sha256") == made for e in export):
            r.ok("the audit log records this pack being made")
        else:
            r.fail("no evidence_pack.made event in the audit log names this pack's manifest")
        full = {e["seq"]: e for e in export}
        if any(e["seq"] in full and full[e["seq"]]["hash"] != e["hash"] for e in events):
            r.fail("the pack's audit events differ from the exported log")


def main(argv: list[str] | None = None, out=sys.stdout) -> int:
    ap = argparse.ArgumentParser(prog="birdseye-verify", description=__doc__.split("\n\n")[0])
    sub = ap.add_subparsers(dest="cmd", required=True)
    a = sub.add_parser("audit", help="check an audit log export against daily anchor files")
    a.add_argument("--events", required=True, type=Path)
    a.add_argument("--anchor", action="append", default=[], type=Path)
    a.add_argument("--org-key", action="append", default=[], type=Path, help="a pinned org key (JWK JSON)")
    a.add_argument("--tsa-cert", type=Path)
    k = sub.add_parser("pack", help="check a work order's evidence pack")
    k.add_argument("pack", type=Path)
    k.add_argument("--anchor", action="append", default=[], type=Path)
    k.add_argument("--org-key", action="append", default=[], type=Path, help="a pinned org key (JWK JSON)")
    k.add_argument("--tsa-cert", type=Path)
    k.add_argument("--events", type=Path, help="the full audit export, to find the pack's own event")
    args = ap.parse_args(argv)
    r = Report(out)
    try:
        if args.cmd == "audit":
            events = [json.loads(line) for line in args.events.read_text().splitlines() if line.strip()]
            anchors = [p.read_text() for p in args.anchor]
            keys = [json.loads(p.read_text()) for p in args.org_key]
            cert = x509.load_pem_x509_certificate(args.tsa_cert.read_bytes()) if args.tsa_cert else None
            check_audit(events, anchors, keys, cert, r)
        else:
            anchors = [p.read_text() for p in args.anchor]
            keys = [json.loads(p.read_text()) for p in args.org_key]
            cert = x509.load_pem_x509_certificate(args.tsa_cert.read_bytes()) if args.tsa_cert else None
            export = ([json.loads(line) for line in args.events.read_text().splitlines() if line.strip()]
                      if args.events else None)
            check_pack(args.pack, anchors, keys, cert, export, r)
    except (OSError, ValueError, KeyError, Bad) as e:
        print(f"error: {e}", file=sys.stderr)
        return 2
    print(f"{'FAILED' if r.failures else 'PASSED'}: {len(r.failures)} problem(s)", file=out)
    return 1 if r.failures else 0


if __name__ == "__main__":
    raise SystemExit(main())
