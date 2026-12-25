"""Android key attestation at enrolment (10 §6.1, 11 §3.4; plan 13 T5.3).

The phone makes its device key (`K_dev`) in the Keystore with a challenge this server issued
(`GET /devices/attestation-challenge`) and sends the key's certificate chain with `POST /devices`. The chain
is accepted when:

- every certificate is signed by the next, the last one has a Google attestation root's public key, and the
  certificates above the leaf are inside their validity (RKP certificates are short-lived);
- no certificate is on Google's revocation list (`attestation/status`), as an admin imported it onto the
  appliance (T8.12, `ImportedRevocationList`); the verdict records which list was used and how old it was;
- only the leaf carries the attestation extension (KeyDescription, OID 1.3.6.1.4.1.11129.2.1.17);
- its `attestationChallenge` is a challenge this server issued and that hasn't expired;
- the leaf's key is the SPKI being registered, and the key was generated in the Keystore (`origin`);
- `attestationSecurityLevel` is TrustedEnvironment or StrongBox, and the root of trust says a locked
  bootloader and a verified boot;
- `attestationApplicationId` names a configured package with one of its configured signing digests.

`allow_software` (development only) also accepts the emulator: Software security level, a root that isn't
Google's (the emulator signs with a throwaway "Droid Unregistered Device CA"), no root of trust. Everything
else is still checked. The verdict says which way it passed.

Challenges are stateless, like DPoP nonces: version ‖ issued-at ‖ random ‖ HMAC. They aren't single-use;
a key can be enrolled only once (its thumbprint is tied to one install), so a replayed chain gains nothing.
"""

from __future__ import annotations

import base64
import binascii
import hashlib
import hmac
import json
import logging
import os
import secrets
import struct
import threading
import time
import urllib.request
from collections.abc import Callable, Iterable
from dataclasses import asdict, dataclass, field
from datetime import UTC, datetime
from importlib import resources

from cryptography import x509
from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import serialization

log = logging.getLogger(__name__)

KEY_DESCRIPTION_OID = x509.ObjectIdentifier("1.3.6.1.4.1.11129.2.1.17")
SECURITY_LEVELS = {0: "Software", 1: "TrustedEnvironment", 2: "StrongBox"}
BOOT_STATES = {0: "Verified", 1: "SelfSigned", 2: "Unverified", 3: "Failed"}
ORIGIN_GENERATED = 0

# AuthorizationList tags used here (AOSP attestation schema).
TAG_ORIGIN, TAG_ROOT_OF_TRUST, TAG_OS_VERSION, TAG_OS_PATCH, TAG_APP_ID = 702, 704, 705, 706, 709


# ---- DER ---------------------------------------------------------------------------------------

class DerError(ValueError):
    pass


@dataclass(frozen=True)
class Tlv:
    cls: int            # 0 universal, 2 context-specific
    constructed: bool
    tag: int
    value: bytes


def der_read(buf: bytes, i: int = 0) -> tuple[Tlv, int]:
    """One DER TLV at `buf[i:]` and the index after it. High tag numbers and long lengths supported."""
    try:
        first = buf[i]
        i += 1
        tag = first & 0x1F
        if tag == 0x1F:
            tag = 0
            while True:
                b = buf[i]
                i += 1
                tag = (tag << 7) | (b & 0x7F)
                if not b & 0x80:
                    break
                if tag > 1 << 24:
                    raise DerError("tag number too large")
        length = buf[i]
        i += 1
        if length & 0x80:
            n = length & 0x7F
            if n == 0 or n > 4:
                raise DerError("unsupported length")
            length = int.from_bytes(buf[i:i + n], "big")
            i += n
    except IndexError:
        raise DerError("truncated") from None
    if i + length > len(buf):
        raise DerError("truncated")
    return Tlv(first >> 6, bool(first & 0x20), tag, buf[i:i + length]), i + length


