"""`birdseye attestation import FILE` and the attestation-status preflight check (Rscribe T8.12).

Enrolment checks each phone's key attestation against Google's revocation list (the api's
`ImportedRevocationList`). The appliance makes no outbound connections, so the list comes in as a file:
download https://android.googleapis.com/attestation/status on a machine that may reach the internet (it needs
no account), or take it from the utility's own mirror, and import it here. The api reads the new list at
its next enrolment, with no restart.

    /etc/birdseye/attestation-status.json            the list, as Google serves it ({"entries": {serial: …}})
    /etc/birdseye/attestation-status.json.meta.json  sha256, entry count, when it was listed and imported

Staleness: the list's age is when it was downloaded (`--date`, else the file's modification time, which
`curl -R` keeps), not when it was imported. Past STALE_DAYS preflight warns. The api keeps using an old
list, since revocations are rarely withdrawn and an old list misses only the newest ones. Each enrolment
verdict records the list's age and marks it stale.
"""

from __future__ import annotations

import hashlib
import json
import os
from datetime import UTC, date, datetime
from pathlib import Path

from .host import Layout, OpError

SOURCE = "https://android.googleapis.com/attestation/status"
#: Older than this, preflight warns: import a fresh copy (monthly is plenty; Google lists leaks as they happen).
STALE_DAYS = 30
MAX_BYTES = 32 * 1024 * 1024
#: Google's statuses; anything else is refused, since the api only acts on these two.
STATUSES = {"REVOKED", "SUSPENDED"}


def status_path(layout: Layout) -> Path:
    return layout.etc / "attestation-status.json"


def meta_path(layout: Layout) -> Path:
    return layout.etc / "attestation-status.json.meta.json"


def parse(raw: bytes) -> dict[str, dict]:
    """The list's entries, or OpError saying what is wrong with the file."""
    if len(raw) > MAX_BYTES:
        raise OpError(f"the file is over {MAX_BYTES // 2**20} MB: not Google's status list")
    try:
        data = json.loads(raw)
    except ValueError as e:
        raise OpError(f"the file isn't JSON ({e}): download {SOURCE} again") from e
    entries = data.get("entries") if isinstance(data, dict) else None
    if not isinstance(entries, dict):
        raise OpError("the file has no \"entries\" object: is it Google's attestation status list?")
    if not entries:
        raise OpError("the list has no entries: Google's list is never empty, so this is the wrong file")
    for serial, e in entries.items():
        try:
            int(serial, 16)
        except ValueError:
            raise OpError(f"entry {serial!r} isn't a hexadecimal certificate serial") from None
        if not isinstance(e, dict) or e.get("status") not in STATUSES:
            raise OpError(f"entry {serial}: status must be one of {sorted(STATUSES)}")
    return entries


def import_status(layout: Layout, file: Path, *, listed: date | None = None, now: datetime | None = None,
                  say=print) -> dict:
    """Checks the file and installs it, with its meta, atomically. Returns the meta."""
    now = now or datetime.now(UTC)
    raw = file.read_bytes()
    entries = parse(raw)
    when = datetime.combine(listed, datetime.min.time(), UTC) if listed else \
        datetime.fromtimestamp(file.stat().st_mtime, UTC)
    if when > now:
        raise OpError(f"the list's date {when.date()} is in the future")
    old = read_meta(layout)
    if old and datetime.fromisoformat(old["listed_at"]) > when:
        raise OpError(f"the installed list is newer ({old['listed_at'][:10]}) than this one ({when.date()})")
    meta = {"sha256": hashlib.sha256(raw).hexdigest(), "entries": len(entries),
            "listed_at": when.replace(microsecond=0).isoformat(), "imported_at": now.replace(microsecond=0).isoformat(),
            "file": file.name}
    layout.etc.mkdir(parents=True, exist_ok=True)
    for path, body in ((status_path(layout), raw), (meta_path(layout), json.dumps(meta, indent=2).encode() + b"\n")):
        tmp = path.with_name(f".{path.name}.tmp")
        tmp.write_bytes(body)
        os.chmod(tmp, 0o644)       # the api reads it as its own user, through the read-only /etc/birdseye mount
        os.replace(tmp, path)
    layout.log("attestation_status", entries=len(entries), listed_at=meta["listed_at"], sha256=meta["sha256"])
    say(f"attestation status list imported: {len(entries)} entries, listed {when.date()}; "
        "the api uses it at the next enrolment")
    return meta


def read_meta(layout: Layout) -> dict | None:
    try:
        return json.loads(meta_path(layout).read_text())
    except (OSError, ValueError):
        return None


def checks(layout: Layout, *, now: datetime | None = None) -> list[tuple[str, str, str]]:
    """attestation-status: is there a list, and how old it is."""
    now = now or datetime.now(UTC)
    if not status_path(layout).is_file():
        return [("attestation-status", "warn", "no revocation list: enrolment can't refuse a phone with a leaked "
                                               f"key; download {SOURCE} and run `birdseye attestation import FILE`")]
    meta = read_meta(layout)
    listed = datetime.fromisoformat(meta["listed_at"]) if meta else \
        datetime.fromtimestamp(status_path(layout).stat().st_mtime, UTC)
    age = (now - listed).days
    count = f"{meta['entries']} entries, " if meta else ""
    if age > STALE_DAYS:
        return [("attestation-status", "warn", f"{count}listed {age} days ago: import a newer copy "
                                               f"(over {STALE_DAYS} days; enrolment still uses this one)")]
    return [("attestation-status", "ok", f"{count}listed {age} days ago")]
