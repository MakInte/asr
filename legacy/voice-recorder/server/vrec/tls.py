"""The receiver's TLS identity: a self-signed certificate that the recorder pins.

The recorder finds the Mac by an mDNS name, which anyone on the same Wi-Fi can answer. So the
receiver only speaks HTTPS, and the firmware trusts exactly this certificate (it is compiled in as
CONFIG_VREC_SERVER_CERT). A machine that answers the mDNS lookup without this certificate's private
key can't finish the TLS handshake, so it never sees the upload token or a recording.

The key and certificate are made on first use in the server's tls/ folder (mode 0700, files
0600). Deleting them makes a new identity, which every recorder then has to be given again.
"""

import base64
import hashlib
import os
import shutil
import ssl
import subprocess
from dataclasses import dataclass
from pathlib import Path

CERT_FILE = "receiver-cert.pem"
KEY_FILE = "receiver-key.pem"
VALID_DAYS = 3650
# The name in the certificate. The board connects by IP address (found with mDNS) and checks for
# this name instead (RECEIVER_NAME in the firmware's uploader.c), so hostname checking stays on.
SERVER_NAME = "vrec-receiver"


@dataclass(frozen=True)
class Identity:
    cert: Path
    key: Path
    der: bytes

    @property
    def fingerprint(self) -> str:
        """SHA-256 of the certificate, as `openssl x509 -fingerprint -sha256` prints it."""
        digest = hashlib.sha256(self.der).hexdigest().upper()
        return ":".join(digest[i:i + 2] for i in range(0, len(digest), 2))

    @property
    def firmware_line(self) -> str:
        """The line to put in the firmware's secrets.defaults so the recorder pins this certificate."""
        return f'CONFIG_VREC_SERVER_CERT="{base64.b64encode(self.der).decode()}"'

    def server_context(self) -> ssl.SSLContext:
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.minimum_version = ssl.TLSVersion.TLSv1_2
        ctx.load_cert_chain(self.cert, self.key)
        return ctx


def _generate(cert: Path, key: Path) -> None:
    openssl = shutil.which("openssl")
    if not openssl:
        raise SystemExit("Can't make the receiver's TLS certificate: `openssl` isn't installed.")
    key_tmp, cert_tmp = key.with_suffix(".tmp"), cert.with_suffix(".tmp")
    old_umask = os.umask(0o077)  # the key is never readable by anyone else, even while being written
    try:
        subprocess.run([openssl, "ecparam", "-name", "prime256v1", "-genkey", "-noout", "-out", str(key_tmp)],
                       check=True, capture_output=True)
        subprocess.run([openssl, "req", "-new", "-x509", "-sha256", "-key", str(key_tmp), "-out", str(cert_tmp),
                        "-days", str(VALID_DAYS), "-subj", f"/CN={SERVER_NAME}",
                        "-addext", f"subjectAltName=DNS:{SERVER_NAME}"],
                       check=True, capture_output=True)
    except subprocess.CalledProcessError as e:
        key_tmp.unlink(missing_ok=True)
        cert_tmp.unlink(missing_ok=True)
        raise SystemExit(f"Can't make the receiver's TLS certificate: {e.stderr.decode(errors='replace').strip()}")
    finally:
        os.umask(old_umask)
    os.replace(key_tmp, key)
    os.replace(cert_tmp, cert)


def ensure_identity(tls_dir: Path) -> Identity:
    """Load the receiver's certificate and key from tls_dir, making them on first use."""
    tls_dir.mkdir(mode=0o700, parents=True, exist_ok=True)
    os.chmod(tls_dir, 0o700)
    cert, key = tls_dir / CERT_FILE, tls_dir / KEY_FILE
    if not (cert.exists() and key.exists()):
        _generate(cert, key)
    for f in (cert, key):
        os.chmod(f, 0o600)
    der = ssl.PEM_cert_to_DER_cert(cert.read_text())
    return Identity(cert=cert, key=key, der=der)


def describe(identity: Identity) -> str:
    """What to tell the person setting up a recorder."""
    return (
        f"TLS certificate: {identity.cert}\n"
        f"SHA-256 fingerprint: {identity.fingerprint}\n"
        "The recorder only uploads to a Mac with this certificate. Put this line in the firmware's\n"
        "secrets.defaults, delete firmware/sdkconfig, then rebuild and flash:\n"
        f"{identity.firmware_line}"
    )
