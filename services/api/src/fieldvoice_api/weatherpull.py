"""Weather pull (Rscribe T7.32): NWS alerts and observations, IEM Local Storm Reports, every 5 minutes.

Off unless the org turns the setting `weather_pull` on and says what to pull (`PUT /weather-pull`): the NWS
areas (two-letter state or marine codes) and, optionally, observation stations. Three pulls, each its own
weather layer (`weather_layer.pull`):

* `nws_alerts`: `api.weather.gov/alerts/active?area=…`. An alert without a polygon names NWS zones; their
  outlines are fetched once (`/zones/…`) and kept in `app.nws_zone` (per org, like every table). An alert whose zones can't be had is
  left out of the layer and counted in the status.
* `nws_observations`: `/stations/{id}/observations/latest` for each configured station, one point each.
* `iem_lsr`: the Iowa Environmental Mesonet's Local Storm Reports for those states, the last 24 hours
  (`/geojson/lsr.geojson?states=…&hours=24`).

Both services are free and need no key (checked 2026-12-23). NWS: "A User Agent is required to identify your
application. This string can be anything"; its rate limit is not public and it suggests no more than one
request every 30 seconds for alerts, which 5 minutes is well inside. IEM: "free to use these services for
any lawful purpose (including commercial…)", as-is. The User-Agent is `Rscribe appliance` and nothing else:
no customer, utility or contact. The requests name only the areas and stations configured, public places.

A pull that brings back the same content as the current version writes nothing. A changed one adds a new
version and retires the old one, which stays readable by id: the archive (NWS keeps alerts seven days).
Nothing active (no alerts) retires the current version without a new one. New alerts (an NWS id the
previous version didn't have) become feed items (T7.14).

When a pull fails the last copy stays on the map: the status per pull (`GET /weather-pull`: last attempt,
last success, the error) and each layer's `issued_at` (`as_of` in `/layers`) tell the console how old it
is. Manual upload (`POST /weather-layers`) works throughout.
"""

from __future__ import annotations

import asyncio
import hashlib
import http.client
import json
import logging
import re
import socket
import urllib.error
import urllib.parse
import urllib.request
from datetime import UTC, datetime
from typing import Annotated, Any, Callable

from fastapi import APIRouter, Depends, Request
from psycopg.types.json import Jsonb
from pydantic import Field

from . import audit, config, feed, jobqueue
from .access import permit
from .db import Principal
from .faults import _Closed, parse
from .layers import check_features
from .sessions import read_json

log = logging.getLogger(__name__)
router = APIRouter(tags=["layers"])

NWS = "https://api.weather.gov"
IEM_LSR = "https://mesonet.agron.iastate.edu/geojson/lsr.geojson"
USER_AGENT = "Rscribe appliance"
TIMEOUT_S = 20
#: Zone outlines fetched in one pull at most; the rest wait for the next pull (5 min later).
ZONES_PER_PULL = 40
LSR_HOURS = 24
PULLS = ("nws_alerts", "nws_observations", "iem_lsr")
TITLES = {"nws_alerts": ("NWS alerts", "nws_alert", "National Weather Service"),
          "nws_observations": ("Weather observations", "observation", "National Weather Service"),
          "iem_lsr": ("Local storm reports", "storm_report", "NWS Local Storm Reports (Iowa Environmental Mesonet)")}
AREA = re.compile(r"^[A-Z]{2}$")
STATION = re.compile(r"^[A-Z0-9]{3,5}$")
ZONE_URL = re.compile(r"^https://api\.weather\.gov/zones/(forecast|county|fire|marine|offshore|coastal)/"
                      r"([A-Z]{2}[CZ][0-9]{3})$")
#: NWS severity → feed severity.
SEVERITY = {"Extreme": "critical", "Severe": "high", "Moderate": "medium", "Minor": "low"}
ALERT_PROPS = ("id", "event", "headline", "severity", "urgency", "certainty", "status", "messageType", "sent",
               "effective", "onset", "expires", "ends", "areaDesc", "senderName")
#: `magnitude` comes as a string ("58", or "" when the report has none); `l` (a raw record) is left behind.
LSR_PROPS = ("valid", "type", "typetext", "magnitude", "unit", "qualifier", "city", "county", "state", "source",
             "remark", "wfo")