def der_children(value: bytes) -> list[Tlv]:
    out, i = [], 0
    while i < len(value):
        tlv, i = der_read(value, i)
        out.append(tlv)
    return out


def der_one(buf: bytes) -> Tlv:
    tlv, end = der_read(buf)
    if end != len(buf):
        raise DerError("trailing bytes")
    return tlv


def der_int(t: Tlv) -> int:
    if t.cls != 0 or t.tag not in (2, 10):  # INTEGER or ENUMERATED
        raise DerError("expected an integer")
    return int.from_bytes(t.value, "big", signed=True)


def der_octets(t: Tlv) -> bytes:
    if t.cls != 0 or t.tag != 4:
        raise DerError("expected an OCTET STRING")
    return t.value


def der_bool(t: Tlv) -> bool:
    if t.cls != 0 or t.tag != 1 or len(t.value) != 1:
        raise DerError("expected a BOOLEAN")
    return t.value != b"\x00"


def der_seq(t: Tlv, tag: int = 16) -> list[Tlv]:
    if t.cls != 0 or t.tag != tag or not t.constructed:
        raise DerError("expected a SEQUENCE" if tag == 16 else "expected a SET")
    return der_children(t.value)


# ---- KeyDescription ----------------------------------------------------------------------------

@dataclass(frozen=True)
class RootOfTrust:
    device_locked: bool
    verified_boot_state: str


@dataclass(frozen=True)
class AppId:
    packages: tuple[tuple[str, int], ...]   # (package name, version code)
    digests: tuple[str, ...]                # signing-certificate SHA-256, lower-case hex


@dataclass(frozen=True)
class KeyDescription:
    attestation_version: int
    security_level: str
    keymint_version: int
    challenge: bytes
    origin: int | None
    root_of_trust: RootOfTrust | None
    os_version: int | None
    os_patch_level: int | None
    app_id: AppId | None


def _auth_list(t: Tlv) -> dict[int, Tlv]:
    """AuthorizationList: a SEQUENCE of explicitly tagged [n] fields; the inner TLV of each."""
    out = {}
    for f in der_seq(t):
        if f.cls != 2 or not f.constructed:
            raise DerError("AuthorizationList field is not context-tagged")
        out[f.tag] = der_one(f.value)
    return out


def _app_id(raw: bytes) -> AppId:
    pkgs, digests = der_seq(der_one(raw))[:2]
    packages = []
    for p in der_seq(pkgs, tag=17):
        name, version = der_seq(p)[:2]
        packages.append((der_octets(name).decode("utf-8", "replace"), der_int(version)))
    return AppId(tuple(packages), tuple(der_octets(d).hex() for d in der_seq(digests, tag=17)))


def parse_key_description(ext_value: bytes) -> KeyDescription:
    f = der_seq(der_one(ext_value))
    if len(f) < 8:
        raise DerError("KeyDescription too short")
    sw, hw = _auth_list(f[6]), _auth_list(f[7])

    def pick(tag: int) -> Tlv | None:  # hardware-enforced wins
        return hw.get(tag) or sw.get(tag)

    rot = None
    if (t := pick(TAG_ROOT_OF_TRUST)) is not None:
        r = der_seq(t)
        rot = RootOfTrust(der_bool(r[1]), BOOT_STATES.get(der_int(r[2]), "Unknown"))
    app = sw.get(TAG_APP_ID)  # always software-enforced (the Keystore asks the package manager)
    return KeyDescription(
        attestation_version=der_int(f[0]),
        security_level=SECURITY_LEVELS.get(der_int(f[1]), "Unknown"),
        keymint_version=der_int(f[2]),
        challenge=der_octets(f[4]),
        origin=der_int(t) if (t := pick(TAG_ORIGIN)) is not None else None,
        root_of_trust=rot,
        os_version=der_int(t) if (t := pick(TAG_OS_VERSION)) is not None else None,
        os_patch_level=der_int(t) if (t := pick(TAG_OS_PATCH)) is not None else None,
        app_id=_app_id(der_octets(app)) if app is not None else None,
    )


