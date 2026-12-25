"""Public customer estimates and outage history (Rscribe T7.33; migration 0050).

Free federal files, imported through the same `data_import` path as a utility export (`POST /data-imports`,
`fieldvoice-admin public-data-import`) or fetched by `fieldvoice-admin public-data-fetch`:

    kind              source   file                                      what it gives
    census_counties   census   TIGER/Line county  tl_YYYY_us_county.zip  county outlines
    census_blocks     census   TIGER/Line block   tl_2020_SS_tabblock20  2020 housing units and population
    eia861            eia      EIA-861 bundle     f861YYYY.zip           customers per utility and state;
                                                                         the counties each utility serves
    eaglei_outages    eaglei   eaglei_outages_YYYY.csv (or .csv.gz)      15-minute county outages, summed
                                                                         here per month
    eaglei_customers  eaglei   MCC.csv                                   modelled customers per county

The **public customer estimate** of a block is its housing units, scaled by its county's EAGLE-I modelled
customers over the county's housing units when the county has both (so a county's blocks add up to the
modelled count), else housing units alone (`basis` says which). It is an estimate from public data, kept
apart from the utility's own CIS counts (`customer_counts`), and every layer says so.

The **outage history** is EAGLE-I's county series summed per calendar month (UTC): customer-hours out
(each 15-minute run counts a quarter hour), the peak and when, and how many runs had anyone out. EAGLE-I
leaves zero rows out and doesn't tell a gap from no outage; its coverage of each state's customers grew
from 2014 to 2022 (its paper: doi 10.1038/s41597-024-03095-5), so early years undercount.

Counties first: blocks, modelled customers and outage history are kept only for counties loaded; a row
for any other county is counted (`county_not_loaded`), not stored. The EIA tables hold every utility in
the file (a few thousand rows), matched to loaded counties by state and name.

The EIA *API* needs a key, so only the bulk zip is used. EAGLE-I is published through Globus, which needs
a sign-in, so it is file import only.
"""

from __future__ import annotations

import csv
import gzip
import io
import json
import re
import unicodedata
import zipfile
from collections.abc import Iterator
from dataclasses import dataclass
from datetime import UTC, date, datetime
from pathlib import Path
from typing import Any

from fastapi import APIRouter, Depends, Request

from .access import allows, permit
from .dataimport import MappingError, Result, _get
from .db import Principal

#: kind -> (source, formats accepted, the file's id column, recorded as the mapping's external_id)
KINDS: dict[str, tuple[str, tuple[str, ...], str]] = {
    "census_counties": ("census", ("shapefile",), "GEOID"),
    "census_blocks": ("census", ("shapefile",), "GEOID20"),
    "eia861": ("eia", ("eia861",), "Utility Number"),
    "eaglei_outages": ("eaglei", ("csv",), "fips_code"),
    "eaglei_customers": ("eaglei", ("csv",), "County_FIPS"),
}

ATTRIBUTION = {
    "census": "U.S. Census Bureau, TIGER/Line and 2020 Census",
    "eia": "U.S. Energy Information Administration, Form EIA-861",
    "eaglei": "EAGLE-I, Oak Ridge National Laboratory (doi 10.13139/ORNLNCCS/1975203)",
}

#: USPS code -> state FIPS
STATE_FIPS = {
    "AL": "01", "AK": "02", "AZ": "04", "AR": "05", "CA": "06", "CO": "08", "CT": "09", "DE": "10", "DC": "11",
    "FL": "12", "GA": "13", "HI": "15", "ID": "16", "IL": "17", "IN": "18", "IA": "19", "KS": "20", "KY": "21",
    "LA": "22", "ME": "23", "MD": "24", "MA": "25", "MI": "26", "MN": "27", "MS": "28", "MO": "29", "MT": "30",
    "NE": "31", "NV": "32", "NH": "33", "NJ": "34", "NM": "35", "NY": "36", "NC": "37", "ND": "38", "OH": "39",
    "OK": "40", "OR": "41", "PA": "42", "RI": "44", "SC": "45", "SD": "46", "TN": "47", "TX": "48", "UT": "49",
    "VT": "50", "VA": "51", "WA": "53", "WV": "54", "WI": "55", "WY": "56", "AS": "60", "GU": "66", "MP": "69",
    "PR": "72", "VI": "78",
}
FIPS_STATE = {v: k for k, v in STATE_FIPS.items()}
RUN_HOURS = 0.25        # EAGLE-I samples every 15 minutes


def state_prefixes(states: list[str] | None) -> set[str] | None:
    if not states:
        return None
    bad = [s for s in states if s not in STATE_FIPS]
    if bad:
        raise MappingError(f"unknown state code(s): {', '.join(bad)}")
    return {STATE_FIPS[s] for s in states}


def name_key(name: str) -> str:
    """A county name for matching EIA's spelling to the Census's: no accents, punctuation or case, and
    'Saint' as 'st' ("St. Louis City" = "St Louis city", "Añasco" = "Anasco")."""
    s = unicodedata.normalize("NFKD", name).encode("ascii", "ignore").decode().lower()
    s = re.sub(r"[^a-z0-9 ]+", " ", s)
    s = re.sub(r"\bsaint\b", "st", s)
    s = re.sub(r"\b(county|parish|borough|census area|municipality|city and borough)\b", " ", s)
    return " ".join(s.split())


def _int(v: Any) -> int | None:
    if v is None:
        return None
    try:
        n = int(float(str(v).replace(",", "").strip()))
    except ValueError:
        return None
    return n if n >= 0 else None


def _fips5(v: Any) -> str | None:
    s = str(v or "").strip()
    if s.endswith(".0"):
        s = s[:-2]
    return s.zfill(5) if s.isdigit() and len(s) <= 5 else None


# ---- reading -----------------------------------------------------------------------------------------------

@dataclass
class Row:
    n: int
    data: dict
    reason: str | None = None


def _year_from_name(path: Path, pattern: str, given: int | None) -> int:
    if given is not None:
        return given
    m = re.search(pattern, path.name)
    if not m:
        raise MappingError(f"can't tell the year from {path.name!r}: give `year` in the mapping")
    return int(m.group(1))


def _shp(path: Path) -> str:
    from .dataimport import _gdal_path

    return _gdal_path(path, "shapefile")


