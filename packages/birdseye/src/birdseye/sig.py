"""Release signatures (plan 6.2), in cosign's `sign-blob` format so either tool can check them.

A signature is the base64 of an ASN.1 DER ECDSA P-256 signature over SHA-256 of the file's bytes, exactly
what `cosign sign-blob --key` writes; `cosign verify-blob --key release.pub --signature F.sig
--insecure-ignore-tlog=true F` accepts it. The appliance checks it here, with no transparency log: Rekor is
an outside service, so the trust root is only the release keys installed with the appliance
(`/etc/birdseye/keys/release/*.pub`, PEM). Several keys may be trusted at once, for rotation.
"""

from __future__ import annotations

import base64
import binascii
import hashlib
from pathlib import Path

from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec


class BadSignature(Exception):
    """No trusted key made this signature."""


def keygen(private_out: str | Path, public_out: str | Path) -> str:
    """A new P-256 release key pair (PKCS#8 and SubjectPublicKeyInfo PEM); returns the key id."""
    key = ec.generate_private_key(ec.SECP256R1())
    out = Path(private_out)
    out.touch(mode=0o600, exist_ok=False)
    out.write_bytes(key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                                      serialization.NoEncryption()))
    pub = key.public_key().public_bytes(serialization.Encoding.PEM, serialization.PublicFormat.SubjectPublicKeyInfo)
    Path(public_out).write_bytes(pub)
    return key_id(pub)


def key_id(public_pem: bytes) -> str:
    """SHA-256 of the DER public key, hex: how a key is named in manifests and messages."""
    pub = serialization.load_pem_public_key(public_pem)
    der = pub.public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
    return hashlib.sha256(der).hexdigest()


def sign_blob(private_pem: str | Path, data: bytes) -> str:
    key = serialization.load_pem_private_key(Path(private_pem).read_bytes(), None)
    if not isinstance(key, ec.EllipticCurvePrivateKey) or key.curve.name != "secp256r1":
        raise ValueError("a release key is ECDSA P-256")
    return base64.b64encode(key.sign(data, ec.ECDSA(hashes.SHA256()))).decode()


def load_trusted(keys: list[str | Path] | str | Path) -> dict[str, ec.EllipticCurvePublicKey]:
    """{key id: key} from PEM files, or every *.pub in a directory."""
    if isinstance(keys, (str, Path)) and Path(keys).is_dir():
        keys = sorted(Path(keys).glob("*.pub"))
    elif isinstance(keys, (str, Path)):
        keys = [keys]
    out = {}
    for k in keys:
        pem = Path(k).read_bytes()
        pub = serialization.load_pem_public_key(pem)
        if not isinstance(pub, ec.EllipticCurvePublicKey) or pub.curve.name != "secp256r1":
            raise ValueError(f"{k}: a release key is ECDSA P-256")
        out[key_id(pem)] = pub
    return out


def verify_blob(trusted: dict[str, ec.EllipticCurvePublicKey], data: bytes, signature_b64: str) -> str:
    """The id of the trusted key that signed `data`, or BadSignature."""
    if not trusted:
        raise BadSignature("no release keys are installed (/etc/birdseye/keys/release)")
    try:
        sig = base64.b64decode(signature_b64.strip(), validate=True)
    except (binascii.Error, ValueError) as e:
        raise BadSignature("the signature is not base64") from e
    for kid, pub in trusted.items():
        try:
            pub.verify(sig, data, ec.ECDSA(hashes.SHA256()))
            return kid
        except InvalidSignature:
            continue
    raise BadSignature("no trusted release key made this signature")


def _file_digest(path: str | Path) -> bytes:
    h = hashlib.sha256()
    with Path(path).open("rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            h.update(block)
    return h.digest()


def sign_file(private_pem: str | Path, path: str | Path) -> str:
    """sign_blob for a file of any size (an image tar is gigabytes): the same signature, hashed as a stream."""
    from cryptography.hazmat.primitives.asymmetric import utils

    key = serialization.load_pem_private_key(Path(private_pem).read_bytes(), None)
    if not isinstance(key, ec.EllipticCurvePrivateKey) or key.curve.name != "secp256r1":
        raise ValueError("a release key is ECDSA P-256")
    return base64.b64encode(key.sign(_file_digest(path), ec.ECDSA(utils.Prehashed(hashes.SHA256())))).decode()


def verify_file(trusted: dict[str, ec.EllipticCurvePublicKey], path: str | Path, signature_b64: str) -> str:
    from cryptography.hazmat.primitives.asymmetric import utils

    if not trusted:
        raise BadSignature("no release keys are installed (/etc/birdseye/keys/release)")
    try:
        sig = base64.b64decode(signature_b64.strip(), validate=True)
    except (binascii.Error, ValueError) as e:
        raise BadSignature("the signature is not base64") from e
    digest = _file_digest(path)
    for kid, pub in trusted.items():
        try:
            pub.verify(sig, digest, ec.ECDSA(utils.Prehashed(hashes.SHA256())))
            return kid
        except InvalidSignature:
            continue
    raise BadSignature("no trusted release key made this signature")