class PullError(Exception):
    """A pull failed; the message goes to the status as it is (no response bodies, which can be long)."""


# ---- fetching -----------------------------------------------------------------------------------------------

Fetch = Callable[[str], Any]   # url → parsed JSON; raises PullError


def v4_first(infos: list) -> list:
    """getaddrinfo results, IPv4 first. Measured 2026-12-23: over a network whose IPv6 route is broken,
    mesonet.agron.iastate.edu hangs on IPv6 until the timeout while IPv4 answers in 0.2 s; urllib tries
    IPv6 first and gives up. Many utility networks are IPv4-only anyway."""
    return sorted(infos, key=lambda i: i[0] != socket.AF_INET)


class _V4FirstHTTPS(http.client.HTTPSConnection):
    def connect(self) -> None:
        err: OSError | None = None
        for family, kind, proto, _, addr in v4_first(socket.getaddrinfo(self.host, self.port, type=socket.SOCK_STREAM)):
            sock = socket.socket(family, kind, proto)
            sock.settimeout(self.timeout)
            try:
                sock.connect(addr)
            except OSError as e:
                sock.close()
                err = e
                continue
            self.sock = self._context.wrap_socket(sock, server_hostname=self.host)
            return
        raise err or OSError(f"no address for {self.host}")


class _V4FirstHandler(urllib.request.HTTPSHandler):
    def https_open(self, req):
        return self.do_open(_V4FirstHTTPS, req, context=self._context)


_opener = urllib.request.build_opener(_V4FirstHandler())


def fetch_json(url: str) -> Any:
    """GET a JSON document with the generic User-Agent; 404 → None. Runs in a thread (urllib)."""
    req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT, "Accept": "application/geo+json"})
    try:
        with _opener.open(req, timeout=TIMEOUT_S) as r:
            return json.loads(r.read(32 * 1024 * 1024))
    except urllib.error.HTTPError as e:
        if e.code == 404:
            return None
        raise PullError(f"{urllib.parse.urlsplit(url).netloc} answered {e.code}") from None
    except (urllib.error.URLError, TimeoutError, OSError) as e:
        raise PullError(f"cannot reach {urllib.parse.urlsplit(url).netloc}: {getattr(e, 'reason', e)}") from None
    except ValueError:
        raise PullError(f"{urllib.parse.urlsplit(url).netloc} sent something that isn't JSON") from None


def _scalar(v: Any) -> Any:
    if v is None or isinstance(v, (bool, int, float)):
        return v
    return str(v)[:500]


def _measure(v: Any) -> float | None:
    """An NWS quantity ({"value": …, "unitCode": …}) to its number."""
    if isinstance(v, dict) and isinstance(v.get("value"), (int, float)) and not isinstance(v.get("value"), bool):
        return round(float(v["value"]), 2)
    return None


def alert_features(doc: Any, zones: dict[str, dict]) -> tuple[list[dict], list[str]]:
    """The alerts as layer features, and the zones still needed for alerts that came without a polygon."""
    out, wanted = [], []
    for f in (doc or {}).get("features") or []:
        p = f.get("properties") or {}
        props = {k: _scalar(p.get(k)) for k in ALERT_PROPS}
        props["id"] = props["id"] or f.get("id")
        if not props["id"]:
            continue
        geom = f.get("geometry")
        if not geom:
            ids = [m.group(2) for u in p.get("affectedZones") or [] if (m := ZONE_URL.match(str(u)))]
            have = [zones[z] for z in ids if z in zones]
            wanted += [u for u in p.get("affectedZones") or [] if (m := ZONE_URL.match(str(u))) and m.group(2) not in zones]
            if not ids or len(have) < len(ids):
                continue
            geom = _union(have)
            props["zones"] = ",".join(ids)[:500]
        out.append({"geometry": geom, "properties": props})
    return out, list(dict.fromkeys(wanted))