def read_counties(path: Path, states: list[str] | None, year: int | None) -> Iterator[Row]:
    """TIGER/Line counties: GEOID, STATEFP, NAME and the outline."""
    from pyogrio import raw

    gpath, keep = _shp(path), state_prefixes(states)
    vintage = _year_from_name(path, r"tl_(\d{4})_", year)
    meta, _f, geoms, values = raw.read(gpath)
    names = [str(n) for n in meta["fields"]]
    for col in ("GEOID", "STATEFP", "NAME"):
        if col not in names:
            raise MappingError(f"not a TIGER/Line county file: no {col} column")
    crs = meta.get("crs") or "EPSG:4269"
    m = re.fullmatch(r"EPSG:(\d+)", crs)
    srid = int(m.group(1)) if m else 4269
    gi, si, ni = names.index("GEOID"), names.index("STATEFP"), names.index("NAME")
    for i in range(len(geoms)):
        geoid, sfp = str(values[gi][i]), str(values[si][i])
        if keep is not None and sfp not in keep:
            continue
        state = FIPS_STATE.get(sfp)
        if state is None or not re.fullmatch(r"\d{5}", geoid):
            yield Row(i + 1, {"geoid": geoid}, "not a state county (GEOID or STATEFP unknown)")
            continue
        g = geoms[i]
        yield Row(i + 1, {"geoid": geoid, "state": state, "name": str(values[ni][i]), "vintage": vintage,
                          "wkb": bytes(g) if g is not None else None, "srid": srid})


def read_blocks(path: Path, states: list[str] | None, year: int | None) -> Iterator[Row]:
    """TIGER/Line 2020 blocks (`tabblock20`): the internal point and the census counts, no outlines."""
    from pyogrio import raw

    gpath, keep = _shp(path), state_prefixes(states)
    cols = ["GEOID20", "INTPTLAT20", "INTPTLON20", "HOUSING20", "POP20"]
    try:
        meta, _f, _g, values = raw.read(gpath, columns=cols, read_geometry=False)
    except Exception as e:   # pyogrio names the missing field
        raise MappingError(f"not a TIGER/Line 2020 block file (tabblock20 with HOUSING20, POP20): {e}") from e
    names = [str(n) for n in meta["fields"]]
    if names != cols:
        raise MappingError("not a TIGER/Line 2020 block file (tabblock20 with HOUSING20, POP20)")
    vintage = year or 2020
    for i in range(len(values[0])):
        geoid = str(values[0][i])
        if keep is not None and geoid[:2] not in keep:
            continue
        housing, pop = _int(values[3][i]), _int(values[4][i])
        try:
            lat, lon = float(values[1][i]), float(values[2][i])
        except (TypeError, ValueError):
            lat = lon = None
        if not re.fullmatch(r"\d{15}", geoid):
            yield Row(i + 1, {"geoid": geoid}, "GEOID20 is not 15 digits")
        elif housing is None or pop is None:
            yield Row(i + 1, {"geoid": geoid}, "HOUSING20 or POP20 is not a whole number")
        elif lat is None or not (-90 <= lat <= 90 and -180 <= lon <= 180):
            yield Row(i + 1, {"geoid": geoid}, "no internal point")
        else:
            yield Row(i + 1, {"geoid": geoid, "housing": housing, "pop": pop, "lat": lat, "lon": lon,
                              "vintage": vintage})


def _sheet_rows(z: zipfile.ZipFile, pattern: str, optional: bool = False) -> tuple[str, dict[str, list[tuple]]]:
    import openpyxl

    names = [n for n in z.namelist() if re.fullmatch(pattern, Path(n).name)]
    if optional and not names:
        return "", {}
    if len(names) != 1:
        raise MappingError(f"the EIA-861 zip must hold one file named like {pattern.replace(chr(92), '')}")
    wb = openpyxl.load_workbook(io.BytesIO(z.read(names[0])), read_only=True, data_only=True)
    try:
        return names[0], {ws.title: list(ws.iter_rows(values_only=True)) for ws in wb.worksheets}
    finally:
        wb.close()


def _header_at(rows: list[tuple], first: str) -> int:
    for i, r in enumerate(rows[:10]):
        if r and str(r[0] or "").strip() == first:
            return i
    raise MappingError(f"no header row starting {first!r}")


