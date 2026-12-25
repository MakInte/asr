"""The drive test's route model: run with `uv run --project services/api pytest apps/android/tools/drive`."""

import math

import pytest
import route
from route import DECEL, LEGS, MPH, Segment, distance_m, drive, leg, spans, zone


def test_distance_and_bearing():
    a, b = (-83.0, 40.0), (-83.0, 40.001)
    assert distance_m(a, b) == pytest.approx(111.2, abs=0.2)
    assert route.bearing_deg(a, b) == pytest.approx(0.0, abs=0.01)
    assert route.bearing_deg(a, (-82.999, 40.0)) == pytest.approx(90.0, abs=0.01)
    assert route.bearing_deg(b, a) == pytest.approx(180.0, abs=0.01)


def test_a_leg_reaches_its_end_stopped_and_never_jumps():
    for name, (start, segments) in LEGS.items():
        s = leg(name)
        assert (s[0].lon, s[0].lat) == start
        assert distance_m((s[-1].lon, s[-1].lat), segments[-1].to) < 0.1, name
        assert s[-1].speed_mps == segments[-1].end_mps, name
        top = max(seg.cruise_mps for seg in segments)
        for a, b in zip(s, s[1:]):
            # one second apart: no step longer than the top speed allows, no jump in speed past the car's
            assert distance_m((a.lon, a.lat), (b.lon, b.lat)) <= top + 0.01, name
            # (the last second of a stop may brake a little harder: the car rolls its last metre into it)
            assert abs(b.speed_mps - a.speed_mps) <= DECEL + 0.5, name
            assert b.speed_mps <= top + 1e-9


def test_depart_reaches_45_mph_and_stops_at_the_sign():
    s = leg("depart")
    assert max(x.speed_mps for x in s) == pytest.approx(45 * MPH)
    at_sign = [x for x in s if distance_m((x.lon, x.lat), route.STOP_SIGN) < 0.1]
    assert len(at_sign) >= 6 and all(x.speed_mps == 0 for x in at_sign)
    # heading east to the sign, north after it
    assert s[5].bearing_deg == pytest.approx(90.0, abs=0.5)
    assert s[-2].bearing_deg == pytest.approx(0.0, abs=0.5)


def test_approach_crawls_past_the_site():
    s = leg("approach")
    last_200 = [x for x in s if distance_m((x.lon, x.lat), route.SITE) < 200 and x.speed_mps > 0]
    assert last_200 and max(x.speed_mps for x in last_200) <= 10 * MPH + 1e-9
    assert len(s) > 40  # long enough to speak an urgent report while driving it


def test_braking_starts_ahead_of_a_stop():
    s = drive((0.0, 0.0), [Segment((0.0, 0.01), 20.0, 0.0)])
    # 20 m/s needs 80 m to stop at 2.5 m/s²: the car is still at 20 m/s 120 m out and slower 40 m out
    speed_at = lambda m: min(s, key=lambda x: abs(distance_m((x.lon, x.lat), (0.0, 0.01)) - m)).speed_mps
    assert speed_at(120) == pytest.approx(20.0)
    assert speed_at(40) < 15.0
    assert s[-1].speed_mps == 0.0


def test_spans_cover_the_driven_streets_and_two_undriven():
    sp = spans()
    names = [n for n, _ in sp]
    assert len(names) == len(set(names))
    assert sum(1 for n in names if n.startswith("undriven")) == 2
    for _, line in sp:
        assert 50 < distance_m(*line) < 250


def test_zone_contains_route_and_spans():
    ring = zone()
    w, s, e, n = ring[0][0], ring[0][1], ring[1][0], ring[2][1]
    assert ring[0] == ring[-1]
    for _, line in spans():
        for lon, lat in line:
            assert w < lon < e and s < lat < n
    assert math.isclose(route.toward(route.SITE, route.CORNER, 260.0)[1], route.SITE[1])
