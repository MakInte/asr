"""Location clouds (Rscribe plan T7.29): where a report is, as 68% and 95% regions shaped by the scouter's trail
and by what they said about distance ("two spans behind me").

The geo engine of research 05 (§3.3–3.6), cut down to what the phone's trail and a spoken distance can say:

* **The anchor** is the fix `latest_fix` has always used: the newest one of the same boot from 10 minutes
  before the scouter started speaking to a minute after. Android's `accuracy_m` is the radius holding 68% of
  the probability, so the fix's σ is `accuracy / K68` (a circular normal: P(r ≤ kσ) = 1 − exp(−k²/2)).
* **Moving** (speed ≥ 1 m/s with a heading, from the fix or from the trail's last minute): what they speak
  about may be something they just passed or are coming to, so the region is stretched along the way they are
  heading, by `speed × 8 s` (σ, at most 250 m). Behind the anchor it follows the trail itself, so on a winding
  road it bends with the road; ahead of it, it goes straight along the heading.
* **A spoken distance** to the scouter (`location_phrases`: "two spans behind me", "about 200 feet back", "half
  a mile up the road") moves the region that far along the trail (behind) or the heading (ahead). The
  distance is log-normal around what was said (σ_ln 0.10 for a precise number, 0.25 a round one, 0.15 spans or
  poles at 45 m each, 0.35 blocks at 100 m, 0.45 "a few"/"a couple"; +0.10 when hedged with "about" and the
  like); 15 m to either side on foot, 30 m in a vehicle. With no heading (standing still) or no direction ("100
  feet from me") the region is a ring around the scouter (the distance in any direction, plus the fix's and the
  15/30 m spread: a Rice density mixed over the distance), and the explanation says why.
* A phrase measured from something else ("200 feet past the substation") isn't used: placing landmarks is a
  geocoder's job, not this one's.

The regions are highest-density regions, computed exactly for that model: along the trail (s) and across it
(t) the density is `p(s) · N(t; σ_t)`, so for a threshold c the region at each s spans |t| ≤ w(s) in closed
form, and c is found by bisection so that the region holds 68% or 95%. The (s, t) outline is then laid onto the
trail. A small region is a **pin** (the 95% region no larger than a 25 m fix gives: the old rule), otherwise a
**cloud**; a scouter with no fix stays **unresolved**.

Distances use a local flat projection around the anchor (111.32 km a degree, cos(latitude) east-west): within
the tens of kilometres a spoken distance reaches it is off by less than the people saying them.
"""

from __future__ import annotations

import math
import re
from dataclasses import dataclass
from typing import Any

import numpy as np

from .pipeline.numbers import numbers

K68 = math.sqrt(-2 * math.log(1 - 0.68))   # 1.5096: a circular normal's 68% radius, in σ
K95 = math.sqrt(-2 * math.log(1 - 0.95))   # 2.4477
PIN_MAX_ACCURACY_M = 25.0                  # a fix this good or better is a pin (04 §3.3 rule 3)
PIN_MAX_R95_M = PIN_MAX_ACCURACY_M * K95 / K68
FIX_MAX_AGE_NS = 10 * 60 * 10**9           # the anchor: a fix from the last 10 minutes of the same boot
AFTER_START_NS = 60 * 10**9                # ... or the minute after the start
TRAIL_BACK_NS = 30 * 60 * 10**9            # how far back the trail is read for "behind me"
NO_FIX_ACCURACY_M = 100.0                  # a fix without an accuracy
PATH_MAX_ACCURACY_M = 50.0                 # trail points worse than this don't shape the path
MOVING_MPS = 1.0
SPEAK_LAG_S = 8.0                          # σ of where along the way the thing spoken about is, in seconds of travel
MOTION_MAX_M = 250.0
VEHICLE_MPS = 5.0
LATERAL_M = {"foot": 15.0, "vehicle": 30.0}
M_PER_DEG = 111_320.0
SIDE_POINTS = 48                           # outline points along each side of a region