def _union(geoms: list[dict]) -> dict:
    """Zone outlines as one MultiPolygon (each is a Polygon or MultiPolygon)."""
    polys: list = []
    for g in geoms:
        if g["type"] == "Polygon":
            polys.append(g["coordinates"])
        elif g["type"] == "MultiPolygon":
            polys += g["coordinates"]
    return {"type": "MultiPolygon", "coordinates": polys}


def observation_feature(station: str, doc: Any) -> dict | None:
    if not doc or not isinstance(doc.get("geometry"), dict):
        return None
    p = doc.get("properties") or {}
    return {"geometry": doc["geometry"], "properties": {
        "station": station, "observed_at": _scalar(p.get("timestamp")), "text": _scalar(p.get("textDescription")),
        "temperature_c": _measure(p.get("temperature")), "wind_speed_kmh": _measure(p.get("windSpeed")),
        "wind_gust_kmh": _measure(p.get("windGust")), "wind_direction_deg": _measure(p.get("windDirection")),
        "precipitation_3h_mm": _measure(p.get("precipitationLast3Hours"))}}


def lsr_features(doc: Any) -> list[dict]:
    out = []
    for f in (doc or {}).get("features") or []:
        if not isinstance(f.get("geometry"), dict):
            continue
        p = f.get("properties") or {}
        out.append({"geometry": f["geometry"], "properties": {k: _scalar(p.get(k)) for k in LSR_PROPS}})
    return out


def _lsr_url(areas: list[str]) -> str:
    return IEM_LSR + "?" + urllib.parse.urlencode({"states": ",".join(areas), "hours": LSR_HOURS})


# ---- writing ------------------------------------------------------------------------------------------------


def digest(features: list[dict]) -> str:
    """What a version holds, independent of order (alerts may come back in any order)."""
    rows = sorted(json.dumps(f, sort_keys=True, separators=(",", ":")) for f in features)
    return hashlib.sha256("\n".join(rows).encode()).hexdigest()


async def current(conn, pull: str):
    return await (await conn.execute(
        """SELECT id, content_sha256 FROM app.weather_layer WHERE pull = %s AND retired_at IS NULL
           ORDER BY created_at DESC LIMIT 1""", (pull,))).fetchone()


async def write_version(conn, org_id: Any, pull: str, features: list[dict], now: datetime) -> dict | None:
    """Adds a version if the content changed; retires the one before. Returns the new layer row, or None."""
    from .layers import LAYER_COLS

    features = check_features({"type": "FeatureCollection",
                               "features": [{"type": "Feature", **f} for f in features]}) if features else []
    sha = digest(features) if features else None
    prev = await current(conn, pull)
    if prev is not None and prev["content_sha256"] == sha:
        return None
    if prev is None and not features:
        return None
    if prev is not None:
        await conn.execute("UPDATE app.weather_layer SET retired_at = now() WHERE id = %s", (prev["id"],))
    if not features:
        return None
    # A feature PostGIS finds invalid (a self-touching zone outline) is made valid rather than dropped.
    name, kind, source = TITLES[pull]
    row = await (await conn.execute(
        f"""INSERT INTO app.weather_layer (org_id, name, kind, source, issued_at, feature_count, pull, content_sha256)
            VALUES (%s, %s, %s, %s, %s, %s, %s, %s) RETURNING {LAYER_COLS}""",
        (org_id, name, kind, source, now, len(features), pull, sha))).fetchone()
    await conn.execute(
        """INSERT INTO app.weather_feature (org_id, layer_id, n, geom, properties)
           SELECT %s, %s, f.n - 1, ST_MakeValid(ST_GeomFromGeoJSON(f.g -> 'geometry'))::geography, f.g -> 'properties'
           FROM jsonb_array_elements(%s::jsonb) WITH ORDINALITY f(g, n)""",
        (org_id, row["id"], Jsonb(features)))
    return row


async def _alert_ids(conn, layer_id: str | None) -> set[str]:
    if layer_id is None:
        return set()
    return {r["i"] for r in await (await conn.execute(
        "SELECT properties ->> 'id' AS i FROM app.weather_feature WHERE layer_id = %s", (layer_id,))).fetchall()}


