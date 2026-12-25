"""Drive times on the appliance's own road graph (Rscribe T7.18).

The `routing` service is OSRM (`osrm-routed`, MLD) serving a road graph the admin built from an OpenStreetMap
extract with `birdseye routing import territory.osm.pbf`. It sits on an internal Compose network: it never
reaches out, and nothing here ever calls the public OSRM demo server.

`Router.to_one` answers "how far, by road, is each of these scouters from this fault": one OSRM `table` call
(sources = the scouters, destination = the fault). When routing is down, has no data yet, or a point is off
the graph, the answer falls back to the straight-line distance × 1.4 at `fallback_kmh` and is marked
`approximate`, so a recommendation still comes back and says it is a guess.

Two things OSRM does silently that this module guards against:
  * a point outside the extract snaps to the nearest road, however far: a Denver point on a Delaware graph
    snapped 2,500 km away (measured 2026-12-23). A snap further than `max_snap_m` is treated as off the graph.
  * an unreachable pair comes back as `null`.

After a failed call the router skips OSRM for `cooldown_s`, so a routing outage costs one timeout, not one per
request.
"""

from __future__ import annotations

import json
import logging
import math
import threading
import time
import urllib.error
import urllib.request
from collections.abc import Callable, Sequence
from dataclasses import dataclass

log = logging.getLogger(__name__)

#: (lon, lat), WGS 84: OSRM's order.
Point = tuple[float, float]

#: Roads are longer than the straight line between two points; 1.4 is the plan's (T7.18) detour factor.
DETOUR = 1.4
#: OSRM's `--max-table-size` in Compose; sources + 1 destination must fit.
MAX_TABLE = 1000
EARTH_M = 6_371_008.8


@dataclass(frozen=True)
class Leg:
    seconds: float
    meters: float
    #: True: a straight-line estimate (routing down, no data, or off the road graph), not a road route.
    approximate: bool


def straight_m(a: Point, b: Point) -> float:
    """Great-circle distance in metres (haversine)."""
    lon1, lat1, lon2, lat2 = map(math.radians, (*a, *b))
    h = math.sin((lat2 - lat1) / 2) ** 2 + math.cos(lat1) * math.cos(lat2) * math.sin((lon2 - lon1) / 2) ** 2
    return 2 * EARTH_M * math.asin(min(1.0, math.sqrt(h)))


def _check(p: Point) -> Point:
    lon, lat = float(p[0]), float(p[1])
    if not (math.isfinite(lon) and math.isfinite(lat) and -180 <= lon <= 180 and -90 <= lat <= 90):
        raise ValueError(f"not a lon/lat point: {p!r}")
    return lon, lat


class Router:
    def __init__(self, url: str | None, *, timeout_s: float = 3.0, max_snap_m: float = 1000.0,
                 fallback_kmh: float = 40.0, cooldown_s: float = 30.0,
                 opener: Callable[..., object] = urllib.request.urlopen, clock: Callable[[], float] = time.monotonic):
        self.url = url.rstrip("/") if url else None
        self.timeout_s, self.max_snap_m, self.cooldown_s = timeout_s, max_snap_m, cooldown_s
        self.fallback_mps = fallback_kmh / 3.6
        self._open, self._clock = opener, clock
        self._down_until = 0.0
        self._lock = threading.Lock()

    def estimate(self, a: Point, b: Point) -> Leg:
        m = straight_m(a, b) * DETOUR
        return Leg(seconds=m / self.fallback_mps, meters=m, approximate=True)

    @property
    def available(self) -> bool:
        """Configured and not cooling down after a failure."""
        return self.url is not None and self._clock() >= self._down_until

    def to_one(self, origins: Sequence[Point], dest: Point) -> list[Leg]:
        """A leg from each origin to `dest`, in order. Never raises for routing trouble: it estimates."""
        origins = [_check(o) for o in origins]
        dest = _check(dest)
        out = [self.estimate(o, dest) for o in origins]
        if not origins or not self.available:
            return out
        step = MAX_TABLE - 1
        for start in range(0, len(origins), step):
            chunk = origins[start:start + step]
            legs = self._table(chunk, dest)
            if legs is None:
                break   # down: the rest stay estimates
            for i, leg in enumerate(legs):
                if leg is not None:
                    out[start + i] = leg
        return out

    def _table(self, origins: list[Point], dest: Point) -> list[Leg | None] | None:
        coords = ";".join(f"{lon:.6f},{lat:.6f}" for lon, lat in [*origins, dest])
        n = len(origins)
        url = (f"{self.url}/table/v1/driving/{coords}?sources={';'.join(map(str, range(n)))}"
               f"&destinations={n}&annotations=duration,distance")
        try:
            with self._open(urllib.request.Request(url, headers={"User-Agent": "rscribe"}),  # noqa: S310
                            timeout=self.timeout_s) as r:
                body = json.loads(r.read())
            if body.get("code") != "Ok":
                raise ValueError(f"OSRM said {body.get('code')}: {body.get('message')}")
            durations, distances = body["durations"], body["distances"]
            sources, dests = body["sources"], body["destinations"]
        except (OSError, urllib.error.URLError, ValueError, KeyError, TypeError) as e:
            with self._lock:
                self._down_until = self._clock() + self.cooldown_s
            log.warning("routing unavailable, estimating for %ss: %s", self.cooldown_s, e)
            return None
        if (dests[0].get("distance") or 0) > self.max_snap_m:
            return [None] * n   # the fault is off the graph: every leg is an estimate
        legs: list[Leg | None] = []
        for i in range(n):
            s, d = durations[i][0], distances[i][0]
            if s is None or d is None or (sources[i].get("distance") or 0) > self.max_snap_m:
                legs.append(None)
            else:
                legs.append(Leg(seconds=float(s), meters=float(d), approximate=False))
        return legs


def from_settings(settings) -> Router:
    return Router(settings.routing_url, timeout_s=settings.routing_timeout_s,
                  max_snap_m=settings.routing_max_snap_m, fallback_kmh=settings.routing_fallback_kmh)