UNITS = {  # metres, σ_ln of the unit itself (None: the number's own roundness decides)
    "span": (45.0, 0.15), "pole": (45.0, 0.15),
    "foot": (0.3048, None), "yard": (0.9144, None), "meter": (1.0, None),
    "kilometer": (1000.0, None), "mile": (1609.344, None), "block": (100.0, 0.35),
}
_UNIT_WORDS = {
    "spans": "span", "span": "span", "poles": "pole", "pole": "pole",
    "feet": "foot", "foot": "foot", "ft": "foot", "yards": "yard", "yard": "yard", "yds": "yard", "yd": "yard",
    "meters": "meter", "meter": "meter", "metres": "meter", "metre": "meter", "m": "meter",
    "kilometers": "kilometer", "kilometer": "kilometer", "kilometres": "kilometer", "kilometre": "kilometer",
    "km": "kilometer", "miles": "mile", "mile": "mile", "mi": "mile", "blocks": "block", "block": "block",
}
_HEDGE = r"about|around|roughly|approximately|approx|maybe|probably|like|almost|nearly|just about|some|close to"
_DIRS = {"behind": "behind", "back": "behind", "the way i came": "behind", "the way we came": "behind",
         "ahead": "ahead", "up ahead": "ahead", "in front": "ahead", "up the road": "ahead",
         "further on": "ahead", "further up": "ahead", "from me": None, "from us": None, "from here": None,
         "away": None, "down the road": None, "off": None}
_OFFSET = re.compile(
    rf"(?:\b(?P<hedge>{_HEDGE})\s+)?"
    r"(?:(?P<dnum>\d[\d,]*(?:\.\d+)?)\s*"
    r"|\b(?P<wnum>a\s+couple(?:\s+of)?|a\s+few|half\s+an?|an?\s+half|a\s+quarter(?:\s+of\s+an?)?|quarter(?:\s+of\s+an?)?"
    r"|[a-z]+(?:[\s-]+[a-z]+){0,3}?)\s+)"
    rf"(?P<unit>{'|'.join(sorted(_UNIT_WORDS, key=len, reverse=True))})\b"
    r"(?P<or_so>\s+or\s+so)?\s+"
    rf"(?P<dir>{'|'.join(sorted(map(re.escape, _DIRS), key=len, reverse=True))})\b"
    r"(?P<tail>.*)$")
# After "behind"/"ahead": the scouter ("me", nothing) or a way ("toward town", "on route 9") is fine; a thing
# ("the substation", "of the church") means the distance is from that, not from the scouter.
_SCOUTER_TAIL = re.compile(r"^\s*(?:$|[,.;!?]|(?:of\s+)?(?:me|us|here)\b|the\s+way\b|toward|towards|to\b|on\b|"
                           r"along\b|down\b|up\b|from\s+(?:me|us|here|where)\b|where\b|when\b)")
_VAGUE = {"a couple": 2.0, "a couple of": 2.0, "a few": 3.0, "several": 3.0}


@dataclass(frozen=True)
class Offset:
    """A distance the scouter gave from themselves: `direction` behind, ahead or None (unknown)."""
    text: str
    metres: float
    sigma_ln: float
    direction: str | None


def _amount(num: str) -> tuple[float, bool] | None:
    """The spoken amount and whether it is vague ("a few")."""
    num = " ".join(num.split())
    if num in _VAGUE:
        return _VAGUE[num], True
    for vague, n in sorted(_VAGUE.items(), key=lambda kv: -len(kv[0])):   # "a few hundred", "a couple thousand"
        rest = num.removeprefix(vague + " ").removeprefix("of ")
        if num.startswith(vague + " ") and rest in ("hundred", "thousand"):
            return n * (100 if rest == "hundred" else 1000), True
    if num.startswith(("half a", "half an", "a half", "an half")):
        return 0.5, False
    if num.startswith(("a quarter", "quarter")):
        return 0.25, False
    if num in ("a", "an", "one"):
        return 1.0, False
    words = num.split()
    if words and words[0] in ("a", "an"):    # "a hundred"
        num = " ".join(words[1:])
    found = numbers(num)
    if len(found) != 1 or found[0] <= 0:
        return None
    return float(found[0]), False


def parse_offset(phrase: str) -> Offset | None:
    """A distance from the scouter in one of their location phrases, or None: none said, or it is measured
    from something else ("200 feet past the substation")."""
    m = _OFFSET.search(phrase.lower())
    if m is None:
        return None
    direction = _DIRS[m["dir"]]
    if direction is not None and m["dir"] in ("behind", "back", "ahead", "in front") \
            and not _SCOUTER_TAIL.match(m["tail"]):
        return None
    amount = _amount(m["dnum"] or m["wnum"])
    if amount is None:
        return None
    value, vague = amount
    unit_m, unit_sigma = UNITS[_UNIT_WORDS[m["unit"]]]
    if vague:
        sigma = 0.45
    elif unit_sigma is not None:
        sigma = unit_sigma
    else:
        sigma = 0.25 if (value <= 10 or value % 5 == 0) else 0.10
    if m["hedge"] or m["or_so"]:
        sigma += 0.10
    return Offset(phrase.strip(), value * unit_m, round(sigma, 2), direction)