async def announce_new_alerts(conn, org_id: Any, before: set[str], layer: dict, features: list[dict]) -> int:
    n = 0
    for i, f in enumerate(features):
        p = f["properties"]
        if p["id"] in before:
            continue
        box = await (await conn.execute(
            "SELECT ST_AsGeoJSON(ST_Envelope(geom::geometry), 7) AS g FROM app.weather_feature "
            "WHERE layer_id = %s AND n = %s", (layer["id"], i))).fetchone()
        await feed.add(conn, org_id, "weather_alert", p.get("headline") or p.get("event") or "Weather alert",
                       severity=SEVERITY.get(p.get("severity") or "", "info"),
                       geometry=box["g"] if box else None, refs={"weather_layer_id": layer["id"]},
                       body={"kind": "nws_alert", "source": "National Weather Service", "event": p.get("event"),
                             "nws_id": p["id"], "urgency": p.get("urgency"), "certainty": p.get("certainty"),
                             "valid_from": p.get("onset") or p.get("effective"),
                             "valid_to": p.get("ends") or p.get("expires")})
        n += 1
    return n


# ---- the job ------------------------------------------------------------------------------------------------


async def wanted(conn, org_id: Any) -> dict | None:
    """The org's pull configuration if the setting is on and something is configured."""
    if not config.merge(await config.layers_for(conn, org_id)).settings["weather_pull"]:
        return None
    row = await (await conn.execute("SELECT nws_areas, stations, status FROM app.weather_pull_config")).fetchone()
    return dict(row) if row and (row["nws_areas"] or row["stations"]) else None


async def pull_org(db, org_id: str, fetch: Fetch = fetch_json, now: datetime | None = None) -> dict[str, dict]:
    """One org's pulls. Fetches outside any transaction; each pull's result is written in its own."""
    now = now or datetime.now(UTC).replace(microsecond=0)
    async with db.tx(org_id) as conn:
        cfg = await wanted(conn, org_id)
        if cfg is None:
            return {}
        zones = {r["id"]: r["g"] for r in await (await conn.execute(
            "SELECT id, ST_AsGeoJSON(geom, 6)::jsonb AS g FROM app.nws_zone")).fetchall()}
    areas, stations = cfg["nws_areas"], cfg["stations"]
    status: dict[str, dict] = {}

    async def get(url):
        return await asyncio.to_thread(fetch, url)

    async def run(pull: str, work):
        # A failure keeps the last success's time and counts: the copy on the map is that one.
        st = {**(cfg["status"].get(pull) or {}), "attempt_at": now.isoformat()}
        try:
            features, extra = await work()
            async with db.tx(org_id) as conn:
                before = await _alert_ids(conn, (await current(conn, pull) or {}).get("id")) \
                    if pull == "nws_alerts" else set()
                row = await write_version(conn, org_id, pull, features, now)
                if row is not None and pull == "nws_alerts":
                    st["announced"] = await announce_new_alerts(conn, org_id, before, row, features)
            st |= {"ok_at": now.isoformat(), "error": None, "features": len(features),
                   "changed": row is not None} | extra
        except PullError as e:
            st["error"] = str(e)
        except Exception as e:     # a malformed answer: keep the last copy, say so
            log.exception("weather pull %s for %s failed", pull, org_id)
            st["error"] = f"{type(e).__name__}: {str(e)[:200]}"
        status[pull] = st

    async def alerts():
        doc = await get(f"{NWS}/alerts/active?" + urllib.parse.urlencode({"area": ",".join(areas)}))
        feats, need = alert_features(doc, zones)
        fetched = 0
        for url in need[:ZONES_PER_PULL]:
            z = await get(url)
            m = ZONE_URL.match(url)
            if z and isinstance(z.get("geometry"), dict) and z["geometry"].get("type") in ("Polygon", "MultiPolygon"):
                async with db.tx(org_id) as conn:
                    await conn.execute(
                        """INSERT INTO app.nws_zone (org_id, id, name, geom) VALUES (%s, %s, %s,
                               ST_MakeValid(ST_GeomFromGeoJSON(%s))::geography)
                           ON CONFLICT (org_id, id) DO UPDATE SET name = EXCLUDED.name, geom = EXCLUDED.geom,
                                                         fetched_at = now()""",
                        (org_id, m.group(2), _scalar((z.get("properties") or {}).get("name")), json.dumps(z["geometry"])))
                zones[m.group(2)] = z["geometry"]
                fetched += 1
        if fetched:
            feats, need = alert_features(doc, zones)
        total = len((doc or {}).get("features") or [])
        return feats, {"zones_fetched": fetched, "left_out": total - len(feats)}

    async def observations():
        feats = []
        for s in stations:
            f = observation_feature(s, await get(f"{NWS}/stations/{s}/observations/latest"))
            if f:
                feats.append(f)
        return feats, {}

    async def lsr():
        return lsr_features(await get(_lsr_url(areas))), {}

    if areas:
        await run("nws_alerts", alerts)
    if stations:
        await run("nws_observations", observations)
    if areas:
        await run("iem_lsr", lsr)
    async with db.tx(org_id) as conn:
        await conn.execute(
            """UPDATE app.weather_pull_config SET status = status || %s""", (Jsonb(status),))
    return status


