"""Push to phones (plan 13 T4.2): a stub of the FCM sender.

Every push is the same content-free data message, `{"t": "sync", "v": "1"}` (10 §0.8, §7.4, SEC-22): it
only tells the phone to fetch over its authenticated channel. No ids, names, places or text ever go
through FCM, which is not end-to-end encrypted. FCM data values are strings, so `v` is `"1"`.

`high` is FCM's message priority, not content: high when the phone has something to review (08 F9:
the phone then fetches with expedited work and shows a notification after the fetch).

No real sender yet: FCM HTTP v1 needs a Firebase project and a service account. `LogPushSender` logs
that a push would go out (never the token itself); tests use `RecordingPushSender`.
"""

from __future__ import annotations

import hashlib
import logging
from dataclasses import dataclass, field
from typing import Protocol

log = logging.getLogger(__name__)

SYNC_MESSAGE: dict[str, str] = {"t": "sync", "v": "1"}


class PushSender(Protocol):
    async def send(self, token: str, data: dict[str, str], *, high: bool) -> None: ...


def token_ref(token: str) -> str:
    """A short, non-reversible handle for logs: the token is an identifier (10 §7.4)."""
    return hashlib.sha256(token.encode()).hexdigest()[:12]


class LogPushSender:
    async def send(self, token: str, data: dict[str, str], *, high: bool) -> None:
        log.info("push %s to token %s (priority %s)", data.get("t"), token_ref(token), "high" if high else "normal")


class NoPushSender:
    async def send(self, token: str, data: dict[str, str], *, high: bool) -> None:
        return None


@dataclass
class RecordingPushSender:
    sent: list[tuple[str, dict[str, str], bool]] = field(default_factory=list)

    async def send(self, token: str, data: dict[str, str], *, high: bool) -> None:
        self.sent.append((token, dict(data), high))


def make_sender(kind: str) -> PushSender:
    return {"log": LogPushSender, "none": NoPushSender}[kind]()


async def session_device_token(conn, sid: str) -> str | None:
    """The FCM token of the device that recorded `sid`, if it registered one."""
    row = await (await conn.execute(
        """SELECT d.push_token FROM app.session s
           JOIN app.device d ON d.org_id = s.org_id AND d.id = s.device_id
           WHERE s.id = %s""", (sid,))).fetchone()
    return row["push_token"] if row else None


async def sync(sender: PushSender, token: str | None, *, high: bool) -> None:
    """Send the sync message to `token`. A failure is logged and never fails the request: the phone's poll
    schedule and sweep fetch the result anyway (08 §6.6)."""
    if not token:
        return
    try:
        await sender.send(token, SYNC_MESSAGE, high=high)
    except Exception:  # noqa: BLE001 - a push is best effort
        log.exception("push to token %s failed", token_ref(token))
