"""The number parser and the verifier (plan 2.3, pipeline/numbers.py and pipeline/verify.py). All synthetic."""

from __future__ import annotations

import asyncio
import uuid

import pytest

from fieldvoice_api import admin
from fieldvoice_api.db import Database
from fieldvoice_api.pipeline import verify
from fieldvoice_api.pipeline.numbers import id_candidates, normalize_id, numbers, same
from fieldvoice_api.pipeline.verify import KnownAsset

from .test_dataimport import MAPPING, make

RUN = uuid.uuid4().hex[:6]


@pytest.mark.parametrize("text,want", [
    ("twelve hundred fifty feet of wire", [1250]),
    ("twenty five", [25]),
    ("two three", [2, 3]),
    ("1,200 customers out", [1200]),
    ("about 3.5 hours", [3.5]),
    ("five thousand to seven thousand", [5000, 7000]),
    ("one hundred and five", [100, 5]),   # "and" splits, as the legacy parser did; both values still count
    ("no numbers here", []),
])
def test_numbers(text, want):
    assert numbers(text) == want


def test_same_and_normalize():
    assert same(1250, 1250.0) and not same(1250, 1205)
    assert normalize_id("p-1001") == normalize_id("P 1001") == "P1001"


@pytest.mark.parametrize("text,want", [
    ("pole p one zero zero one is leaning", "P1001"),
    ("pole p one oh oh one", "P1001"),
    ("tag reads P-1001", "P1001"),
    ("pole 1001", "1001"),
    ("pole ten oh one", None),               # a spoken "ten" isn't a digit run; the verifier flags it for review
    ("transformer T X four oh four", "404"),
])
def test_id_candidates(text, want):
    got = id_candidates(text)
    if want is None:
        assert "1001" not in got and "P1001" not in got
    else:
        assert want in got, got


POLE = KnownAsset("ast_1", "P-1001", "pole", 12.0)


def reasons(flags):
    return sorted((f.field, f.reason) for f in flags)


def test_a_clean_report_has_no_flags():
    fields = {"asset_type": "pole", "asset_id": "P-1001", "materials": [{"code": "XARM8", "quantity": 2}]}
    flags = verify.check(fields, "pole p one zero zero one, need two crossarms", id_formats={"pole": r"P-\d{4}"},
                         known={"P1001": POLE})
    assert flags == []


def test_a_misheard_pole_number_is_flagged():
    """The worker said 1001; the model wrote 1007 (a mishearing, or a 'correction'). Never accepted silently."""
    fields = {"asset_type": "pole", "asset_id": "P-1007"}
    flags = verify.check(fields, "pole p one zero zero one is down across the road",
                         id_formats={"pole": r"P-\d{4}"}, known={})
    assert reasons(flags) == [("/asset_id", "not_in_transcript"), ("/asset_id", "unknown_asset")]
    assert "P-1007 was not said" in [f.detail for f in flags]


def test_a_number_the_worker_never_said_is_flagged():
    fields = {"customers_out": 120, "materials": [{"code": "XARM8", "quantity": 3}], "energized": True}
    flags = verify.check(fields, "about a hundred twenty customers out, need two crossarms")
    assert reasons(flags) == [("/materials/0/quantity", "not_in_transcript")]   # booleans aren't numbers


def test_an_asset_two_miles_away_is_flagged():
    far = KnownAsset("ast_2", "P-1001", "pole", 2 * 1609.344)
    flags = verify.check({"asset_type": "pole", "asset_id": "P-1001"}, "pole P-1001", known={"P1001": far})
    assert reasons(flags) == [("/asset_id", "asset_far")]
    assert flags[0].detail == "P-1001 is 2.0 mi from where you were"


def test_no_fix_means_no_distance_check_and_bad_format_is_its_own_flag():
    nofix = KnownAsset("ast_3", "P-1001", "pole", None)
    assert verify.check({"asset_id": "P-1001"}, "pole P-1001", known={"P1001": nofix}) == []
    flags = verify.check({"asset_type": "pole", "asset_id": "1001"}, "pole one zero zero one",
                         id_formats={"pole": r"P-\d{4}"}, known={})
    assert reasons(flags) == [("/asset_id", "bad_format"), ("/asset_id", "unknown_asset")]
    # The spoken form of a written pattern fits it; the register's own id is never second-guessed.
    assert verify.check({"asset_type": "pole", "asset_id": "P1001"}, "pole p one zero zero one",
                        id_formats={"pole": r"P-\d{4}"}, known={"P1001": nofix}) == []
    assert verify.check({"asset_type": "pole", "asset_id": "Q77"}, "pole q seven seven",
                        id_formats={"pole": r"P-\d{4}"}, known={"Q77": nofix}) == []


def test_register_lookup_measures_from_the_worker(pg, tmp_path):
    """Against the database: the synthetic feeder near Springfield, IL; P-1001 is at (-89.662, 39.812)."""
    admin.import_data("org-a", "assets", str(make("geojson", tmp_path)), f"verify_{RUN}", MAPPING, url=pg["migrate"])

    async def run():
        db = Database(pg["app"])
        await db.open()
        try:
            async with db.tx(pg["orgs"]["A"]) as conn:
                near = await verify.lookup(conn, pg["orgs"]["A"], "p 1001", -89.6621, 39.8121)
                far = await verify.lookup(conn, pg["orgs"]["A"], "P-1001", -89.662, 39.841)   # ~2 mi north
                nofix = await verify.lookup(conn, pg["orgs"]["A"], "P-1001", None, None)
                none = await verify.lookup(conn, pg["orgs"]["A"], "P-9999", -89.662, 39.812)
            async with db.tx(pg["orgs"]["B"]) as conn:
                other_org = await verify.lookup(conn, pg["orgs"]["B"], "P-1001", -89.662, 39.812)
            return near, far, nofix, none, other_org
        finally:
            await db.close()

    near, far, nofix, none, other_org = asyncio.run(run())
    assert near["P1001"].distance_m < 50
    assert 3000 < far["P1001"].distance_m < 3500
    assert nofix["P1001"].distance_m is None
    assert none == {} and other_org == {}
    flags = verify.check({"asset_type": "pole", "asset_id": "P-1001"}, "pole p one zero zero one", known=far)
    assert reasons(flags) == [("/asset_id", "asset_far")]