# ---- challenges --------------------------------------------------------------------------------

class Challenges:
    """`v1 ‖ issued-at (8, seconds) ‖ random (16) ‖ HMAC (16)`: 41 bytes, inside the Keystore's 16–128."""

    VERSION = b"\x01"

    def __init__(self, secret: bytes | None, ttl: int, clock: Callable[[], float] = time.time) -> None:
        # Its own key, derived from the shared secret, so a DPoP nonce never passes as a challenge.
        base = secret or secrets.token_bytes(32)
        self.key = hmac.new(base, b"fieldvoice attestation challenge", hashlib.sha256).digest()
        self.ttl, self.clock = ttl, clock

    def _mac(self, payload: bytes) -> bytes:
        return hmac.new(self.key, payload, hashlib.sha256).digest()[:16]

    def issue(self) -> bytes:
        payload = self.VERSION + struct.pack(">Q", int(self.clock())) + secrets.token_bytes(16)
        return payload + self._mac(payload)

    def check(self, challenge: bytes) -> str | None:
        """None when valid, else why not."""
        if len(challenge) != 41 or challenge[:1] != self.VERSION:
            return "not a challenge from this server"
        if not hmac.compare_digest(challenge[25:], self._mac(challenge[:25])):
            return "not a challenge from this server"
        age = self.clock() - struct.unpack(">Q", challenge[1:9])[0]
        if age < -60:
            return "challenge issued in the future"
        if age > self.ttl:
            return "challenge expired"
        return None


# ---- revocation list ---------------------------------------------------------------------------

class StatusUnavailable(Exception):
    pass


class RevocationList:
    """Google's attestation status list, fetched and cached. A failed refresh keeps using the last good copy
    for up to `max_stale` seconds; with none, verification can't finish (the caller answers 503)."""

    def __init__(self, url: str = "", ttl: int = 3600, max_stale: int = 86400,
                 fetch: Callable[[str], bytes] | None = None, clock: Callable[[], float] = time.monotonic) -> None:
        self.url, self.ttl, self.max_stale, self.clock = url, ttl, max_stale, clock
        self.fetch = fetch or self._http_get
        self._entries: dict[str, dict] | None = None
        self._at = 0.0
        self._lock = threading.Lock()

    @staticmethod
    def _http_get(url: str) -> bytes:
        with urllib.request.urlopen(url, timeout=10) as r:  # noqa: S310 (fixed https URL from settings)
            return r.read(32 * 1024 * 1024)

    def entries(self) -> dict[str, dict]:
        """Blocking (one HTTP GET when the cache is old): call from a worker thread."""
        with self._lock:
            now = self.clock()
            if self._entries is not None and now - self._at < self.ttl:
                return self._entries
            try:
                data = json.loads(self.fetch(self.url))
                self._entries = {k.lower(): v for k, v in data["entries"].items()}
                self._at = now
            except Exception as e:  # noqa: BLE001 (network, JSON, shape: all mean "no fresh list")
                if self._entries is None or now - self._at > self.max_stale:
                    raise StatusUnavailable(f"attestation status list unavailable: {e}") from e
                log.warning("attestation status refresh failed, using the copy from %.0f s ago: %s", now - self._at, e)
            return self._entries

    def describe(self) -> dict:
        """What the last check used, kept in the verdict (T8.12)."""
        return {"source": "url", "fetched_s_ago": round(self.clock() - self._at)} if self._entries is not None \
            else {"source": "url"}


#: The import's own record beside the list (`birdseye attestation import` writes it): when Google listed it.
META_SUFFIX = ".meta.json"


