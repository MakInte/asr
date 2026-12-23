"""Location clouds (Rscribe T7.29): the spoken-distance parser and the regions' geometry, without a database."""

from __future__ import annotations

import math

import numpy as np
import pytest

from fieldvoice_api import clouds
from fieldvoice_api.clouds import K68, K95, parse_offset, resolve

LON0, LAT0 = -83.01734, 39.98861
START = 1000 * 10**9
KX = 111_320 * math.cos(math.radians(LAT0))


def fix(t_s: float, x: float, y: float, acc: float | None = 5.0, speed=None, bearing=None) -> dict:
    return {"t_mono_ns": int(t_s * 1e9), "lon": LON0 + x / KX, "lat": LAT0 + y / 111_320, "accuracy_m": acc,
            "speed_mps": speed, "bearing_deg": bearing}


def metres(lonlat) -> tuple[float, float]:
    return (lonlat[0] - LON0) * KX, (lonlat[1] - LAT0) * 111_320


def inside(region: dict, pts: np.ndarray) -> np.ndarray:
    """Even-odd point-in-polygon over every ring (holes included), in local metres."""
    hit = np.zeros(len(pts), dtype=bool)
    for ring in region["coordinates"]:
        r = np.array([metres(p) for p in ring])
        x1, y1, x2, y2 = r[:-1, 0], r[:-1, 1], r[1:, 0], r[1:, 1]
        px, py = pts[:, 0:1], pts[:, 1:2]
        crosses = ((y1 > py) != (y2 > py)) & (px < (x2 - x1) * (py - y1) / np.where(y2 == y1, 1e-12, y2 - y1) + x1)
        hit ^= (crosses.sum(axis=1) % 2).astype(bool)
    return hit


NORTH_DRIVE = [fix(1000 - k, 0, -15 * k, speed=15.0, bearing=0.0) for k in range(300, -1, -2)]   # 4.5 km north
NORTH_WALK = [fix(1000 - k, 0, -1.5 * k) for k in range(60, -1, -5)]
# Came 2.5 km east along y = -450, then turned north for the last 450 m.
CORNER = [fix(1000 - k, -15 * (k - 30) if k > 30 else 0, -450 if k > 30 else -15 * k, speed=15.0, bearing=0.0)
          for k in range(200, -1, -2)]


@pytest.mark.parametrize(("phrase", "metres", "sigma", "direction"), [
    ("two spans behind me", 90.0, 0.15, "behind"),
    ("a span back", 45.0, 0.15, "behind"),
    ("three poles back toward the highway", 135.0, 0.15, "behind"),
    ("about 200 feet back", 60.96, 0.35, "behind"),
    ("200 feet behind me", 60.96, 0.25, "behind"),
    ("about 37 meters ahead of me", 37.0, 0.20, "ahead"),
    ("half a mile up the road", 804.672, 0.25, "ahead"),
    ("1,000 ft ahead", 304.8, 0.25, "ahead"),
    ("a mile back on route 9", 1609.344, 0.25, "behind"),
    ("5 miles behind me", 8046.72, 0.25, "behind"),
    ("a few hundred yards back", 274.32, 0.45, "behind"),
    ("a couple of blocks back the way I came", 200.0, 0.45, "behind"),
    ("like a hundred feet from me", 30.48, 0.35, None),
    ("quarter mile down the road", 402.336, 0.25, None),
    ("the pole two spans behind me", 90.0, 0.15, "behind"),
])
def test_a_distance_from_the_scouter_is_read(phrase, metres, sigma, direction):
    o = parse_offset(phrase)
    assert o is not None and o.metres == pytest.approx(metres, abs=0.01)
    assert (o.sigma_ln, o.direction) == (sigma, direction)


@pytest.mark.parametrize("phrase", [
    "200 feet past the substation", "100 feet behind the church", "two spans ahead of the bridge",
    "Elm Street", "the corner of Main and 5th", "them back", "pole 1234", "near the school",
])
def test_a_distance_from_something_else_or_none_is_not(phrase):
    assert parse_offset(phrase) is None


