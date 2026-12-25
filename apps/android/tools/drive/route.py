"""A car on a route, as 1 Hz GPS samples (position, speed, heading), for the drive test.

A leg is a list of [Segment]s: drive from the current point to [Segment.to] at up to [Segment.cruise_mps],
arriving at [Segment.end_mps] (0 for a stop sign or a parked car, a turning speed for a corner), then wait
[Segment.dwell_s] seconds stopped. The car accelerates at [ACCEL] and brakes at [DECEL], so it slows down
ahead of a stop the way a driver does: the speed allowed at any point is sqrt(end² + 2·DECEL·remaining).

Coordinates are (lon, lat), as GeoJSON has them. Distances use an equirectangular projection around the
route, which is accurate to well under a metre over the few kilometres a leg covers.
"""

from __future__ import annotations

import math
from dataclasses import dataclass

EARTH_M = 6_371_008.8
MPH = 0.44704           # m/s
KNOT = 1852 / 3600      # m/s
ACCEL = 2.0             # m/s², a gentle start
DECEL = 2.5             # m/s², ordinary braking

LonLat = tuple[float, float]


@dataclass(frozen=True)
class Segment:
    to: LonLat
    cruise_mps: float
    end_mps: float = 0.0
    dwell_s: int = 0


@dataclass(frozen=True)
class Sample:
    lon: float
    lat: float
    speed_mps: float
    bearing_deg: float

    @property
    def knots(self) -> float:
        return self.speed_mps / KNOT


def distance_m(a: LonLat, b: LonLat) -> float:
    """Equirectangular distance; fine below a few tens of kilometres."""
    lat0 = math.radians((a[1] + b[1]) / 2)
    dx = math.radians(b[0] - a[0]) * math.cos(lat0) * EARTH_M
    dy = math.radians(b[1] - a[1]) * EARTH_M
    return math.hypot(dx, dy)


def bearing_deg(a: LonLat, b: LonLat) -> float:
    """Initial bearing from a to b, degrees clockwise from north."""
    lat0 = math.radians((a[1] + b[1]) / 2)
    dx = math.radians(b[0] - a[0]) * math.cos(lat0)
    dy = math.radians(b[1] - a[1])
    return math.degrees(math.atan2(dx, dy)) % 360


def toward(a: LonLat, b: LonLat, metres: float) -> LonLat:
    """The point [metres] from a along the straight line to b (b itself if that is past it)."""
    d = distance_m(a, b)
    if d == 0 or metres >= d:
        return b
    f = metres / d
    return (a[0] + (b[0] - a[0]) * f, a[1] + (b[1] - a[1]) * f)


def drive(start: LonLat, legs: list[Segment], start_mps: float = 0.0) -> list[Sample]:
    """One sample a second from [start] through every segment, ending stopped or at the last end speed.
    The first sample is the start itself."""
    pos, v = start, start_mps
    heading = bearing_deg(start, legs[0].to) if legs else 0.0
    out = [Sample(pos[0], pos[1], v, heading)]
    for seg in legs:
        heading = bearing_deg(pos, seg.to) if distance_m(pos, seg.to) > 0.01 else heading
        guard = 0
        while distance_m(pos, seg.to) > 0.05:
            remaining = distance_m(pos, seg.to)
            # The fastest speed at the end of this second from which the car can still brake to end_mps by the
            # end of the segment, having moved (v + v_next) / 2 this second:
            #   v_next² ≤ end² + 2·DECEL·(remaining − (v + v_next)/2)
            c = seg.end_mps ** 2 + 2 * DECEL * remaining - DECEL * v
            brake_limit = (-DECEL + math.sqrt(DECEL ** 2 + 4 * c)) / 2 if c > 0 else 0.0
            v_next = max(min(seg.cruise_mps, v + ACCEL, brake_limit), v - DECEL, 0.0)
            step = (v + v_next) / 2
            if step >= remaining or (v_next <= seg.end_mps + 0.5 and remaining <= max(step, 1.0) + 0.5):
                pos, v = seg.to, seg.end_mps   # arrived (the last metre of a stop is rolled into this second)
            elif step < 0.5:
                pos, v = toward(pos, seg.to, min(1.0, remaining)), max(v_next, 1.0)  # creep the last metres
            else:
                pos, v = toward(pos, seg.to, step), v_next
            out.append(Sample(pos[0], pos[1], v, heading))
            guard += 1
            if guard > 3600:
                raise ValueError(f"segment to {seg.to} did not finish within an hour")
        v = seg.end_mps
        if out[-1].speed_mps != v:
            out[-1] = Sample(pos[0], pos[1], v, heading)
        for _ in range(seg.dwell_s):
            out.append(Sample(pos[0], pos[1], 0.0, heading))
        if seg.dwell_s:
            v = 0.0
    return out