def first_offset(phrases: list[str] | tuple[str, ...]) -> Offset | None:
    for p in phrases or ():
        if (o := parse_offset(p)) is not None:
            return o
    return None


# ---- the trail ------------------------------------------------------------------------------------------------


@dataclass
class Frame:
    """The anchor and the local flat projection around it; the trail before it, newest first, in metres."""
    lon: float
    lat: float
    sigma_fix: float
    accuracy_m: float
    path: np.ndarray            # (n, 2) metres east/north from the anchor, newest first; path[0] = (0, 0)
    heading: float | None       # radians, clockwise from north
    speed: float                # m/s

    def to_lonlat(self, xy: np.ndarray) -> list[list[float]]:
        k = M_PER_DEG * max(math.cos(math.radians(self.lat)), 1e-6)
        return [[round(self.lon + x / k, 6), round(self.lat + y / M_PER_DEG, 6)] for x, y in xy]


def _xy(lon0: float, lat0: float, lon: float, lat: float) -> tuple[float, float]:
    return ((lon - lon0) * M_PER_DEG * max(math.cos(math.radians(lat0)), 1e-6), (lat - lat0) * M_PER_DEG)


def frame(fixes: list[dict[str, Any]], start_mono_ns: int) -> Frame | None:
    """The anchor fix and the motion at it, from the trail (each fix: t_mono_ns, lon, lat, accuracy_m,
    speed_mps, bearing_deg, in time order). None when there is no anchor."""
    inside = [f for f in fixes if start_mono_ns - FIX_MAX_AGE_NS <= f["t_mono_ns"] <= start_mono_ns + AFTER_START_NS]
    if not inside:
        return None
    a = inside[-1]
    acc = float(a["accuracy_m"]) if a.get("accuracy_m") is not None else NO_FIX_ACCURACY_M
    before = [f for f in fixes if f["t_mono_ns"] < a["t_mono_ns"]
              and (f.get("accuracy_m") is None or f["accuracy_m"] <= max(PATH_MAX_ACCURACY_M, acc))]
    pts = [(0.0, 0.0)] + [_xy(a["lon"], a["lat"], f["lon"], f["lat"]) for f in reversed(before)]
    path = np.array(pts, dtype=float)
    heading, speed = None, 0.0
    if a.get("speed_mps") is not None:
        speed = float(a["speed_mps"])
    recent = [f for f in reversed(before) if a["t_mono_ns"] - f["t_mono_ns"] <= 60 * 10**9]
    if recent:
        far = recent[-1]
        dx, dy = _xy(far["lon"], far["lat"], a["lon"], a["lat"])
        dist, dt = math.hypot(dx, dy), (a["t_mono_ns"] - far["t_mono_ns"]) / 1e9
        if a.get("speed_mps") is None and dt > 0:
            speed = dist / dt
        if dist >= max(15.0, acc):
            heading = math.atan2(dx, dy)
    if a.get("bearing_deg") is not None and speed >= MOVING_MPS:
        heading = math.radians(float(a["bearing_deg"]))
    if speed < MOVING_MPS:
        heading = None
    return Frame(a["lon"], a["lat"], acc / K68, acc, path, heading, speed)


