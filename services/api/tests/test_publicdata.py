"""Public customer estimates and outage history (Rscribe T7.33; publicdata.py, migration 0050). Every file is
synthetic, laid out as the real ones were on 2026-12-23: TIGER/Line `tl_2023_us_county` (GEOID, STATEFP, NAME,
NAD83) and `tl_2020_20_tabblock20` (GEOID20, INTPTLAT20/LON20, HOUSING20, POP20); EIA-861's f8612025.zip with
Sales_Ult_Cust (three header rows), Service_Territory and Short_Form; EAGLE-I's outage CSV (fips_code, county,
state, customers_out, run_start_time) and MCC.csv (County_FIPS, Customers). In an org of its own."""

from __future__ import annotations

import gzip
import io
import struct
import zipfile
from datetime import UTC, date, datetime
from pathlib import Path

import numpy as np
import pytest
from psycopg.rows import dict_row

from fieldvoice_api import admin, publicdata
from fieldvoice_api.dataimport import Mapping, MappingError, default_mapping, detect_format

from .conftest import Caller
from .test_reports import conforms
from .test_scouterstate import org_s  # noqa: F401  (fixture)
from .test_tiles import decode, get

SHAWNEE = (-95.9, 38.9, -95.5, 39.2)
DOUGLAS = (-95.5, 38.8, -95.1, 39.05)
JACKSON = (-94.6, 38.8, -94.1, 39.2)


def square_wkb(w: float, s: float, e: float, n: float) -> bytes:
    ring = [(w, s), (w, n), (e, n), (e, s), (w, s)]   # clockwise, as shapefiles keep outer rings
    return struct.pack("<BIII", 1, 3, 1, len(ring)) + b"".join(struct.pack("<dd", x, y) for x, y in ring)


def write_shp_zip(out: Path, name: str, fields: list[str], rows: list[tuple], geoms: list[bytes], gtype: str) -> Path:
    from pyogrio import raw

    d = out.parent / f"{name}-shp"
    d.mkdir()
    cols = [np.array([r[i] for r in rows], dtype=object) for i in range(len(fields))]
    raw.write(str(d / f"{name}.shp"), geometry=np.array(geoms, dtype=object), field_data=cols, fields=fields,
              geometry_type=gtype, crs="EPSG:4269", driver="ESRI Shapefile")
    with zipfile.ZipFile(out, "w") as z:
        for f in sorted(d.iterdir()):
            z.write(f, f.name)
    return out


def counties_zip(d: Path) -> Path:
    rows = [("20177", "20", "Shawnee"), ("20045", "20", "Douglas"), ("29095", "29", "Jackson")]
    return write_shp_zip(d / "tl_2023_us_county.zip", "tl_2023_us_county", ["GEOID", "STATEFP", "NAME"], rows,
                         [square_wkb(*SHAWNEE), square_wkb(*DOUGLAS), square_wkb(*JACKSON)], "Polygon")


BLOCKS = [  # GEOID20, lat, lon, housing, pop
    ("201770001001000", "+39.05", "-95.70", 400, 900),
    ("201770001001001", "+39.06", "-95.69", 300, 700),
    ("201770001001002", "+39.07", "-95.68", 300, 650),
    ("201770001001003", "+39.08", "-95.67", 0, 0),        # empty: not kept
    ("200450002002000", "+38.95", "-95.25", 500, 1100),
    ("2004500020020", "+38.95", "-95.25", 1, 1),            # bad GEOID
]


def blocks_zip(d: Path) -> Path:
    geoms = [struct.pack("<BIdd", 1, 1, float(r[2]), float(r[1])) for r in BLOCKS]
    return write_shp_zip(d / "tl_2020_20_tabblock20.zip", "tl_2020_20_tabblock20",
                         ["GEOID20", "INTPTLAT20", "INTPTLON20", "HOUSING20", "POP20"],
                         [(g, la, lo, h, p) for g, la, lo, h, p in BLOCKS], geoms, "Point")


def xlsx(sheets: dict[str, list[tuple]]) -> bytes:
    import openpyxl

    wb = openpyxl.Workbook()
    wb.remove(wb.active)
    for title, rows in sheets.items():
        ws = wb.create_sheet(title)
        for r in rows:
            ws.append(list(r))
    buf = io.BytesIO()
    wb.save(buf)
    return buf.getvalue()