@jobqueue.tasks.periodic(cron="*/5 * * * *", periodic_id="weather_pull")
@jobqueue.tasks.task(name="weather_pull_all", queue="maint")
async def weather_pull_all(timestamp: int) -> None:
    from .anchoring import _fan_out

    await _fan_out("fv:weather_pull", lambda o: {"org_id": o}, lambda o: f"weather-pull:{o}:{timestamp}")


@jobqueue.tasks.task(name="weather_pull", queue="maint")
async def weather_pull(org_id: str) -> None:
    await pull_org(jobqueue.resources().db, org_id)


# ---- configuration ------------------------------------------------------------------------------------------


class PullBody(_Closed):
    nws_areas: Annotated[list[Annotated[str, Field(pattern=AREA.pattern)]], Field(max_length=20)] = []
    stations: Annotated[list[Annotated[str, Field(pattern=STATION.pattern)]], Field(max_length=50)] = []


async def _view(conn) -> dict:
    row = await (await conn.execute(
        "SELECT nws_areas, stations, status, updated_by, updated_at FROM app.weather_pull_config")).fetchone()
    return {"nws_areas": row["nws_areas"] if row else [], "stations": row["stations"] if row else [],
            "status": {k: (row["status"] if row else {}).get(k) for k in PULLS},
            "updated_by": str(row["updated_by"]) if row and row["updated_by"] else None,
            "updated_at": row["updated_at"].isoformat() if row else None,
            "hosts": ["api.weather.gov", "mesonet.agron.iastate.edu"]}


@router.get("/weather-pull", operation_id="getWeatherPull")
async def get_weather_pull(request: Request, p: Principal = Depends(permit("weather.read"))):
    """What is pulled, whether the org setting is on, and how each pull last went."""
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        view = await _view(conn)
        view["enabled"] = bool(config.merge(await config.layers_for(conn, p.org_id)).settings["weather_pull"])
    return view


@router.put("/weather-pull", operation_id="putWeatherPull")
async def put_weather_pull(request: Request, p: Principal = Depends(permit("weather.import"))):
    """Sets the NWS areas and stations to pull. The pull itself runs only with the org setting `weather_pull`
    on (signed configuration, like every org setting)."""
    body: PullBody = parse(PullBody, await read_json(request, 16 * 1024))
    areas, stations = list(dict.fromkeys(body.nws_areas)), list(dict.fromkeys(body.stations))
    async with request.app.state.db.as_principal(p, request.state.request_id) as conn:
        await conn.execute(
            """INSERT INTO app.weather_pull_config (org_id, nws_areas, stations, updated_by) VALUES (%s, %s, %s, %s)
               ON CONFLICT (org_id) DO UPDATE SET nws_areas = EXCLUDED.nws_areas, stations = EXCLUDED.stations,
                                                 updated_by = EXCLUDED.updated_by, updated_at = now()""",
            (p.org_id, areas, stations, p.user_id))
        await audit.record(conn, p.org_id, str(p.user_id), "weather.pull_configured", "weather_pull",
                           {"nws_areas": areas, "stations": stations}, request.state.request_id)
        view = await _view(conn)
        view["enabled"] = bool(config.merge(await config.layers_for(conn, p.org_id)).settings["weather_pull"])
    return view