def _along(fr: Frame, s: np.ndarray) -> tuple[np.ndarray, np.ndarray, bool]:
    """Points at signed distance s along the way (s < 0 back along the trail, s > 0 ahead on the heading) and
    the unit direction of travel there; and whether some s fell past the trail's end (straight on from it)."""
    assert fr.heading is not None
    fwd = np.array([math.sin(fr.heading), math.cos(fr.heading)])
    path = fr.path
    seg = np.diff(path, axis=0)
    seg_len = np.hypot(seg[:, 0], seg[:, 1])
    keep = seg_len > 0.5
    pts = np.vstack([path[:1], path[1:][keep]]) if len(path) > 1 else path
    seg = np.diff(pts, axis=0)
    seg_len = np.hypot(seg[:, 0], seg[:, 1])
    cum = np.concatenate([[0.0], np.cumsum(seg_len)])   # distance back along the trail
    xy = np.empty((len(s), 2))
    tan = np.empty((len(s), 2))
    past_end = False
    for i, si in enumerate(s):
        if si >= 0 or len(seg_len) == 0:
            if si < 0:
                past_end = True
            xy[i] = fwd * si
            tan[i] = fwd
            continue
        back = -si
        if back >= cum[-1]:
            past_end = True
            last = -seg[-1] / seg_len[-1]       # the way of travel on the trail's oldest segment
            xy[i] = pts[-1] - last * (back - cum[-1])
            tan[i] = last
            continue
        j = int(np.searchsorted(cum, back, side="right")) - 1
        f = (back - cum[j]) / seg_len[j]
        xy[i] = pts[j] + seg[j] * f
        tan[i] = -seg[j] / seg_len[j]
    # Smooth the direction over ±20 m so the outline doesn't fold at a sharp corner of the trail.
    if len(s) > 2:
        step = abs(float(s[1] - s[0])) or 1.0
        k = max(1, int(20 / step))
        kernel = np.ones(2 * k + 1)
        sm = np.stack([np.convolve(np.pad(tan[:, c], k, mode="edge"), kernel, mode="valid") for c in (0, 1)], 1)
        norm = np.hypot(sm[:, 0], sm[:, 1])
        tan = np.where(norm[:, None] > 1e-9, sm / np.maximum(norm, 1e-9)[:, None], tan)
    return xy, tan, past_end


# ---- highest-density regions -------------------------------------------------------------------------------

_erf = np.frompyfunc(math.erf, 1, 1)


def _phi(x: np.ndarray, sigma: float) -> np.ndarray:
    return np.exp(-0.5 * (x / sigma) ** 2) / (sigma * math.sqrt(2 * math.pi))


def _s_density(offset: Offset | None, sign: float, sigma_s: float) -> tuple[np.ndarray, np.ndarray]:
    """The density of s on a grid: N(0, σ_s), or sign·D + N(0, σ_s) with D log-normal around the offset."""
    if offset is None:
        s = np.linspace(-5 * sigma_s, 5 * sigma_s, 801)
        return s, _phi(s, sigma_s)
    mu, sl = math.log(offset.metres), offset.sigma_ln
    d = np.exp(np.linspace(mu - 4.5 * sl, mu + 4.5 * sl, 801))
    fd = np.exp(-0.5 * ((np.log(d) - mu) / sl) ** 2) / (d * sl * math.sqrt(2 * math.pi))
    wd = np.gradient(d) * fd
    lo, hi = d[0] - 5 * sigma_s, d[-1] + 5 * sigma_s
    grid = np.linspace(lo, hi, 1201)
    dens = (wd[None, :] * _phi(grid[:, None] - d[None, :], sigma_s)).sum(axis=1)
    s = sign * grid
    order = np.argsort(s)
    return s[order], dens[order]


def _band(s: np.ndarray, ps: np.ndarray, sigma_t: float, mass: float) -> tuple[np.ndarray, float]:
    """The half-width w(s) of the highest-density region holding [mass] of p(s)·N(t; σ_t); and its area."""
    ds = np.gradient(s)
    peak = ps.max() / (sigma_t * math.sqrt(2 * math.pi))

    def width(log_c: float) -> np.ndarray:
        r = ps / (math.exp(log_c) * sigma_t * math.sqrt(2 * math.pi))
        return np.where(r > 1, sigma_t * np.sqrt(2 * np.log(np.maximum(r, 1))), 0.0)

    def held(log_c: float) -> float:
        w = width(log_c)
        return float((ps * _erf(w / (sigma_t * math.sqrt(2))).astype(float) * ds).sum())

    lo, hi = math.log(peak) - 40, math.log(peak)
    for _ in range(60):
        mid = (lo + hi) / 2
        if held(mid) > mass:
            lo = mid
        else:
            hi = mid
    w = width(lo)
    return w, float((2 * w * ds).sum())


def _outline(fr: Frame, s: np.ndarray, w: np.ndarray) -> np.ndarray:
    """The region's outline in metres: up one side of the way and back down the other."""
    on = np.nonzero(w > 0)[0]
    i0, i1 = int(on[0]), int(on[-1])
    idx = np.unique(np.linspace(i0, i1, SIDE_POINTS).round().astype(int))
    xy, tan, _ = _along(fr, s[idx])
    normal = np.stack([tan[:, 1], -tan[:, 0]], axis=1)      # to the right of the way of travel
    right = xy + normal * w[idx, None]
    left = xy - normal * w[idx, None]
    ring = np.vstack([right, left[::-1]])
    return np.vstack([ring, ring[:1]])


