"""Fleet health (plan 4.8): each enrolled phone's last upload, queue, battery and app version.

`GET /fleet` lists the org's devices that aren't revoked. Everything comes from what the phones already
send; nothing asks a phone for more:

* `last_upload_at`: the newest audio chunk, event part or trail batch the server received from it;
* `sessions_receiving`: sessions the server has opened for it and not yet received in full;
* `reported_queue`: the upload-queue counts from its user's newest "Report a problem" ticket, with the
  time it was sent, because that is the only place the phone reports its own queue;
* `battery`: the newest battery event in its sessions, with the phone's time for it;
* `app_version`, `os_sdk` and `model` from enrolment.

A phone is `stale` when nothing has arrived from it for `stale_after_min` minutes (default 60).
"""

from __future__ import annotations

from collections import Counter
from datetime import datetime, timedelta
from typing import Annotated, Any

from fastapi import APIRouter, Depends, Query, Request

from .access import permit
from .db import Principal

router = APIRouter(tags=["triage"])

LOW_BATTERY_PCT = 20


def _iso(v: datetime | None) -> str | None:
    return v.isoformat() if v else None


@router.get("/fleet", operation_id="getFleetHealth")
async def fleet(request: Request, p: Principal = Depends(permit("kpi.read")),
                stale_after_min: Annotated[int, Query(ge=1, le=7 * 24 * 60)] = 60) -> dict[str, Any]:
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        now = (await (await conn.execute("SELECT now() AS t")).fetchone())["t"]
        rows = await (await conn.execute(
            """SELECT d.id, d.user_id, u.display_name, d.model, d.app_version, d.os_sdk, d.enrolled_at,
                      greatest((SELECT max(c.received_at) FROM app.audio_chunk c JOIN app.session s
                                  ON s.id = c.session_id WHERE s.device_id = d.id),
                               (SELECT max(e.received_at) FROM app.session_events_part e JOIN app.session s
                                  ON s.id = e.session_id WHERE s.device_id = d.id),
                               (SELECT max(t.received_at) FROM app.trail_batch t WHERE t.device_id = d.id))
                        AS last_upload_at,
                      (SELECT count(*) FROM app.session s WHERE s.device_id = d.id AND s.state = 'receiving')
                        AS sessions_receiving,
                      b.payload AS battery, b.utc AS battery_at,
                      q.queue, q.created_at AS queue_at
               FROM app.device d JOIN app.app_user u ON u.id = d.user_id
               LEFT JOIN LATERAL (SELECT e.payload, e.utc FROM app.context_event e JOIN app.session s
                                    ON s.id = e.session_id
                                  WHERE s.device_id = d.id AND e.kind = 'battery'
                                  ORDER BY e.utc DESC NULLS LAST, s.created_at DESC, e.t_mono_ns DESC LIMIT 1) b
                 ON true
               LEFT JOIN LATERAL (SELECT t.queue, t.created_at FROM app.support_ticket t
                                  WHERE t.user_id = d.user_id ORDER BY t.created_at DESC LIMIT 1) q ON true
               WHERE d.revoked_at IS NULL
               ORDER BY u.display_name, d.enrolled_at""")).fetchall()
    cutoff = now - timedelta(minutes=stale_after_min)
    devices = []
    for r in rows:
        batt = r["battery"] or {}
        last = r["last_upload_at"]
        devices.append({
            "device_id": str(r["id"]), "user_id": str(r["user_id"]), "display_name": r["display_name"],
            "model": r["model"], "app_version": r["app_version"], "os_sdk": r["os_sdk"],
            "enrolled_at": _iso(r["enrolled_at"]), "last_upload_at": _iso(last),
            "stale": last is None or last < cutoff,
            "sessions_receiving": r["sessions_receiving"],
            "reported_queue": None if r["queue"] is None else {**r["queue"], "reported_at": _iso(r["queue_at"])},
            "battery": None if "pct" not in batt else {
                "pct": batt["pct"], "charging": bool(batt.get("charging")), "at": _iso(r["battery_at"])},
        })
    versions = Counter(d["app_version"] or "unknown" for d in devices)
    return {
        "as_of": _iso(now),
        "stale_after_min": stale_after_min,
        "summary": {
            "devices": len(devices),
            "stale": sum(1 for d in devices if d["stale"]),
            "low_battery": sum(1 for d in devices if d["battery"] and d["battery"]["pct"] < LOW_BATTERY_PCT
                               and not d["battery"]["charging"]),
            "sessions_receiving": sum(d["sessions_receiving"] for d in devices),
            "app_versions": [{"app_version": v, "devices": n} for v, n in sorted(versions.items())],
        },
        "devices": devices,
    }