SALES_HEAD = [
    ("Utility Characteristics", None, None, None, None, None, None, None, None, "RESIDENTIAL", None, None,
     "COMMERCIAL", None, None, "INDUSTRIAL", None, None, "TRANSPORTATION", None, None, "TOTAL", None, None),
    ("", None, None, None, None, None, None, None, None) + ("Revenues", "Sales", "Customers") * 5,
    ("Data Year", "Utility Number", "Utility Name", "Part", "Service Type", "Data Type\nO = Observed\nI = Imputed",
     "State", "Ownership", "BA Code") + ("Thousand Dollars", "Megawatthours", "Count") * 5,
]


def sales_row(un, name, part, stype, state, own, res, com, ind, tot, ba="SWPP"):
    return (2025, un, name, part, stype, "O", state, own, ba, 1, 1, res, 1, 1, com, 1, 1, ind, 0, 0, 0, 1, 1, tot)


def eia_zip(d: Path) -> Path:
    sales = xlsx({"States": SALES_HEAD + [
        # one row per balancing authority the utility works in: the loader adds them up
        sales_row(9999, "Test Electric Coop", "A", "Bundled", "KS", "Cooperative", 500, 50, 6, 556),
        sales_row(9999, "Test Electric Coop", "A", "Bundled", "KS", "Cooperative", 400, 40, 4, 444, ba="MISO"),
        sales_row(9999, "Test Electric Coop", "B", "Energy", "KS", "Cooperative", 5, 0, 0, 5),
        sales_row(8888, "Missouri Light", "A", "Bundled", "MO", "Investor Owned", 4000, 400, 4, 4404),
        (2025, None) + (None,) * 22,                                     # a blank line at the end
    ], "Territories": SALES_HEAD})
    terr_head = [("Data Year", "Utility Number", "Utility Name", "Short Form", "State", "County")]
    terr = xlsx({"Counties_States": terr_head + [
        (2025, 9999, "Test Electric Coop", "", "KS", "Shawnee"),
        (2025, 9999, "Test Electric Coop", "", "KS", "Douglas"),
        (2025, 7777, "City of Smallville - (KS)", "Y", "KS", "Douglas"),
        (2025, 8888, "Missouri Light", "", "MO", "Jackson"),
        (2025, 9999, "Test Electric Coop", "", "KS", "Nowhere"),
    ], "Counties_Territories": terr_head})
    short = xlsx({"861S": [
        ("Data Year", "Utility Number", "Utility Name", "Ownership", "State", "BA Code",
         "Total Revenue (Thousand Dollars)", "Total Sales (MWh)", "Total Customers", "Water Heater"),
        (2025, 7777, "City of Smallville - (KS)", "Municipal", "KS", "SWPP", 10, 10, 120, "."),
    ]})
    out = d / "f8612025.zip"
    with zipfile.ZipFile(out, "w") as z:
        z.writestr("Sales_Ult_Cust_2025.xlsx", sales)
        z.writestr("Sales_Ult_Cust_CS_2025.xlsx", sales)       # the customer-sited file: not read
        z.writestr("Service_Territory_2025.xlsx", terr)
        z.writestr("Short_Form_2025.xlsx", short)
    return out


OUTAGES = """fips_code,county,state,customers_out,run_start_time
20177,Shawnee,Kansas,100,2025-06-14 20:00:00
20177,Shawnee,Kansas,300,2025-06-14 20:15:00
20177,Shawnee,Kansas,50,07/04/25 01:30
29095,Jackson,Missouri,800,2025-06-14 20:00:00
20045,Douglas,Kansas,8,2025-05-31 23:45:00
x,Broken,Kansas,1,2025-06-01 00:00:00
"""


def outages_gz(d: Path) -> Path:
    out = d / "eaglei_outages_2025.csv.gz"
    out.write_bytes(gzip.compress(OUTAGES.encode()))
    return out


def mcc_csv(d: Path) -> Path:
    out = d / "MCC.csv"
    out.write_text("County_FIPS,Customers\n20177,1500\n20045,600\n29095,700\n")
    return out


# ---- without a database ------------------------------------------------------------------------------------