def read_eia(path: Path, states: list[str] | None, year: int | None) -> Iterator[Row]:
    """EIA-861's `Sales_Ult_Cust_YYYY.xlsx` (sheets States and Territories) and `Service_Territory_YYYY.xlsx`
    (Counties_States, Counties_Territories) from the annual zip, and `Short_Form_YYYY.xlsx`: the small
    utilities that file the short form report only a total, kept as part `S`. Yields utility rows then
    county rows."""
    if not zipfile.is_zipfile(path):
        raise MappingError("an EIA-861 import is the annual zip (f861YYYY.zip) as published")
    keep = set(states) if states else None
    n = 0
    with zipfile.ZipFile(path) as z:
        _, sales = _sheet_rows(z, r"Sales_Ult_Cust_(\d{4})\.xlsx")
        _, terr = _sheet_rows(z, r"Service_Territory_(\d{4})\.xlsx")
        _, short = _sheet_rows(z, r"Short_Form_(\d{4})\.xlsx", optional=True)
    for title in ("States", "Territories"):
        rows = sales.get(title)
        if rows is None:
            continue
        h = _header_at(rows, "Data Year")
        groups, labels, head = rows[h - 2], rows[h - 1], rows[h]
        col = {str(v).split("\n")[0].strip(): i for i, v in enumerate(head) if v}
        cust: dict[str, int] = {}
        for i, g in enumerate(groups):
            if g and str(g).strip().upper() in ("RESIDENTIAL", "COMMERCIAL", "INDUSTRIAL", "TRANSPORTATION", "TOTAL"):
                for j in range(i, min(i + 3, len(labels))):
                    if str(labels[j] or "").strip() == "Customers":
                        cust[str(g).strip().lower()] = j
        need = ("Data Year", "Utility Number", "Utility Name", "Part", "State")
        if any(c not in col for c in need) or "total" not in cust:
            raise MappingError("Sales_Ult_Cust: the columns are not the ones EIA-861 publishes")
        for r in rows[h + 1:]:
            if not r or r[col["Utility Number"]] in (None, ""):
                continue
            n += 1
            state = str(r[col["State"]] or "").strip()
            if keep is not None and state not in keep:
                continue
            un, yr = _int(r[col["Utility Number"]]), _int(r[col["Data Year"]])
            part = str(r[col["Part"]] or "").strip()
            if un is None or yr is None or not re.fullmatch(r"[A-Z]{2}", state) or not re.fullmatch(r"[A-Z]", part):
                yield Row(n, {"utility_number": r[col["Utility Number"]]}, "utility number, year, state or part unusable")
                continue
            yield Row(n, {"table": "utility", "year": year or yr, "utility_number": un, "state": state, "part": part,
                          "service_type": r[col["Service Type"]] if "Service Type" in col else None,
                          "name": str(r[col["Utility Name"]] or "").strip()[:200],
                          "ownership": r[col["Ownership"]] if "Ownership" in col else None,
                          **{k: _int(r[j]) for k, j in cust.items()}})
    for rows in short.values():
        h = _header_at(rows, "Data Year")
        col = {str(v).strip(): i for i, v in enumerate(rows[h]) if v}
        if any(c not in col for c in ("Data Year", "Utility Number", "Utility Name", "State", "Total Customers")):
            raise MappingError("Short_Form: the columns are not the ones EIA-861 publishes")
        for r in rows[h + 1:]:
            if not r or r[col["Utility Number"]] in (None, ""):
                continue
            n += 1
            state = str(r[col["State"]] or "").strip()
            if keep is not None and state not in keep:
                continue
            un, yr = _int(r[col["Utility Number"]]), _int(r[col["Data Year"]])
            if un is None or yr is None or not re.fullmatch(r"[A-Z]{2}", state):
                yield Row(n, {"utility_number": r[col["Utility Number"]]}, "utility number, year or state unusable")
                continue
            yield Row(n, {"table": "utility", "year": year or yr, "utility_number": un, "state": state, "part": "S",
                          "service_type": "Short form", "name": str(r[col["Utility Name"]] or "").strip()[:200],
                          "ownership": r[col["Ownership"]] if "Ownership" in col else None,
                          "total": _int(r[col["Total Customers"]])})
    for title in ("Counties_States", "Counties_Territories"):
        rows = terr.get(title)
        if rows is None:
            continue
        h = _header_at(rows, "Data Year")
        col = {str(v).strip(): i for i, v in enumerate(rows[h]) if v}
        if any(c not in col for c in ("Data Year", "Utility Number", "State", "County")):
            raise MappingError("Service_Territory: the columns are not the ones EIA-861 publishes")
        for r in rows[h + 1:]:
            if not r or r[col["Utility Number"]] in (None, ""):
                continue
            n += 1
            state, county = str(r[col["State"]] or "").strip(), str(r[col["County"]] or "").strip()
            if keep is not None and state not in keep:
                continue
            un, yr = _int(r[col["Utility Number"]]), _int(r[col["Data Year"]])
            if un is None or yr is None or not re.fullmatch(r"[A-Z]{2}", state) or not county:
                yield Row(n, {"utility_number": r[col["Utility Number"]]}, "utility number, year, state or county unusable")
                continue
            yield Row(n, {"table": "county", "year": year or yr, "utility_number": un, "state": state,
                          "county": county[:100]})


def _csv(path: Path) -> Iterator[dict]:
    """A CSV, gzipped or not, with its headers lower-cased."""
    raw = gzip.open(path, "rt", encoding="utf-8-sig", newline="") if path.name.lower().endswith(".gz") \
        else open(path, encoding="utf-8-sig", newline="")
    with raw as f:
        reader = csv.DictReader(f)
        reader.fieldnames = [(h or "").strip().lower() for h in reader.fieldnames or []]
        yield from reader


TIME_FORMATS = ("%Y-%m-%d %H:%M:%S", "%Y-%m-%d %H:%M", "%m/%d/%y %H:%M", "%m/%d/%Y %H:%M", "%m/%d/%Y %H:%M:%S")


def _time(s: str) -> datetime | None:
    s = s.strip()
    for f in TIME_FORMATS:
        try:
            return datetime.strptime(s, f).replace(tzinfo=UTC)
        except ValueError:
            continue
    try:
        t = datetime.fromisoformat(s)
    except ValueError:
        return None
    return t if t.tzinfo else t.replace(tzinfo=UTC)


@dataclass
class Month:
    customer_hours: float = 0.0
    peak_out: int = 0
    peak_at: datetime | None = None
    runs_out: int = 0
    customers_total: int | None = None


def read_outages(path: Path, states: list[str] | None, year: int | None) -> Iterator[Row]:
    """EAGLE-I's 15-minute county rows, summed per county and month as they stream by (a year is 25 million
    rows, over a gigabyte). Headers as published: fips_code, county, state, customers_out (`sum` in the
    first releases), run_start_time; a total-customers column, where a year has one, is kept."""
    keep = state_prefixes(states)
    months: dict[tuple[str, date], Month] = {}
    rows = _csv(path)
    n = 0
    bad: list[Row] = []
    more_bad = 0           # past the first 200, only counted
    out_col = time_col = total_col = None
    for rec in rows:
        if out_col is None:
            heads = list(rec)
            out_col = next((h for h in ("customers_out", "sum") if h in heads), None)
            time_col = "run_start_time" if "run_start_time" in heads else None
            total_col = next((h for h in heads if "total" in h and "customer" in h), None)
            if "fips_code" not in heads or out_col is None or time_col is None:
                raise MappingError("not an EAGLE-I outage file: it needs fips_code, customers_out (or sum) and "
                                   "run_start_time columns")
        n += 1
        geoid = _fips5(rec.get("fips_code"))
        if keep is not None and geoid is not None and geoid[:2] not in keep:
            continue
        out, when = _int(rec.get(out_col)), _time(rec.get(time_col) or "")
        if geoid is None or out is None or when is None:
            if len(bad) < 200:
                bad.append(Row(n, {"geoid": rec.get("fips_code")}, "fips_code, customers out or run_start_time unusable"))
            else:
                more_bad += 1
            continue
        if year is not None and when.year != year:
            continue
        m = months.setdefault((geoid, date(when.year, when.month, 1)), Month())
        if out > 0:
            m.customer_hours += out * RUN_HOURS
            m.runs_out += 1
            if out > m.peak_out:
                m.peak_out, m.peak_at = out, when
        if total_col:
            t = _int(rec.get(total_col))
            if t is not None:
                m.customers_total = max(t, m.customers_total or 0)
    yield from bad
    for _ in range(more_bad):
        yield Row(n, {}, "fips_code, customers out or run_start_time unusable")
    for i, ((geoid, month), m) in enumerate(sorted(months.items())):
        yield Row(n + i + 1, {"geoid": geoid, "month": month, "customer_hours": round(m.customer_hours, 2),
                              "peak_out": m.peak_out, "peak_at": m.peak_at, "runs_out": m.runs_out,
                              "customers_total": m.customers_total, "read": n})