def _circle(r: float, n: int = 32) -> np.ndarray:
    a = np.linspace(0, 2 * math.pi, n, endpoint=False)
    ring = np.stack([r * np.sin(a), r * np.cos(a)], axis=1)
    return np.vstack([ring, ring[:1]])


def _polygon(fr: Frame, *rings: np.ndarray) -> dict[str, Any]:
    return {"type": "Polygon", "coordinates": [fr.to_lonlat(r) for r in rings]}


def _i0e(x: np.ndarray) -> np.ndarray:
    """exp(-x)·I0(x), the scaled Bessel function, without overflow (x ≥ 0)."""
    small = x < 50
    out = np.empty_like(x)
    out[small] = np.i0(x[small]) * np.exp(-x[small])
    big = x[~small]
    out[~small] = (1 + 1 / (8 * big) + 9 / (128 * big ** 2)) / np.sqrt(2 * math.pi * big)
    return out


def _annulus(offset: Offset, sigma: float, mass: float) -> tuple[float, float]:
    """The ring [r1, r2] holding [mass] around the scouter: a log-normal distance in an unknown direction, plus
    a circular normal σ. The 2-D density at radius r is the log-normal mix of Rice densities,
    Σ w(D)·exp(−(r−D)²/2σ²)·i0e(rD/σ²) / 2πσ², finite at the centre; r1 = 0 when the region is a disc."""
    mu, sl = math.log(offset.metres), offset.sigma_ln
    d = np.exp(np.linspace(mu - 4.5 * sl, mu + 4.5 * sl, 401))
    fd = np.exp(-0.5 * ((np.log(d) - mu) / sl) ** 2) / (d * sl * math.sqrt(2 * math.pi))
    wd = np.gradient(d) * fd
    r = np.linspace(0.0, d[-1] + 5 * sigma, 1201)
    rd = r[:, None] * d[None, :] / sigma ** 2
    g = (wd[None, :] * np.exp(-0.5 * ((r[:, None] - d[None, :]) / sigma) ** 2)
         * _i0e(rd.ravel()).reshape(rd.shape)).sum(axis=1) / (2 * math.pi * sigma ** 2)
    ring_mass = g * 2 * math.pi * r * np.gradient(r)
    lo, hi = math.log(g.max()) - 40, math.log(g.max())
    for _ in range(60):
        mid = (lo + hi) / 2
        if float(ring_mass[g >= math.exp(mid)].sum()) > mass:
            lo = mid
        else:
            hi = mid
    on = np.nonzero(g >= math.exp(lo))[0]
    return (0.0 if on[0] == 0 else float(r[on[0]])), float(r[on[-1]])


# ---- the location ------------------------------------------------------------------------------------------------


def _mph(mps: float) -> int:
    return round(mps * 2.23694)