def test_no_fix_is_unresolved():
    assert resolve([], START)["verdict"] == "unresolved"
    assert resolve([fix(1000 - 11 * 60, 0, 0)], START)["verdict"] == "unresolved"     # too old
    assert resolve([fix(1000 + 61, 0, 0)], START)["verdict"] == "unresolved"          # too late


@pytest.mark.parametrize(("acc", "verdict"), [(6.0, "pin"), (25.0, "pin"), (26.0, "cloud"), (None, "cloud")])
def test_standing_still_is_the_fix_circle(acc, verdict):
    loc = resolve([fix(990, 0, 0, acc)], START)
    want = acc or clouds.NO_FIX_ACCURACY_M
    assert loc["verdict"] == verdict and loc["point"]["coordinates"] == [LON0, LAT0]
    assert loc["radius68_m"] == pytest.approx(want, abs=0.1)
    assert loc["radius95_m"] == pytest.approx(want * K95 / K68, abs=0.1)
    ring = np.array([metres(p) for p in loc["region95"]["coordinates"][0]])
    assert np.hypot(ring[:, 0], ring[:, 1]) == pytest.approx(want * K95 / K68, abs=0.2)
    assert "heading_deg" not in loc["basis"]


def test_the_newest_fix_before_a_minute_after_the_start_is_the_anchor():
    loc = resolve([fix(900, 0, -500), fix(1030, 0, 0), fix(1090, 0, 500)], START)
    assert metres(loc["point"]["coordinates"]) == pytest.approx((0, 0), abs=0.2)


def test_moving_stretches_the_region_along_the_heading():
    loc = resolve(NORTH_DRIVE, START)
    assert loc["verdict"] == "cloud" and loc["basis"]["heading_deg"] == 0.0 and loc["basis"]["speed_mps"] == 15.0
    ring = np.array([metres(p) for p in loc["region95"]["coordinates"][0]])
    length, width = np.ptp(ring[:, 1]), np.ptp(ring[:, 0])
    assert length > 10 * width
    # σ along = hypot(σ_fix, 15 m/s × 8 s); the 95% interval of the HPD is ±2.45 σ at its widest
    sigma_s = math.hypot(5 / K68, 120)
    assert length == pytest.approx(2 * K95 * sigma_s, rel=0.08)


def test_walking_is_still_a_pin():
    loc = resolve(NORTH_WALK, START)
    assert loc["verdict"] == "pin" and "heading_deg" in loc["basis"]


def test_heading_comes_from_the_trail_when_the_fix_has_none():
    loc = resolve([fix(1000 - k, 1.4 * k, -1.4 * k, speed=None) for k in range(60, -1, -5)], START)
    assert loc["basis"]["heading_deg"] == pytest.approx(315.0, abs=1)   # coming from the south-east


def sample(n: int, offset, sign: float, sigma_s: float, sigma_t: float, rng) -> tuple[np.ndarray, np.ndarray]:
    s = rng.normal(0, sigma_s, n)
    if offset is not None:
        s += sign * np.exp(rng.normal(math.log(offset.metres), offset.sigma_ln, n))
    return s, rng.normal(0, sigma_t, n)


@pytest.mark.parametrize("phrases", [(), ("two spans behind me",), ("a mile back",), ("half a mile up the road",)])
def test_the_regions_hold_68_and_95_percent(phrases):
    """Sample the model the regions are computed from, straight trail: the share inside each region."""
    rng = np.random.default_rng(7)
    loc = resolve(NORTH_DRIVE, START, phrases)
    o = clouds.first_offset(phrases)
    sigma_fix = 5 / K68
    sigma_s = math.hypot(sigma_fix, 120)
    sigma_t = math.hypot(sigma_fix, 30) if o else sigma_fix
    s, t = sample(40_000, o, -1.0 if o and o.direction == "behind" else 1.0, sigma_s, sigma_t, rng)
    pts = np.stack([t, s], axis=1)              # heading north: s is y, t (to the right) is x
    assert inside(loc["region68"], pts).mean() == pytest.approx(0.68, abs=0.015)
    assert inside(loc["region95"], pts).mean() == pytest.approx(0.95, abs=0.01)