def read_mcc(path: Path, states: list[str] | None, year: int | None) -> Iterator[Row]:
    """EAGLE-I's MCC.csv: County_FIPS, Customers."""
    keep = state_prefixes(states)
    for n, rec in enumerate(_csv(path), start=1):
        if n == 1 and not {"county_fips", "customers"} <= set(rec):
            raise MappingError("not an EAGLE-I MCC file: it needs County_FIPS and Customers columns")
        geoid, customers = _fips5(rec.get("county_fips")), _int(rec.get("customers"))
        if keep is not None and geoid is not None and geoid[:2] not in keep:
            continue
        if geoid is None or customers is None:
            yield Row(n, {"geoid": rec.get("county_fips")}, "County_FIPS or Customers unusable")
        else:
            yield Row(n, {"geoid": geoid, "customers": customers})


READERS = {"census_counties": read_counties, "census_blocks": read_blocks, "eia861": read_eia,
           "eaglei_outages": read_outages, "eaglei_customers": read_mcc}


def read(kind: str, path: Path, m) -> Iterator[Row]:
    return READERS[kind](path, m.states, m.year)


# ---- loading -----------------------------------------------------------------------------------------------

def _take(rows: Iterator[Row], result: Result, key: str) -> list[dict]:
    good, seen = [], set()
    for r in rows:
        result.counts["read"] += 1
        k = r.data.get(key)
        if r.reason:
            result.reject(r.n, k, r.reason)
        elif k in seen:
            result.reject(r.n, k, "the same id appears earlier in the file")
        else:
            seen.add(k)
            good.append(r.data)
    return good


async def _match_service_counties(conn, org_id) -> int:
    """Points EIA service-territory rows at the loaded county of the same state and name."""
    counties = await (await conn.execute(
        "SELECT geoid, state, name FROM app.public_county WHERE org_id = %s", (org_id,))).fetchall()
    by_key = {(_get(c, "state", 1), name_key(_get(c, "name", 2))): _get(c, "geoid", 0) for c in counties}
    rows = await (await conn.execute(
        "SELECT year, utility_number, state, county, county_geoid FROM app.eia_service_county WHERE org_id = %s",
        (org_id,))).fetchall()
    changes = []
    for r in rows:
        geoid = by_key.get((_get(r, "state", 2), name_key(_get(r, "county", 3))))
        if geoid != _get(r, "county_geoid", 4):
            changes.append((geoid, org_id, _get(r, "year", 0), _get(r, "utility_number", 1), _get(r, "state", 2),
                            _get(r, "county", 3)))
    if changes:
        async with conn.cursor() as cur:
            await cur.executemany(
                """UPDATE app.eia_service_county SET county_geoid = %s
                   WHERE org_id = %s AND year = %s AND utility_number = %s AND state = %s AND county = %s""", changes)
    matched = await (await conn.execute(
        "SELECT count(*) AS n FROM app.eia_service_county WHERE org_id = %s AND county_geoid IS NOT NULL",
        (org_id,))).fetchone()
    return _get(matched, "n", 0)


async def _recount_counties(conn, org_id, geoids: list[str] | None = None) -> None:
    """Housing units, population and block count of each county, from its loaded blocks."""
    where = "AND c.geoid = ANY(%(geoids)s)" if geoids is not None else ""
    await conn.execute(f"""
        UPDATE app.public_county c SET housing_units = s.h, population = s.p, blocks = s.n, updated_at = now()
        FROM (SELECT county_geoid, sum(housing_units)::int AS h, sum(population)::int AS p, count(*)::int AS n
              FROM app.public_block WHERE org_id = %(org)s GROUP BY county_geoid) s
        WHERE c.org_id = %(org)s AND c.geoid = s.county_geoid {where}
          AND (c.housing_units, c.population, c.blocks) IS DISTINCT FROM (s.h, s.p, s.n)""",
                       {"org": org_id, "geoids": geoids})


async def _analyze(conn, *tables: str) -> None:
    """Fresh planner statistics after a bulk load, where this role may (the CLI's fv_owner; an upload runs as
    fv_app and leaves it to autovacuum): stale ones turn joins over these tables into nested loops."""
    for t in tables:
        ok = (await (await conn.execute("SELECT has_table_privilege(%s, 'MAINTAIN') AS ok", (f"app.{t}",))).fetchone())
        if _get(ok, "ok", 0):
            await conn.execute(f"ANALYZE app.{t}")


async def load_counties(conn, org_id, source, import_id, rows, m, full=False) -> Result:
    result = Result({"read": 0, "inserted": 0, "updated": 0, "unchanged": 0, "rejected": 0, "eia_matched": 0})
    good = _take(rows, result, "geoid")
    await conn.execute("""CREATE TEMP TABLE county_stage (geoid text, state text, name text, vintage int, wkb bytea,
                          srid int, geom geography) ON COMMIT DROP""")
    async with conn.cursor() as cur, cur.copy(
            "COPY county_stage (geoid, state, name, vintage, wkb, srid) FROM STDIN") as cp:
        for d in good:
            await cp.write_row((d["geoid"], d["state"], d["name"][:100], d["vintage"], d["wkb"], d["srid"]))
    await conn.execute("UPDATE county_stage SET geom = app.try_geography(NULL, wkb, srid)")
    for b in await (await conn.execute("DELETE FROM county_stage WHERE geom IS NULL RETURNING geoid")).fetchall():
        result.reject(0, _get(b, "geoid", 0), "no outline, or it doesn't parse")
    up = await (await conn.execute("""
        WITH up AS (
          INSERT INTO app.public_county AS c (org_id, geoid, state, name, geom, vintage, import_id)
          SELECT %(org)s, geoid, state, name, geom, vintage, %(imp)s FROM county_stage
          ON CONFLICT (org_id, geoid) DO UPDATE
            SET state = EXCLUDED.state, name = EXCLUDED.name, geom = EXCLUDED.geom, vintage = EXCLUDED.vintage,
                import_id = EXCLUDED.import_id, updated_at = now()
            WHERE (c.state, c.name, c.vintage, ST_AsEWKB(c.geom::geometry))
                  IS DISTINCT FROM (EXCLUDED.state, EXCLUDED.name, EXCLUDED.vintage, ST_AsEWKB(EXCLUDED.geom::geometry))
          RETURNING (xmax = 0) AS inserted)
        SELECT count(*) FILTER (WHERE inserted) AS inserted, count(*) FILTER (WHERE NOT inserted) AS updated FROM up""",
                                   {"org": org_id, "imp": import_id})).fetchone()
    result.counts["inserted"], result.counts["updated"] = _get(up, "inserted", 0), _get(up, "updated", 1)
    total = await (await conn.execute("SELECT count(*) AS n FROM county_stage")).fetchone()
    result.counts["unchanged"] = _get(total, "n", 0) - result.counts["inserted"] - result.counts["updated"]
    await _recount_counties(conn, org_id)
    result.counts["eia_matched"] = await _match_service_counties(conn, org_id)
    await _analyze(conn, "public_county", "eia_service_county")
    return result