class ImportedRevocationList(RevocationList):
    """Google's status list as an admin imported it onto the appliance (T8.12, `birdseye attestation import`).

    - Read again whenever the file changes (a stat per check), so an import needs no restart.
    - No file yet: revocation checking is off, logged, and each verdict says so; enrolment goes on.
    - Its age is when the list was downloaded (`listed_at` in the import's `.meta.json`, else the file's
      mtime), not when the api last read it: a list imported once and forgotten grows old.
    - Older than `max_age_days`: still used (revocations are rarely withdrawn, so an old list misses only the
      newest ones), with a warning and `stale` in every verdict; `birdseye preflight` warns too.
    - A file that can't be read or parsed keeps the last good copy; with none, enrolment answers 503.
    """

    def __init__(self, path: str, max_age_days: int = 30, clock: Callable[[], float] = time.time) -> None:
        super().__init__(path, fetch=file_fetch, clock=clock)
        self.path, self.max_age_days = path, max_age_days
        self._sig: tuple[float, int] | None = None
        self._listed: float | None = None
        self._missing_logged = False

    def entries(self) -> dict[str, dict]:
        with self._lock:
            try:
                st = os.stat(self.path)
            except FileNotFoundError:
                if not self._missing_logged:
                    log.warning("attestation revocation checking is off: no list at %s "
                                "(run `birdseye attestation import FILE`)", self.path)
                    self._missing_logged = True
                self._entries, self._sig, self._listed = None, None, None
                return {}
            sig = (st.st_mtime, st.st_size)
            if sig != self._sig:
                try:
                    data = json.loads(self.fetch(self.path))
                    self._entries = {k.lower(): v for k, v in data["entries"].items()}
                    self._sig, self._listed = sig, self._listed_at(st.st_mtime)
                    self._missing_logged = False
                except Exception as e:  # noqa: BLE001 (JSON, shape, I/O: all mean "no good list")
                    if self._entries is None:
                        raise StatusUnavailable(f"attestation status list at {self.path} unreadable: {e}") from e
                    log.warning("attestation status list at %s unreadable, using the last good copy: %s", self.path, e)
            age = self._age_days()
            if age is not None and age > self.max_age_days:
                log.warning("attestation status list is %.0f days old: import a newer one", age)
            return self._entries if self._entries is not None else {}

    def _listed_at(self, mtime: float) -> float:
        try:
            with open(self.path + META_SUFFIX, "rb") as f:
                return datetime.fromisoformat(json.loads(f.read(65536))["listed_at"]).timestamp()
        except (OSError, ValueError, KeyError, TypeError):
            return mtime

    def _age_days(self) -> float | None:
        return None if self._listed is None else (self.clock() - self._listed) / 86400

    def describe(self) -> dict:
        if self._entries is None:
            return {"source": "off"}
        age = self._age_days()
        out = {"source": "import", "age_days": round(age, 1) if age is not None else None, "entries": len(self._entries)}
        if age is not None and age > self.max_age_days:
            out["stale"] = True
        return out


def file_fetch(path: str) -> bytes:
    """The status list as an admin copied it onto the appliance (offline import)."""
    with open(path, "rb") as f:
        return f.read(32 * 1024 * 1024)


def revocation_list(status_file: str | None, status_url: str | None) -> RevocationList:
    """The appliance makes no outbound calls (plan §1 C): Google's status list comes from a file an admin
    copies in (`FV_ATTESTATION_STATUS_FILE`, re-read hourly), or is off. Fetching it from Google
    (`FV_ATTESTATION_STATUS_URL`) is an explicit opt-in for a deployment that is allowed to."""
    if status_file:
        return ImportedRevocationList(status_file)
    if status_url:
        return RevocationList(status_url)
    log.warning("attestation revocation checking is off: set FV_ATTESTATION_STATUS_FILE to an imported copy")
    return StaticRevocationList(off=True)