def test_behind_follows_the_trail_round_a_corner():
    loc = resolve(CORNER, START, ["a mile back"])
    x, y = metres(loc["point"]["coordinates"])
    mode = 1609.344 * math.exp(-0.25 ** 2)      # the log-normal's mode: the likeliest distance
    assert (x, y) == pytest.approx((-(mode - 450), -450), abs=15)
    on_road = np.array([[-(mode - 450), -450.0]])
    straight_back = np.array([[0.0, -mode]])    # where a straight line south would put it
    assert inside(loc["region68"], on_road).all() and not inside(loc["region95"], straight_back).any()
    assert "degraded" not in loc["basis"] and "back along the way you came" in loc["explanation"]


def test_past_the_trail_s_end_it_goes_straight_on_and_says_so():
    loc = resolve(NORTH_WALK, START, ["a mile back"])   # 90 m of trail
    assert loc["basis"]["degraded"] and "doesn't reach that far back" in loc["explanation"]
    x, y = metres(loc["point"]["coordinates"])
    assert abs(x) < 1 and y == pytest.approx(-1609.344 * math.exp(-0.0625), rel=0.02)


@pytest.mark.parametrize(("trail", "phrase", "holed"), [
    ([fix(990, 0, 0)], "200 feet behind me", True),
    (NORTH_DRIVE, "like a hundred feet from me", False),     # 30 m, ±30 m to the side from a vehicle: a disc
])
def test_no_heading_or_no_direction_is_a_ring(trail, phrase, holed):
    loc = resolve(trail, START, [phrase])
    assert loc["verdict"] == "cloud" and loc["basis"]["degraded"] == ["direction unknown: a ring around you"]
    rings = [np.array([metres(p) for p in r]) for r in loc["region95"]["coordinates"]]
    assert len(rings) == (2 if holed else 1)
    o = parse_offset(phrase)
    assert np.hypot(*rings[0].T).mean() > o.metres
    if holed:
        assert 5 < np.hypot(*rings[1].T).mean() < o.metres
    # the ring holds 95%: the distance in any direction, plus a circular normal
    rng = np.random.default_rng(3)
    sigma = math.hypot(5 / K68, clouds.LATERAL_M["vehicle" if trail is NORTH_DRIVE else "foot"])
    d = np.exp(rng.normal(math.log(o.metres), o.sigma_ln, 40_000))
    a = rng.uniform(0, 2 * math.pi, 40_000)
    pts = np.stack([d * np.sin(a), d * np.cos(a)], axis=1) + rng.normal(0, sigma, (40_000, 2))
    assert inside(loc["region95"], pts).mean() == pytest.approx(0.95, abs=0.015)
    assert inside(loc["region68"], pts).mean() == pytest.approx(0.68, abs=0.02)


def test_rings_close_and_the_result_is_plain_json():
    import json

    for phrases in [(), ("two spans behind me",), ("200 feet from me",)]:
        loc = resolve(CORNER, START, phrases)
        for name in ("region68", "region95"):
            for ring in loc[name]["coordinates"]:
                assert ring[0] == ring[-1] and len(ring) >= 4
        json.dumps(loc)


@pytest.mark.parametrize("track, phrases", [
    ([], ()), (NORTH_WALK, ()), (NORTH_DRIVE, ()), (NORTH_DRIVE, ("two spans behind me",)),
    (CORNER, ("a mile back",)), (CORNER, ("200 feet from me",)), ([fix(999, 0, 0)], ("about 50 yards ahead",)),
])
def test_every_verdict_matches_the_review_bundle_schema(track, phrases):
    import json

    from jsonschema import Draft202012Validator

    from .conftest import SCHEMAS

    defs = json.loads((SCHEMAS / "review-bundle.schema.json").read_text())["$defs"]
    Draft202012Validator({"$defs": defs, "$ref": "#/$defs/location"}).validate(resolve(track, START, phrases))