async def load_blocks(conn, org_id, source, import_id, rows, m, full=False) -> Result:
    result = Result({"read": 0, "inserted": 0, "updated": 0, "unchanged": 0, "rejected": 0, "empty": 0,
                     "county_not_loaded": 0})
    good = _take(rows, result, "geoid")
    kept = [d for d in good if d["housing"] or d["pop"]]
    result.counts["empty"] = len(good) - len(kept)
    await conn.execute("""CREATE TEMP TABLE block_stage (geoid text, housing int, pop int, lat float8, lon float8,
                          vintage int) ON COMMIT DROP""")
    async with conn.cursor() as cur, cur.copy("COPY block_stage (geoid, housing, pop, lat, lon, vintage) FROM STDIN") as cp:
        for d in kept:
            await cp.write_row((d["geoid"], d["housing"], d["pop"], d["lat"], d["lon"], d["vintage"]))
    gone = (await conn.execute("""
        DELETE FROM block_stage s WHERE NOT EXISTS (
          SELECT 1 FROM app.public_county c WHERE c.org_id = %s AND c.geoid = left(s.geoid, 5))""",
                                     (org_id,))).rowcount
    result.counts["county_not_loaded"] = gone
    up = await (await conn.execute("""
        WITH up AS (
          INSERT INTO app.public_block AS b (org_id, geoid, county_geoid, geom, housing_units, population, vintage,
                                             import_id)
          SELECT %(org)s, geoid, left(geoid, 5), ST_SetSRID(ST_MakePoint(lon, lat), 4326)::geography, housing, pop,
                 vintage, %(imp)s FROM block_stage
          ON CONFLICT (org_id, geoid) DO UPDATE
            SET geom = EXCLUDED.geom, housing_units = EXCLUDED.housing_units, population = EXCLUDED.population,
                vintage = EXCLUDED.vintage, import_id = EXCLUDED.import_id
            WHERE (b.housing_units, b.population, b.vintage, ST_AsEWKB(b.geom::geometry))
                  IS DISTINCT FROM (EXCLUDED.housing_units, EXCLUDED.population, EXCLUDED.vintage,
                                    ST_AsEWKB(EXCLUDED.geom::geometry))
          RETURNING (xmax = 0) AS inserted)
        SELECT count(*) FILTER (WHERE inserted) AS inserted, count(*) FILTER (WHERE NOT inserted) AS updated FROM up""",
                                   {"org": org_id, "imp": import_id})).fetchone()
    result.counts["inserted"], result.counts["updated"] = _get(up, "inserted", 0), _get(up, "updated", 1)
    total = await (await conn.execute("SELECT count(*) AS n FROM block_stage")).fetchone()
    result.counts["unchanged"] = _get(total, "n", 0) - result.counts["inserted"] - result.counts["updated"]
    counties = sorted({d["geoid"][:5] for d in kept})
    await _recount_counties(conn, org_id, counties)
    if gone and len(result.rejects) < 200:
        result.rejects.append({"row": 0, "external_id": None, "warning": True,
                               "reason": f"{gone} blocks are in counties not loaded: import census_counties first"})
    await _analyze(conn, "public_block", "public_county")
    return result


async def load_eia(conn, org_id, source, import_id, rows, m, full=False) -> Result:
    """Replaces the year's EIA rows with the file's."""
    result = Result({"read": 0, "utilities": 0, "service_counties": 0, "rejected": 0, "eia_matched": 0})
    # a utility working in several balancing authorities has one Sales row per authority: add them up
    by_key: dict[tuple, dict] = {}
    counties, seen = [], set()
    for r in rows:
        result.counts["read"] += 1
        if r.reason:
            result.reject(r.n, r.data.get("utility_number"), r.reason)
            continue
        d = r.data
        if d["table"] == "utility":
            key = (d["year"], d["utility_number"], d["state"], d["part"])
            if key in by_key:
                old = by_key[key]
                for k in ("residential", "commercial", "industrial", "transportation", "total"):
                    if d.get(k) is not None:
                        old[k] = (old.get(k) or 0) + d[k]
                result.counts["merged"] = result.counts.get("merged", 0) + 1
            else:
                by_key[key] = dict(d)
            continue
        key = (d["year"], d["utility_number"], d["state"], d["county"])
        if key not in seen:
            seen.add(key)
            counties.append(d)
    utilities = list(by_key.values())
    years = sorted({d["year"] for d in utilities + counties})
    if not utilities:
        raise MappingError("no utility rows: is this the EIA-861 zip?")
    await conn.execute("DELETE FROM app.eia_utility WHERE org_id = %s AND year = ANY(%s)", (org_id, years))
    await conn.execute("DELETE FROM app.eia_service_county WHERE org_id = %s AND year = ANY(%s)", (org_id, years))
    # COPY can't write a table under RLS: stage, then insert
    await conn.execute("""CREATE TEMP TABLE eia_stage (year int, utility_number int, state text, part text,
                          service_type text, name text, ownership text, residential int, commercial int,
                          industrial int, transportation int, total int) ON COMMIT DROP""")
    await conn.execute("""CREATE TEMP TABLE eia_county_stage (year int, utility_number int, state text, county text)
                          ON COMMIT DROP""")
    async with conn.cursor() as cur, cur.copy("COPY eia_stage FROM STDIN") as cp:
        for d in utilities:
            await cp.write_row((d["year"], d["utility_number"], d["state"], d["part"], d["service_type"],
                                d["name"], d["ownership"], d.get("residential"), d.get("commercial"),
                                d.get("industrial"), d.get("transportation"), d.get("total")))
    async with conn.cursor() as cur, cur.copy("COPY eia_county_stage FROM STDIN") as cp:
        for d in counties:
            await cp.write_row((d["year"], d["utility_number"], d["state"], d["county"]))
    p = {"org": org_id, "imp": import_id}
    await conn.execute("""INSERT INTO app.eia_utility (org_id, year, utility_number, state, part, service_type, name,
                            ownership, residential, commercial, industrial, transportation, total, import_id)
                          SELECT %(org)s, s.*, %(imp)s FROM eia_stage s""", p)
    await conn.execute("""INSERT INTO app.eia_service_county (org_id, year, utility_number, state, county, import_id)
                          SELECT %(org)s, s.*, %(imp)s FROM eia_county_stage s""", p)
    result.counts["utilities"], result.counts["service_counties"] = len(utilities), len(counties)
    result.counts["eia_matched"] = await _match_service_counties(conn, org_id)
    await _analyze(conn, "eia_utility", "eia_service_county")
    return result