def test_names_codes_and_times():
    assert publicdata.name_key("St. Louis City") == publicdata.name_key("Saint Louis city")
    assert publicdata.name_key("Añasco") == "anasco"
    assert publicdata.name_key("Doña Ana County") == "dona ana"
    assert publicdata._fips5("1001") == "01001" and publicdata._fips5("20177.0") == "20177"
    assert publicdata._fips5("x") is None and publicdata._fips5("123456") is None
    t = datetime(2025, 7, 4, 1, 30, tzinfo=UTC)
    assert publicdata._time("07/04/25 01:30") == t == publicdata._time("2025-07-04 01:30:00")
    assert publicdata.state_prefixes(["KS", "MO"]) == {"20", "29"} and publicdata.state_prefixes(None) is None
    with pytest.raises(MappingError, match="unknown state"):
        publicdata.state_prefixes(["XX"])


def test_formats_and_mappings_are_fixed_per_kind():
    assert detect_format("f8612025.zip") == "eia861"
    assert detect_format("eaglei_outages_2025.csv.gz") == "csv"
    assert detect_format("tl_2023_us_county.zip") == "shapefile"
    m = default_mapping("eia861", "eia861", "eia", Mapping(states=["KS"]))
    assert m.model_dump(exclude_none=True, exclude_defaults=True) == {"external_id": "Utility Number", "states": ["KS"]}
    assert default_mapping("census_counties", "shapefile", "census", None).external_id == "GEOID"
    for kind, fmt, source, mapping, msg in [
        ("eia861", "eia861", "census", None, "source `eia`"),
        ("census_blocks", "csv", "census", None, "shapefile file"),
        ("eaglei_outages", "csv", "eaglei", Mapping(name="x"), "fixed layout"),
        ("census_counties", "shapefile", "census", Mapping(states=["ZZ"]), "unknown state"),
        ("assets", "csv", "gis", Mapping(external_id="ID", asset_type_value="pole", lat="Y", lon="X", states=["KS"]),
         "public kinds"),
        ("assets", "geojson", "gis", Mapping(asset_type_value="pole"), "external_id"),
    ]:
        with pytest.raises(MappingError, match=msg):
            default_mapping(kind, fmt, source, mapping)


def test_readers_on_synthetic_files(tmp_path):
    counties = list(publicdata.read_counties(counties_zip(tmp_path), ["KS"], None))
    assert [(r.data["geoid"], r.data["state"], r.data["vintage"]) for r in counties] == [
        ("20177", "KS", 2023), ("20045", "KS", 2023)]
    blocks = list(publicdata.read_blocks(blocks_zip(tmp_path), None, None))
    assert [r.reason for r in blocks].count(None) == 5 and blocks[-1].reason == "GEOID20 is not 15 digits"
    eia = [r.data for r in publicdata.read_eia(eia_zip(tmp_path), ["KS"], None)]
    assert [(d["utility_number"], d["part"], d.get("total")) for d in eia if d["table"] == "utility"] == [
        (9999, "A", 556), (9999, "A", 444), (9999, "B", 5), (7777, "S", 120)]
    assert sorted(d["county"] for d in eia if d["table"] == "county") == ["Douglas", "Douglas", "Nowhere", "Shawnee"]
    out = list(publicdata.read_outages(outages_gz(tmp_path), None, 2025))
    assert [r.reason is not None for r in out].count(True) == 1
    months = {(r.data["geoid"], r.data["month"]): r.data for r in out if not r.reason}
    june = months[("20177", date(2025, 6, 1))]
    assert (june["customer_hours"], june["peak_out"], june["runs_out"]) == (100.0, 300, 2)
    assert june["peak_at"] == datetime(2025, 6, 14, 20, 15, tzinfo=UTC)
    assert months[("20045", date(2025, 5, 1))]["customer_hours"] == 2.0
    with pytest.raises(MappingError, match="EAGLE-I outage"):
        bad = tmp_path / "bad.csv"
        bad.write_text("a,b\n1,2\n")
        list(publicdata.read_outages(bad, None, None))
    with pytest.raises(MappingError, match="give `year`"):
        renamed = tmp_path / "counties.zip"
        renamed.write_bytes((tmp_path / "tl_2023_us_county.zip").read_bytes())
        list(publicdata.read_counties(renamed, None, None))


