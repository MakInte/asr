"""Who is near a point (plan 3.1, 3.2): devices whose latest trail fix is recent and within a radius.

Only the server computes this; nobody is told where anyone else is (nearby crews, X6, is a separate,
off-by-default feature, plan 3.8). A device is "near" when its newest trail point with a GPS time
(`t_utc`) is at most `FRESH` old and within the radius. Revoked devices are never told anything.
"""

from __future__ import annotations

from datetime import timedelta
from typing import Any

from . import config

FRESH = timedelta(hours=2)
MILE_M = 1609.344

NEARBY_SQL = """
WITH latest AS (
  SELECT DISTINCT ON (t.device_id) t.device_id, d.user_id, t.geom
  FROM app.device_trail t JOIN app.device d ON d.org_id = t.org_id AND d.id = t.device_id
  WHERE t.org_id = %(org)s AND d.revoked_at IS NULL AND t.t_utc > now() - %(fresh)s
  ORDER BY t.device_id, t.t_utc DESC
)
SELECT device_id, user_id, ST_Distance(geom, ST_SetSRID(ST_MakePoint(%(lon)s, %(lat)s), 4326)::geography) AS distance_m
FROM latest
WHERE ST_DWithin(geom, ST_SetSRID(ST_MakePoint(%(lon)s, %(lat)s), 4326)::geography, %(radius)s)
ORDER BY distance_m"""


async def tenant_setting(conn, org_id, key: str) -> Any:
    """An org-wide setting: the platform default under the tenant layer (config.py, plan 0.6)."""
    return config.merge(await config.layers_for(conn, org_id)).settings[key]


async def devices_near(conn, org_id, lon: float, lat: float, radius_m: float) -> list[dict[str, Any]]:
    return await (await conn.execute(NEARBY_SQL, {"org": org_id, "lon": lon, "lat": lat, "radius": radius_m,
                                                  "fresh": FRESH})).fetchall()


async def alert_radius_m(conn, org_id) -> float:
    return float(await tenant_setting(conn, org_id, "alert_radius_mi")) * MILE_M