class StaticRevocationList(RevocationList):
    """A fixed list (tests), or none at all ([off]: revocation checking is off)."""

    def __init__(self, entries: dict[str, dict] | None = None, off: bool = False) -> None:
        super().__init__(fetch=lambda _: b"")
        self._entries, self._at, self.ttl = {k.lower(): v for k, v in (entries or {}).items()}, 0.0, float("inf")
        self.off = off

    def describe(self) -> dict:
        return {"source": "off"} if self.off else {"source": "static", "entries": len(self._entries or {})}


# ---- verification ------------------------------------------------------------------------------

def load_roots(pems: list[str] | None = None) -> list[bytes]:
    """SPKIs of the trusted roots. Default: `google_attestation_roots.json`, Google's list as served at
    https://android.googleapis.com/attestation/root (fetched 2026-12-14): the RSA root and the ECDSA root that
    started signing on 2026-02-01. Refresh the file when Google adds a root."""
    if pems is None:
        pems = json.loads(resources.files(__package__).joinpath("google_attestation_roots.json").read_text())
    return [spki(x509.load_pem_x509_certificate(p.encode())) for p in pems]


def spki(cert: x509.Certificate) -> bytes:
    return cert.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)


def parse_apps(spec: str) -> dict[str, set[str]]:
    """`package:sha256hex,package:sha256hex,…` (a package may repeat) → package → digests."""
    out: dict[str, set[str]] = {}
    for item in filter(None, (s.strip() for s in spec.split(","))):
        pkg, _, digest = item.partition(":")
        digest = digest.replace(":", "").strip().lower()
        if not pkg or len(digest) != 64 or any(c not in "0123456789abcdef" for c in digest):
            raise ValueError(f"attestation app {item!r}: want package:sha256-hex")
        out.setdefault(pkg.strip(), set()).add(digest)
    return out


@dataclass
class Verdict:
    """What enrolment learned about the key. `ok` is the policy answer; the rest is kept on the device row."""
    ok: bool
    code: str                           # "ok", or why not (Problem code suffix, see `refusal`)
    detail: str = ""
    security_level: str | None = None
    root: str | None = None             # "google" or "untrusted" (dev flag only)
    attestation_version: int | None = None
    keymint_version: int | None = None
    os_version: int | None = None
    os_patch_level: int | None = None
    verified_boot_state: str | None = None
    device_locked: bool | None = None
    packages: list[str] = field(default_factory=list)
    dev_flag: bool = False              # passed only because software attestation is allowed
    status_list: dict | None = None     # the revocation list this check used (T8.12): source, age, stale

    def summary(self) -> dict:
        return {k: v for k, v in asdict(self).items()
                if k in ("ok", "code") or not (v is None or v is False or v == [] or v == "")}


def _fail(code: str, detail: str, **kw) -> Verdict:
    return Verdict(False, code, detail, **kw)