def test_fetch_asks_for_the_newest_files_by_name_only(tmp_path):
    asked = []

    def get(url, dest, ua):
        asked.append((url, ua))
        if url.endswith(("tl_2025_us_county.zip", "tl_2026_us_county.zip", "/zip/f8612026.zip",
                         "/archive/zip/f8612026.zip")):
            return False
        if "f861" in url:
            with zipfile.ZipFile(dest, "w") as z:
                z.writestr("x", "y")
        else:
            dest.write_bytes(b"shp")
        return True

    got = publicdata.fetch(["KS"], tmp_path, now=date(2026, 12, 23), get=get)
    assert [(k, p.name) for k, p in got] == [("census_counties", "tl_2024_us_county.zip"),
                                             ("census_blocks", "tl_2020_20_tabblock20.zip"),
                                             ("eia861", "f8612025.zip")]
    assert asked[2] == ("https://www2.census.gov/geo/tiger/TIGER2024/COUNTY/tl_2024_us_county.zip", "rscribe")
    assert ("https://www.eia.gov/electricity/data/eia861/zip/f8612025.zip", None) in asked
    assert all("?" not in u for u, _ in asked)


# ---- the imports, the layers and the summary ---------------------------------------------------------------

def test_imports_layers_and_summary(client, pg, superuser, org_s, tmp_path):  # noqa: F811
    slug, org = org_s["slug"], org_s["id"]

    def imp(kind, path, **m):
        return admin.import_data(slug, kind, str(path), publicdata.KINDS[kind][0], m or None, url=pg["migrate"])

    # blocks before their counties are counted, not kept
    early = imp("census_blocks", blocks_zip(tmp_path))
    assert early["counts"]["county_not_loaded"] == 4 and early["counts"]["inserted"] == 0

    first = imp("census_counties", counties_zip(tmp_path), states=["KS"])
    assert first["counts"] | {} == {"read": 2, "inserted": 2, "updated": 0, "unchanged": 0, "rejected": 0,
                                    "eia_matched": 0}
    assert imp("census_counties", tmp_path / "tl_2023_us_county.zip", states=["KS"])["counts"]["unchanged"] == 2

    blocks = imp("census_blocks", tmp_path / "tl_2020_20_tabblock20.zip")["counts"]
    assert (blocks["inserted"], blocks["empty"], blocks["rejected"], blocks["county_not_loaded"]) == (4, 1, 1, 0)
    rows = {r["geoid"]: r for r in superuser.cursor(row_factory=dict_row).execute(
        "SELECT geoid, housing_units, population, blocks FROM app.public_county WHERE org_id = %s", (org,))}
    assert (rows["20177"]["housing_units"], rows["20177"]["population"], rows["20177"]["blocks"]) == (1000, 2250, 3)
    assert rows["20045"]["housing_units"] == 500

    eia = imp("eia861", eia_zip(tmp_path))["counts"]
    assert (eia["utilities"], eia["service_counties"], eia["eia_matched"]) == (4, 5, 3)   # Nowhere, Jackson: no
    assert (eia["merged"], eia["rejected"]) == (1, 0)
    again = imp("eia861", tmp_path / "f8612025.zip")["counts"]
    assert again["utilities"] == 4 and superuser.execute(
        "SELECT count(*) FROM app.eia_utility WHERE org_id = %s", (org,)).fetchone()[0] == 4

    mcc = imp("eaglei_customers", mcc_csv(tmp_path))["counts"]
    assert (mcc["updated"], mcc["county_not_loaded"]) == (2, 1)
    hist = imp("eaglei_outages", outages_gz(tmp_path))["counts"]
    assert (hist["months"], hist["inserted"], hist["rejected"], hist["county_not_loaded"]) == (3, 3, 1, 1)
    assert imp("eaglei_outages", tmp_path / "eaglei_outages_2025.csv.gz")["counts"]["unchanged"] == 3

    sup, worker = Caller(client, org="S", roles=("supervisor",)), Caller(client, org="S")
    s = sup.client.get("/api/v1/public-data", headers=sup.read)
    assert s.status_code == 200, s.text
    body = s.json()
    conforms(body, "PublicData")
    assert body["counties"] | {} == {"count": 2, "vintage": 2023, "states": ["KS"], "housing_units": 1500,
                                     "population": 3350, "customers_modeled": 2100, "modeled_counties": 2}
    assert body["blocks"] == {"count": 4, "vintage": 2020}
    assert [(u["utility_number"], u["customers"], u["counties"]) for u in body["eia"]["utilities"]] == [
        (9999, 1000, ["20045", "20177"]), (7777, 120, ["20045"])]
    assert body["eia"]["utilities"][0]["parts"]["B"]["total"] == 5
    assert body["eia"]["utilities"][0]["parts"]["A"] | {} == {"service_type": "Bundled", "residential": 900,
                                                         "commercial": 90, "industrial": 10, "transportation": 0,
                                                         "total": 1000}
    assert body["outage_history"] == {"counties": 2, "from_month": "2025-05-01", "to_month": "2025-07-01",
                                      "customer_hours": 114.5}
    assert "cis" in body
    w = worker.client.get("/api/v1/public-data", headers=worker.read).json()
    assert "cis" not in w and w["counties"]["count"] == 2

    layers = {x["id"]: x for x in sup.client.get("/api/v1/layers", headers=sup.read).json()["layers"]}
    est, hist_layer = layers["public_customer_estimate"], layers["outage_history"]
    assert (est["group"], est["count"]) == ("public", 6)
    assert [x["source"] for x in est["sources"]] == ["census_counties", "census_blocks", "eaglei_customers"]
    assert est["sources"][1]["as_of"] == "2020-04-01" and "EAGLE-I" in est["attribution"]
    assert hist_layer["sources"][0]["as_of"] == "2025-07-01"

    tiles = sup.client.get("/api/v1/tiles", headers=worker.read).json()["layers"]
    assert {"public_customer_estimate", "outage_history"} <= {x["id"] for x in tiles}
    county = [f for f in decode(get(client, worker, "public_customer_estimate", 8, lon=-95.7, lat=39.05).content)
              .get("public_customer_estimate", []) if f["geoid"] == "20177"]
    assert county and county[0]["level"] == "county" and county[0]["estimate"] == 1500
    assert county[0]["basis"] == "eaglei_modeled" and county[0]["public_estimate"] is True
    blocks_z12 = {f["geoid"]: f for f in decode(get(client, worker, "public_customer_estimate", 12, lon=-95.69,
                                                    lat=39.06).content).get("public_customer_estimate", [])}
    b = blocks_z12["201770001001000"]
    assert (b["level"], b["housing_units"], b["estimate"], b["basis"]) == ("block", 400, 600,
                                                                          "housing_scaled_to_modeled")
    assert get(client, worker, "public_customer_estimate", 3, lon=-95.7, lat=39.05).content == b""
    hist_tile = [f for f in decode(get(client, worker, "outage_history", 8, lon=-95.7, lat=39.05).content)
                 .get("outage_history", []) if f["geoid"] == "20177"]
    assert hist_tile, "Shawnee's history"
    h = hist_tile[0]
    assert (h["customer_hours"], h["peak_out"], h["outage_hours"], h["months"]) == (112.5, 300, 0.75, 2)
    assert (h["from_month"], h["to_month"], h["peak_at"]) == ("2025-06", "2025-07", "2025-06-14T20:15:00Z")
    assert h["hours_per_customer"] == pytest.approx(0.075)


def test_the_upload_api_takes_the_public_kinds(client, org_s):  # noqa: F811
    admin_ = Caller(client, org="S", roles=("admin",))
    r = client.post("/api/v1/data-imports", headers=admin_.read,
                    json={"kind": "eia861", "source": "eia", "filename": "f8612025.zip"})
    assert r.status_code == 201, r.text
    assert (r.json()["format"], r.json()["mapping"]) == ("eia861", {"external_id": "Utility Number"})
    r = client.post("/api/v1/data-imports", headers=admin_.read,
                    json={"kind": "census_blocks", "source": "gis", "filename": "tl_2020_20_tabblock20.zip"})
    assert r.status_code == 422 and "source `census`" in r.json()["detail"]
    r = client.post("/api/v1/data-imports", headers=admin_.read,
                    json={"kind": "eaglei_outages", "source": "eaglei", "filename": "eaglei_outages_2025.csv",
                          "mapping": {"states": ["KS"], "year": 2025}})
    assert r.status_code == 201 and r.json()["mapping"]["states"] == ["KS"]