async def load_outages(conn, org_id, source, import_id, rows, m, full=False) -> Result:
    """Upserts the file's county months; months it doesn't cover are kept."""
    result = Result({"read": 0, "months": 0, "inserted": 0, "updated": 0, "unchanged": 0, "rejected": 0,
                     "county_not_loaded": 0})
    good = []
    for r in rows:
        if r.reason:
            result.reject(r.n, r.data.get("geoid"), r.reason)
        else:
            result.counts["read"] = r.data["read"]
            good.append(r.data)
    result.counts["read"] = max(result.counts["read"], result.counts["rejected"])
    loaded = {_get(c, "geoid", 0) for c in await (await conn.execute(
        "SELECT geoid FROM app.public_county WHERE org_id = %s", (org_id,))).fetchall()}
    keep = [d for d in good if d["geoid"] in loaded]
    result.counts["county_not_loaded"] = len({d["geoid"] for d in good} - loaded)
    result.counts["months"] = len(keep)
    await conn.execute("""CREATE TEMP TABLE outage_stage (geoid text, month date, customer_hours float8, peak_out int,
                          peak_at timestamptz, runs_out int, customers_total int) ON COMMIT DROP""")
    async with conn.cursor() as cur, cur.copy("COPY outage_stage FROM STDIN") as cp:
        for d in keep:
            await cp.write_row((d["geoid"], d["month"], d["customer_hours"], d["peak_out"], d["peak_at"],
                                d["runs_out"], d["customers_total"]))
    up = await (await conn.execute("""
        WITH up AS (
          INSERT INTO app.outage_history AS o (org_id, county_geoid, month, customer_hours, peak_out, peak_at,
                                               runs_out, customers_total, import_id)
          SELECT %(org)s, geoid, month, customer_hours, peak_out, peak_at, runs_out, customers_total, %(imp)s
          FROM outage_stage
          ON CONFLICT (org_id, county_geoid, month) DO UPDATE
            SET customer_hours = EXCLUDED.customer_hours, peak_out = EXCLUDED.peak_out, peak_at = EXCLUDED.peak_at,
                runs_out = EXCLUDED.runs_out, customers_total = EXCLUDED.customers_total,
                import_id = EXCLUDED.import_id
            WHERE (o.customer_hours, o.peak_out, o.peak_at, o.runs_out, o.customers_total)
                  IS DISTINCT FROM (EXCLUDED.customer_hours, EXCLUDED.peak_out, EXCLUDED.peak_at, EXCLUDED.runs_out,
                                    EXCLUDED.customers_total)
          RETURNING (xmax = 0) AS inserted)
        SELECT count(*) FILTER (WHERE inserted) AS inserted, count(*) FILTER (WHERE NOT inserted) AS updated FROM up""",
                                   {"org": org_id, "imp": import_id})).fetchone()
    result.counts["inserted"], result.counts["updated"] = _get(up, "inserted", 0), _get(up, "updated", 1)
    result.counts["unchanged"] = len(keep) - result.counts["inserted"] - result.counts["updated"]
    await _analyze(conn, "outage_history")
    return result


async def load_mcc(conn, org_id, source, import_id, rows, m, full=False) -> Result:
    result = Result({"read": 0, "updated": 0, "unchanged": 0, "rejected": 0, "county_not_loaded": 0})
    good = _take(rows, result, "geoid")
    await conn.execute("CREATE TEMP TABLE mcc_stage (geoid text, customers int) ON COMMIT DROP")
    async with conn.cursor() as cur, cur.copy("COPY mcc_stage FROM STDIN") as cp:
        for d in good:
            await cp.write_row((d["geoid"], d["customers"]))
    result.counts["updated"] = (await conn.execute("""
        UPDATE app.public_county c SET customers_modeled = s.customers, import_id = %(imp)s, updated_at = now()
        FROM mcc_stage s WHERE c.org_id = %(org)s AND c.geoid = s.geoid
          AND c.customers_modeled IS DISTINCT FROM s.customers""", {"org": org_id, "imp": import_id})).rowcount
    matched = await (await conn.execute(
        "SELECT count(*) AS n FROM mcc_stage s JOIN app.public_county c ON c.org_id = %s AND c.geoid = s.geoid",
        (org_id,))).fetchone()
    result.counts["unchanged"] = _get(matched, "n", 0) - result.counts["updated"]
    result.counts["county_not_loaded"] = len(good) - _get(matched, "n", 0)
    await _analyze(conn, "public_county")
    return result


LOADERS = {"census_counties": load_counties, "census_blocks": load_blocks, "eia861": load_eia,
           "eaglei_outages": load_outages, "eaglei_customers": load_mcc}


def mapping_json(kind: str, states: list[str] | None, year: int | None) -> str:
    return json.dumps({"external_id": KINDS[kind][2], **({"states": states} if states else {}),
                       **({"year": year} if year else {})})