class Attestor:
    def __init__(self, *, challenges: Challenges, status: RevocationList, apps: dict[str, set[str]],
                 roots: Iterable[bytes] | None = None, allow_software: bool = False,
                 now: Callable[[], datetime] = lambda: datetime.now(UTC)) -> None:
        self.challenges, self.status, self.apps = challenges, status, apps
        self.roots = set(load_roots() if roots is None else roots)
        self.allow_software, self.now = allow_software, now

    def verify(self, chain_b64: list[str] | None, registered_spki: bytes) -> Verdict:
        """Blocking (may fetch the status list). Raises `StatusUnavailable`; otherwise always a verdict."""
        if not chain_b64:
            return _fail("missing", "no attestation_chain")
        try:
            certs = [x509.load_der_x509_certificate(base64.b64decode(c, validate=True)) for c in chain_b64]
        except (binascii.Error, ValueError):
            return _fail("bad_chain", "attestation_chain is not base64 DER certificates")
        if len(certs) < 2:
            return _fail("bad_chain", "attestation_chain needs the leaf and its issuers")

        # Signatures, leaf up.
        for cert, issuer in zip(certs, certs[1:], strict=False):
            try:
                cert.verify_directly_issued_by(issuer)
            except (ValueError, TypeError, InvalidSignature):
                return _fail("bad_chain", "a certificate isn't signed by the next one")
        top = certs[-1]
        if spki(top) in self.roots:
            root = "google"
        else:
            root = "untrusted"
            try:
                top.verify_directly_issued_by(top)
            except (ValueError, TypeError, InvalidSignature):
                return _fail("bad_chain", "the chain doesn't end in a self-signed root")
        now = self.now()
        for cert in certs[1:]:
            if not cert.not_valid_before_utc <= now <= cert.not_valid_after_utc:
                return _fail("expired", f"certificate {cert.subject.rfc4514_string()} is outside its validity")

        revoked = self.status.entries()
        listed = self.status.describe()
        for cert in certs:
            entry = revoked.get(format(cert.serial_number, "x"))
            if entry is not None and entry.get("status") in ("REVOKED", "SUSPENDED"):
                return _fail("revoked", f"certificate {format(cert.serial_number, 'x')} is {entry.get('status')}"
                             f" ({entry.get('reason', 'no reason')})", status_list=listed)

        exts = []
        for cert in certs:
            try:
                exts.append(cert.extensions.get_extension_for_oid(KEY_DESCRIPTION_OID).value.value)
            except x509.ExtensionNotFound:
                exts.append(None)
        if exts[0] is None:
            return _fail("bad_chain", "the leaf has no attestation extension")
        if any(e is not None for e in exts[1:]):
            return _fail("bad_chain", "an issuing certificate carries an attestation extension")
        try:
            kd = parse_key_description(exts[0])
        except DerError as e:
            return _fail("bad_chain", f"attestation extension doesn't parse: {e}")

        facts = dict(security_level=kd.security_level, root=root, attestation_version=kd.attestation_version,
                     keymint_version=kd.keymint_version, os_version=kd.os_version, os_patch_level=kd.os_patch_level,
                     verified_boot_state=kd.root_of_trust.verified_boot_state if kd.root_of_trust else None,
                     device_locked=kd.root_of_trust.device_locked if kd.root_of_trust else None,
                     packages=[p for p, _ in kd.app_id.packages] if kd.app_id else [], status_list=listed)

        if (why := self.challenges.check(kd.challenge)) is not None:
            return _fail("challenge", why, **facts)
        if spki(certs[0]) != registered_spki:
            return _fail("key_mismatch", "the attested key isn't public_key_spki", **facts)
        if kd.origin != ORIGIN_GENERATED:
            return _fail("not_generated", "the key wasn't generated in the Keystore", **facts)
        if kd.app_id is None or not self._app_ok(kd.app_id):
            signers = list(kd.app_id.digests) if kd.app_id else []
            return _fail("wrong_app", f"attested app {facts['packages'] or 'none'} signed by {signers or 'nobody'} "
                         "isn't a configured package:digest (FV_ATTESTATION_APPS)", **facts)

        dev = False
        if root != "google":
            if not self.allow_software:
                return _fail("untrusted_root", "the chain doesn't end in a Google attestation root", **facts)
            dev = True
        if kd.security_level not in ("TrustedEnvironment", "StrongBox"):
            if not self.allow_software:
                return _fail("software", f"the key isn't hardware-backed ({kd.security_level})", **facts)
            dev = True
        rot = kd.root_of_trust
        if rot is None or rot.verified_boot_state != "Verified" or not rot.device_locked:
            if not self.allow_software:
                state = f"{rot.verified_boot_state}, locked={rot.device_locked}" if rot else "no root of trust"
                return _fail("boot_state", f"the bootloader isn't locked with a verified boot ({state})", **facts)
            dev = True
        return Verdict(True, "ok", "", dev_flag=dev, **facts)

    def _app_ok(self, app: AppId) -> bool:
        digests = set(app.digests)
        return any(self.apps.get(pkg, set()) & digests for pkg, _ in app.packages)