def resolve(fixes: list[dict[str, Any]], start_mono_ns: int,
            phrases: list[str] | tuple[str, ...] = ()) -> dict[str, Any]:
    """The report's `location` (review-bundle `location`): verdict, point, radii, regions, explanation, and
    `basis`, the evidence it rests on."""
    fr = frame(fixes, start_mono_ns)
    if fr is None:
        return {"verdict": "unresolved", "explanation": "No recent location from your phone yet."}
    offset = first_offset(phrases)
    moving = fr.heading is not None
    mode = "vehicle" if fr.speed >= VEHICLE_MPS else "foot"
    motion = min(fr.speed * SPEAK_LAG_S, MOTION_MAX_M) if moving else 0.0
    sigma_s = math.hypot(fr.sigma_fix, motion)
    basis: dict[str, Any] = {"accuracy_m": round(fr.accuracy_m, 1), "speed_mps": round(fr.speed, 1)}
    if moving:
        basis["heading_deg"] = round(math.degrees(fr.heading) % 360, 1)
    if offset is not None:
        basis["offset"] = {"text": offset.text, "metres": round(offset.metres, 1),
                           "sigma_ln": round(offset.sigma_ln, 2), "direction": offset.direction}
    point = [round(fr.lon, 6), round(fr.lat, 6)]

    if offset is not None and (offset.direction is None or not moving):
        sigma = math.hypot(fr.sigma_fix, LATERAL_M[mode])
        rings = {}
        for name, mass in (("68", 0.68), ("95", 0.95)):
            r1, r2 = _annulus(offset, sigma, mass)
            rings[name] = (_polygon(fr, _circle(r2), _circle(r1)[::-1]) if r1 > 1.0 else _polygon(fr, _circle(r2)),
                           math.sqrt(max(r2 * r2 - r1 * r1, 0.0)))
        why = ("you weren't moving, so which way is unknown" if offset.direction is not None
               else "no direction was said")
        basis["degraded"] = ["direction unknown: a ring around you"]
        return {"verdict": "cloud", "point": {"type": "Point", "coordinates": point},
                "radius68_m": round(rings["68"][1], 1), "radius95_m": round(rings["95"][1], 1),
                "region68": rings["68"][0], "region95": rings["95"][0],
                "explanation": f"\u201c{offset.text}\u201d from where you started speaking; {why}, so it is a ring "
                               "around you.", "basis": basis}

    if not moving:   # standing still, nothing said about distance: the fix's own circle
        r68, r95 = fr.sigma_fix * K68, fr.sigma_fix * K95
        verdict = "pin" if r95 <= PIN_MAX_R95_M + 1e-9 else "cloud"
        out = {"verdict": verdict, "point": {"type": "Point", "coordinates": point},
               "radius68_m": round(r68, 1), "radius95_m": round(r95, 1),
               "region68": _polygon(fr, _circle(r68)), "region95": _polygon(fr, _circle(r95)),
               "explanation": "Your position when you started speaking." if verdict == "pin"
               else "Your position when you started speaking; the fix was not precise.", "basis": basis}
        return out

    sigma_t = math.hypot(fr.sigma_fix, LATERAL_M[mode]) if offset is not None else fr.sigma_fix
    sign = -1.0 if (offset is not None and offset.direction == "behind") else 1.0
    s, ps = _s_density(offset, sign, sigma_s)
    w68, area68 = _band(s, ps, sigma_t, 0.68)
    w95, area95 = _band(s, ps, sigma_t, 0.95)
    s_map = float(s[int(np.argmax(ps))])
    (map_xy,), _, _ = _along(fr, np.array([s_map]))
    _, _, past_end = _along(fr, s[w95 > 0])
    if past_end:
        basis["degraded"] = ["the trail ends before the region does: past its end the region goes straight on"]
    r68, r95 = math.sqrt(area68 / math.pi), math.sqrt(area95 / math.pi)
    verdict = "pin" if offset is None and r95 <= PIN_MAX_R95_M else "cloud"
    if offset is None:
        why = f"Where you were when you started speaking, stretched along the way you were going (about {_mph(fr.speed)} mph)."
    elif offset.direction == "behind":
        why = f"\u201c{offset.text}\u201d: measured back along the way you came."
    else:
        why = f"\u201c{offset.text}\u201d: measured ahead along the way you were going."
    if past_end and offset is not None and offset.direction == "behind":
        why += " Your trail doesn't reach that far back; past its end the region goes straight on."
    return {"verdict": verdict,
            "point": {"type": "Point", "coordinates": fr.to_lonlat(np.array([map_xy]))[0]},
            "radius68_m": round(r68, 1), "radius95_m": round(r95, 1),
            "region68": _polygon(fr, _outline(fr, s, w68)), "region95": _polygon(fr, _outline(fr, s, w95)),
            "explanation": why, "basis": basis}


# ---- reading the trail -----------------------------------------------------------------------------------------

TRAIL_SQL = """SELECT t_mono_ns, ST_X(geom::geometry) AS lon, ST_Y(geom::geometry) AS lat, accuracy_m, speed_mps,
                      bearing_deg
               FROM app.device_trail WHERE device_id = %s AND boot = %s AND t_mono_ns BETWEEN %s AND %s
               ORDER BY t_mono_ns"""


async def trail(conn, device_id, boot: int, start_mono_ns: int) -> list[dict[str, Any]]:
    """The trail `resolve` reads: the same boot, from 30 minutes before the start to a minute after."""
    return list(await (await conn.execute(
        TRAIL_SQL, (device_id, boot, start_mono_ns - TRAIL_BACK_NS, start_mono_ns + AFTER_START_NS))).fetchall())


async def locate(conn, device_id, boot: int, start_mono_ns: int,
                 phrases: list[str] | tuple[str, ...] = ()) -> dict[str, Any]:
    return resolve(await trail(conn, device_id, boot, start_mono_ns), start_mono_ns, phrases)