# ---- fetching (fieldvoice-admin public-data-fetch) -------------------------------------------------------------

TIGER = "https://www2.census.gov/geo/tiger"
EIA861 = "https://www.eia.gov/electricity/data/eia861"
#: The Census serves a plain generic name. EIA's CDN refused every custom User-Agent tried (403, 2026-12-23)
#: and serves Python's default, which is just as generic; so EIA gets that.
CENSUS_UA = "rscribe"
EIA_UA = None
FETCH_TIMEOUT_S = 60


def _download(url: str, dest: Path, ua: str | None) -> bool:
    """Saves url to dest; False on 404. Other failures raise."""
    import urllib.error
    import urllib.request

    from .weatherpull import opener

    req = urllib.request.Request(url, headers={"User-Agent": ua} if ua else {})
    try:
        with opener.open(req, timeout=FETCH_TIMEOUT_S) as r, open(dest, "wb") as f:
            while chunk := r.read(1 << 20):
                f.write(chunk)
    except urllib.error.HTTPError as e:
        if e.code == 404:
            return False
        raise
    return True


def fetch(states: list[str], dest: Path, now: date | None = None, get=_download) -> list[tuple[str, Path]]:
    """Downloads the newest county file, the 2020 blocks of each state and the newest EIA-861 zip into dest,
    in import order. What leaves the appliance: the file names, which name the states. EAGLE-I is not
    fetched (Globus needs a sign-in)."""
    state_prefixes(states)
    year = (now or date.today()).year
    out: list[tuple[str, Path]] = []
    for y in range(year, year - 5, -1):
        p = dest / f"tl_{y}_us_county.zip"
        if get(f"{TIGER}/TIGER{y}/COUNTY/{p.name}", p, CENSUS_UA):
            out.append(("census_counties", p))
            break
    else:
        raise MappingError("no TIGER/Line county file found for the last five years")
    for s in states:
        p = dest / f"tl_2020_{STATE_FIPS[s]}_tabblock20.zip"
        if not get(f"{TIGER}/TIGER2020/TABBLOCK20/{p.name}", p, CENSUS_UA):
            raise MappingError(f"no 2020 block file for {s}")
        out.append(("census_blocks", p))
    for y in range(year, year - 5, -1):
        p = dest / f"f861{y}.zip"
        if get(f"{EIA861}/zip/{p.name}", p, EIA_UA) or get(f"{EIA861}/archive/zip/{p.name}", p, EIA_UA):
            if zipfile.is_zipfile(p):
                out.append(("eia861", p))
                break
    else:
        raise MappingError("no EIA-861 zip found for the last five years")
    return out


# ---- map layers and the summary ----------------------------------------------------------------------------

BLOCK_ZOOM = 10   # counties below, blocks from here

#: Rscribe T7.33 tile layer `public_customer_estimate`: counties below zoom 10, blocks from 10 (points).
ESTIMATE_SQL = f"""
SELECT 'county' AS level, c.geoid, c.name, c.housing_units, c.population, c.customers_modeled,
       coalesce(c.customers_modeled, c.housing_units) AS estimate,
       CASE WHEN c.customers_modeled IS NOT NULL THEN 'eaglei_modeled'
            WHEN c.housing_units IS NOT NULL THEN 'housing_units' END AS basis,
       true AS public_estimate, c.geom
FROM app.public_county c
WHERE %(z)s < {BLOCK_ZOOM} AND {{box:c.geom}}
UNION ALL
SELECT 'block', b.geoid, NULL, b.housing_units, b.population, NULL,
       CASE WHEN c.customers_modeled IS NOT NULL AND c.housing_units > 0
            THEN round(b.housing_units * c.customers_modeled::numeric / c.housing_units)::int
            ELSE b.housing_units END,
       CASE WHEN c.customers_modeled IS NOT NULL AND c.housing_units > 0 THEN 'housing_scaled_to_modeled'
            ELSE 'housing_units' END,
       true, b.geom
FROM app.public_block b JOIN app.public_county c ON c.org_id = b.org_id AND c.geoid = b.county_geoid
WHERE %(z)s >= {BLOCK_ZOOM} AND {{box:b.geom}}"""

ESTIMATE_FIELDS = {"level": "string", "geoid": "string", "name": "string", "housing_units": "number",
                   "population": "number", "customers_modeled": "number", "estimate": "number", "basis": "string",
                   "public_estimate": "boolean"}

#: Rscribe T7.33 tile layer `outage_history`: each loaded county's EAGLE-I history over the 12 months up to
#: the newest month imported. `hours_per_customer` is customer-hours over the modelled customers (or the
#: file's own county total): a SAIDI-like figure, in hours, for the customers EAGLE-I covers.
HISTORY_SQL = """
WITH w AS (SELECT max(month) AS last FROM app.outage_history),
h AS (SELECT o.county_geoid, round(sum(o.customer_hours)::numeric, 1)::float8 AS customer_hours,
             max(o.peak_out) AS peak_out, (array_agg(o.peak_at ORDER BY o.peak_out DESC, o.month))[1] AS peak_at,
             (sum(o.runs_out) * 0.25)::float8 AS outage_hours, count(*)::int AS months, min(o.month) AS first,
             max(o.customers_total) AS customers_total
      FROM app.outage_history o, w
      WHERE o.month > w.last - interval '12 months'
      GROUP BY o.county_geoid)
SELECT c.geoid, c.name, h.customer_hours, h.peak_out,
       to_char(h.peak_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"') AS peak_at, h.outage_hours, h.months,
       to_char(h.first, 'YYYY-MM') AS from_month, to_char(w.last, 'YYYY-MM') AS to_month,
       CASE WHEN coalesce(c.customers_modeled, h.customers_total) > 0
            THEN round((h.customer_hours / coalesce(c.customers_modeled, h.customers_total))::numeric, 3)::float8
       END AS hours_per_customer,
       c.geom
FROM h CROSS JOIN w JOIN app.public_county c ON c.geoid = h.county_geoid
WHERE {box:c.geom}"""

HISTORY_FIELDS = {"geoid": "string", "name": "string", "customer_hours": "number", "peak_out": "number",
                  "peak_at": "string", "outage_hours": "number", "months": "number", "from_month": "string",
                  "to_month": "string", "hours_per_customer": "number"}


