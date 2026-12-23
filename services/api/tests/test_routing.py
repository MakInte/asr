"""Drive times from the appliance's OSRM, and the straight-line fallback (Rscribe T7.18).

The fixture is a real `table` answer from osrm-backend v6.0.0 on Geofabrik's Delaware extract (2026-12-23):
Wilmington, Dover and a Denver point, to a road near Lewes. Denver is off that graph and OSRM snapped it
2,500 km away without complaint.
"""

from __future__ import annotations

import io
import json
import os
import urllib.error
from pathlib import Path

import pytest

from fieldvoice_api.routing import DETOUR, MAX_TABLE, Leg, Router, straight_m

TABLE = json.loads((Path(__file__).parent / "fixtures" / "routing" / "delaware-table.json").read_text())
WILMINGTON, DOVER, DENVER = (-75.539199, 39.739081), (-75.524034, 39.158094), (-105.0, 39.7)
LEWES = (-75.151295, 38.718677)


class Fake:
    def __init__(self, *answers):
        self.answers, self.urls, self.timeouts = list(answers), [], []

    def __call__(self, req, timeout):
        self.urls.append(req.full_url)
        self.timeouts.append(timeout)
        a = self.answers.pop(0) if len(self.answers) > 1 else self.answers[0]
        if isinstance(a, Exception):
            raise a
        return io.BytesIO(json.dumps(a).encode())


class Clock:
    def __init__(self):
        self.t = 100.0

    def __call__(self):
        return self.t


def test_road_times_come_from_one_table_call_and_an_off_graph_point_is_estimated():
    fake = Fake(TABLE)
    r = Router("http://routing:5000/", opener=fake)
    legs = r.to_one([WILMINGTON, DOVER, DENVER], LEWES)
    assert legs[0] == Leg(6997.3, 144009.1, approximate=False)
    assert legs[1] == Leg(3440.1, 65534.1, approximate=False)
    # OSRM gave Denver 6806 s, from a road 2,500 km away; that is not an answer.
    assert legs[2].approximate and legs[2].meters == pytest.approx(straight_m(DENVER, LEWES) * DETOUR)
    [url] = fake.urls
    assert url.startswith("http://routing:5000/table/v1/driving/-75.539199,39.739081;-75.524034,39.158094;")
    assert url.endswith("?sources=0;1;2&destinations=3&annotations=duration,distance")
    assert fake.timeouts == [3.0]


def test_a_fault_off_the_graph_makes_every_leg_an_estimate():
    far = json.loads(json.dumps(TABLE))
    far["destinations"][0]["distance"] = 5000.0
    legs = Router("http://routing:5000", opener=Fake(far)).to_one([WILMINGTON, DOVER, DENVER], LEWES)
    assert all(leg.approximate for leg in legs)


def test_an_unreachable_pair_is_estimated():
    gap = json.loads(json.dumps(TABLE))
    gap["durations"][1][0] = None
    legs = Router("http://routing:5000", opener=Fake(gap)).to_one([WILMINGTON, DOVER, DENVER], LEWES)
    assert [leg.approximate for leg in legs] == [False, True, True]


@pytest.mark.parametrize("failure", [
    urllib.error.URLError("connection refused"),
    TimeoutError("timed out"),
    {"code": "NoTable", "message": "no data"},
    {"code": "Ok"},   # a body without the arrays
])
def test_routing_down_falls_back_and_cools_down(failure):
    fake, clock = Fake(failure, TABLE), Clock()
    r = Router("http://routing:5000", opener=fake, clock=clock, cooldown_s=30)
    assert all(leg.approximate for leg in r.to_one([WILMINGTON, DOVER], LEWES))
    assert not r.available
    clock.t += 10
    assert all(leg.approximate for leg in r.to_one([WILMINGTON, DOVER], LEWES))
    assert len(fake.urls) == 1, "no second timeout while cooling down"
    clock.t += 25
    assert not r.to_one([WILMINGTON, DOVER, DENVER], LEWES)[0].approximate
    assert len(fake.urls) == 2


def test_unconfigured_it_only_estimates_at_the_fallback_speed():
    r = Router(None, fallback_kmh=36.0)
    [leg] = r.to_one([DOVER], LEWES)
    assert leg.approximate and leg.seconds == pytest.approx(leg.meters / 10.0)
    assert straight_m(DOVER, LEWES) == pytest.approx(57_600, rel=0.02)   # about 36 miles as the crow flies
    assert r.to_one([], LEWES) == []


def test_a_long_list_of_origins_is_split_to_fit_the_table_limit():
    n = MAX_TABLE + 10

    def answer(req, timeout):
        k = req.full_url.split("sources=")[1].split("&")[0].count(";") + 1
        body = {"code": "Ok", "durations": [[60.0]] * k, "distances": [[1000.0]] * k,
                "sources": [{"distance": 1.0}] * k, "destinations": [{"distance": 1.0}]}
        calls.append(k)
        return io.BytesIO(json.dumps(body).encode())

    calls: list[int] = []
    legs = Router("http://routing:5000", opener=answer).to_one([DOVER] * n, LEWES)
    assert calls == [MAX_TABLE - 1, n - (MAX_TABLE - 1)]
    assert len(legs) == n and not any(leg.approximate for leg in legs)


def test_bad_points_are_refused():
    with pytest.raises(ValueError):
        Router(None).to_one([(200.0, 10.0)], LEWES)
    with pytest.raises(ValueError):
        Router(None).to_one([DOVER], (float("nan"), 1.0))


@pytest.mark.skipif(not os.environ.get("FV_TEST_ROUTING_URL"), reason="set FV_TEST_ROUTING_URL to an OSRM on Delaware")
def test_against_a_real_osrm():
    legs = Router(os.environ["FV_TEST_ROUTING_URL"]).to_one([WILMINGTON, DOVER, DENVER], LEWES)
    assert [leg.approximate for leg in legs] == [False, False, True]
    assert legs[1].seconds < legs[0].seconds