def length_m(samples: list[Sample]) -> float:
    return sum(distance_m((a.lon, a.lat), (b.lon, b.lat)) for a, b in zip(samples, samples[1:]))


# ---- the drive test's route ---------------------------------------------------------------------------------
#
# A crew truck in Columbus, Ohio (the stub fixture `hazard-urgent` pins its wire down at Elm Street,
# (-83.01734, 39.98861)): out of the yard, east to a stop sign, north, east along the street with the wire
# down, slowing as the worker sees it and parking there; later on, east and north away from it.

DEPOT: LonLat = (-83.0300, 39.9800)
STOP_SIGN: LonLat = (-83.0230, 39.9800)
CORNER: LonLat = (-83.0230, 39.98861)
SITE: LonLat = (-83.01734, 39.98861)          # the fixture's pin
SLOW_FROM: LonLat = toward(SITE, CORNER, 260.0)  # where the worker starts slowing for what they see
AWAY_CORNER: LonLat = (-83.0050, 39.98861)
AWAY_END: LonLat = (-83.0050, 39.9950)
ROADBLOCK: LonLat = (-83.0110, 39.98861)      # what dispatch reports, ahead on the way out

LEGS: dict[str, tuple[LonLat, list[Segment]]] = {
    # Out of the yard at 45 mph to the stop sign, a full stop, then north at 40 mph, slowing to turn.
    "depart": (DEPOT, [
        Segment(STOP_SIGN, 45 * MPH, 0.0, dwell_s=6),
        Segment(CORNER, 40 * MPH, 12 * MPH),
    ]),
    # East at 25 mph, then a crawl at 10 mph past the downed wire, and parked on it.
    "approach": (CORNER, [
        Segment(SLOW_FROM, 25 * MPH, 10 * MPH),
        Segment(SITE, 10 * MPH, 0.0),
    ]),
    # Away at 35 mph, through the roadblock's street, a turn north, and a stop.
    "away": (SITE, [
        Segment(AWAY_CORNER, 35 * MPH, 12 * MPH),
        Segment(AWAY_END, 35 * MPH, 0.0, dwell_s=3),
    ]),
}


def leg(name: str) -> list[Sample]:
    start, segments = LEGS[name]
    return drive(start, segments)


def spans(step_m: float = 150.0) -> list[tuple[str, list[LonLat]]]:
    """The utility's spans along the route (one every [step_m] along each street the truck drives), plus
    two on a parallel street it never drives, which coverage must not count."""
    streets = {"main": (DEPOT, STOP_SIGN), "north": (STOP_SIGN, CORNER), "elm": (CORNER, SITE),
               "elm_east": (SITE, AWAY_CORNER), "away_north": (AWAY_CORNER, AWAY_END)}
    out: list[tuple[str, list[LonLat]]] = []
    for name, (a, b) in streets.items():
        n = max(1, round(distance_m(a, b) / step_m))
        pts = [toward(a, b, distance_m(a, b) * i / n) for i in range(n + 1)]
        out += [(f"{name}-{i + 1:02d}", [p, q]) for i, (p, q) in enumerate(zip(pts, pts[1:]))]
    # 600 m south of Main Street: never driven.
    off = [(DEPOT[0] + 0.002, DEPOT[1] - 0.0054), (DEPOT[0] + 0.004, DEPOT[1] - 0.0054),
           (DEPOT[0] + 0.006, DEPOT[1] - 0.0054)]
    out += [("undriven-01", off[:2]), ("undriven-02", off[1:])]
    return out


def zone(margin: float = 0.004) -> list[LonLat]:
    """The patrol zone: the route's bounding box with a margin, closed (a GeoJSON ring)."""
    pts = [DEPOT, STOP_SIGN, CORNER, SITE, AWAY_CORNER, AWAY_END]
    w, e = min(p[0] for p in pts) - margin, max(p[0] for p in pts) + margin
    s, n = min(p[1] for p in pts) - margin - 0.004, max(p[1] for p in pts) + margin
    return [(w, s), (e, s), (e, n), (w, n), (w, s)]