async def catalogue(conn) -> list[dict]:
    """The two `/layers` entries, group `public`, when anything is loaded."""
    c = await (await conn.execute(
        """SELECT count(*)::int AS n, max(vintage) AS vintage, count(customers_modeled)::int AS modeled,
                  max(updated_at) FILTER (WHERE customers_modeled IS NOT NULL) AS modeled_at
           FROM app.public_county""")).fetchone()
    b = await (await conn.execute("SELECT count(*)::int AS n, max(vintage) AS vintage FROM app.public_block")).fetchone()
    h = await (await conn.execute(
        """SELECT count(DISTINCT county_geoid)::int AS n, max(month) AS last FROM app.outage_history""")).fetchone()
    out = []
    if c["n"]:
        sources = [{"source": "census_counties", "as_of": f"{c['vintage']}-01-01", "count": c["n"]}]
        if b["n"]:
            sources.append({"source": "census_blocks", "as_of": f"{b['vintage']}-04-01", "count": b["n"]})
        if c["modeled"]:
            sources.append({"source": "eaglei_customers", "as_of": c["modeled_at"].date().isoformat(),
                            "count": c["modeled"]})
        out.append({"id": "public_customer_estimate", "title": "Customers, public estimate", "group": "public",
                    "kind": "estimate", "href": "/api/v1/tiles/public_customer_estimate/{z}/{x}/{y}.mvt",
                    "count": c["n"] + b["n"], "sources": sources,
                    "attribution": f"{ATTRIBUTION['census']}; {ATTRIBUTION['eaglei']}" if c["modeled"]
                    else ATTRIBUTION["census"]})
    if h["n"]:
        last = h["last"]
        out.append({"id": "outage_history", "title": "Outage history (EAGLE-I)", "group": "public",
                    "kind": "history", "href": "/api/v1/tiles/outage_history/{z}/{x}/{y}.mvt", "count": h["n"],
                    "sources": [{"source": "eaglei_outages", "as_of": last.isoformat(), "count": h["n"]}],
                    "attribution": ATTRIBUTION["eaglei"]})
    return out


async def summary(conn, cis: bool) -> dict:
    """What is loaded, and the EIA-861 utilities that serve the loaded counties, newest year."""
    c = await (await conn.execute(
        """SELECT count(*)::int AS n, max(vintage) AS vintage, array_agg(DISTINCT state ORDER BY state) AS states,
                  sum(housing_units)::bigint AS housing_units, sum(population)::bigint AS population,
                  sum(customers_modeled)::bigint AS customers_modeled, count(customers_modeled)::int AS modeled
           FROM app.public_county""")).fetchone()
    b = await (await conn.execute("SELECT count(*)::int AS n, max(vintage) AS vintage FROM app.public_block")).fetchone()
    year = (await (await conn.execute("SELECT max(year) AS y FROM app.eia_utility")).fetchone())["y"]
    utilities = []
    if year is not None:
        rows = await (await conn.execute(
            # MATERIALIZED: run once, whatever the planner thinks of the row counts (just after an import they
            # are stale and a nested loop re-ran this per utility row: 70 s for one state)
            """WITH served AS MATERIALIZED (
                 SELECT utility_number, state, array_agg(DISTINCT county_geoid ORDER BY county_geoid) AS counties
                 FROM app.eia_service_county WHERE year = %(y)s AND county_geoid IS NOT NULL
                 GROUP BY utility_number, state)
               SELECT u.utility_number, u.state, min(u.name) AS name, min(u.ownership) AS ownership,
                      jsonb_object_agg(u.part, jsonb_build_object('service_type', u.service_type,
                        'residential', u.residential, 'commercial', u.commercial, 'industrial', u.industrial,
                        'transportation', u.transportation, 'total', u.total)) AS parts,
                      min(s.counties) AS counties
               FROM app.eia_utility u
               JOIN served s ON s.utility_number = u.utility_number AND s.state = u.state
               WHERE u.year = %(y)s
               GROUP BY u.utility_number, u.state
               ORDER BY max(u.total) DESC NULLS LAST, u.utility_number LIMIT 200""", {"y": year})).fetchall()
        for r in rows:
            parts = r["parts"]
            # customers on the utility's wires: bundled (A), delivery only (C) and short form (S); energy-only
            # (B) and D customers are also counted by whoever delivers to them
            wires = sum((parts.get(p) or {}).get("total") or 0 for p in ("A", "C", "S"))
            utilities.append({"utility_number": r["utility_number"], "name": r["name"], "state": r["state"],
                              "ownership": r["ownership"], "customers": wires, "parts": parts,
                              "counties": r["counties"] or []})
    h = await (await conn.execute(
        """SELECT count(DISTINCT county_geoid)::int AS counties, min(month) AS first, max(month) AS last,
                  round(sum(customer_hours)::numeric, 1)::float8 AS customer_hours FROM app.outage_history""")).fetchone()
    out = {"public_estimate": True,
           "counties": {"count": c["n"], "vintage": c["vintage"], "states": c["states"] or [],
                        "housing_units": c["housing_units"], "population": c["population"],
                        "customers_modeled": c["customers_modeled"], "modeled_counties": c["modeled"]},
           "blocks": {"count": b["n"], "vintage": b["vintage"]},
           "eia": {"year": year, "utilities": utilities},
           "outage_history": {"counties": h["counties"], "from_month": h["first"].isoformat() if h["first"] else None,
                              "to_month": h["last"].isoformat() if h["last"] else None,
                              "customer_hours": h["customer_hours"]},
           "attribution": ATTRIBUTION}
    if cis:
        r = await (await conn.execute("SELECT sum(customers)::bigint AS n, max(as_of) AS as_of FROM app.customer_count")
                   ).fetchone()
        out["cis"] = {"customers": r["n"], "as_of": r["as_of"].isoformat() if r["as_of"] else None}
    return out


router = APIRouter(tags=["layers"])


@router.get("/public-data", operation_id="getPublicData")
async def get_public_data(request: Request, p: Principal = Depends(permit("layer.read"))):
    """Public customer estimates and outage history loaded for this org (T7.33): counts, vintages, the
    EIA-861 utilities serving the loaded counties, and, for those who may read them, the utility's own
    CIS customer total beside them. Public estimates only: never the utility's own figures."""
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        return await summary(conn, allows(p.roles, "customer_count.read"))
