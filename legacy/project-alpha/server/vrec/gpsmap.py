"""Turns Project Alpha's GPS logs into map files.

alpha/recordings/<day>/alpha1_GPS-YYYYMMDD-MT.csv  ->  alpha/maps/<day>/
(also logs pulled over USB into alpha/gps-live/<day>/, and IST-named logs from before the switch)
    track.kml      Google Earth (double-click), Google My Maps (Import)
    track.gpx      OsmAnd, Organic Maps, QGIS, gpx.studio, Garmin and most GPS apps
    track.geojson  QGIS, geojson.io, uMap, most web maps
    map.html       open in a browser: OpenStreetMap with the track and recording starts

Only rows with a fix are mapped. Each recording that day is pinned where it started, using the
position the device wrote into the WAV (its ICMT tag); recordings without one fall back to the
nearest logged point. A day with recordings but no GPS log yet (it is uploaded after midnight)
still gets a map of the recording pins. Days and times are in the device's time zone; a day's map takes the
points from every log that covers it, so logs crossing midnight are split correctly.
"""

import csv
import html
import json
import re
import struct
from datetime import datetime
from pathlib import Path

from . import localtime as lt

WAV_GPS = re.compile(r"GPS (-?\d+\.\d+),(-?\d+\.\d+) hdop ([\d.]+) age (\d+)s")


def wav_info(wav: Path) -> tuple[dict | None, float]:
    """(position from the WAV's ICMT tag or None, length in seconds)."""
    b = wav.read_bytes()
    seconds = 0.0
    fmt = b.find(b"fmt ")
    data = b.find(b"data")
    if fmt >= 0 and data >= 0:
        byte_rate = struct.unpack("<I", b[fmt + 16:fmt + 20])[0]
        seconds = struct.unpack("<I", b[data + 4:data + 8])[0] / max(byte_rate, 1)
    i = b.find(b"ICMT")
    if i < 0:
        return None, seconds
    n = struct.unpack("<I", b[i + 4:i + 8])[0]
    m = WAV_GPS.search(b[i + 8:i + 8 + n].decode(errors="replace"))
    if not m:
        return None, seconds
    return {"lat": float(m[1]), "lon": float(m[2]), "hdop": m[3], "age_s": int(m[4])}, seconds


def read_points(csv_files: list[Path], day: str | None = None) -> list[dict]:
    """Fixed points from the logs, once each, in time order; only those on `day` (device time zone) if given."""
    seen = {}
    for f in csv_files:
        with open(f, newline="") as fh:
            for r in csv.DictReader(fh):
                if r.get("fix") != "1" or not r.get("latitude") or r["time_utc"] in seen:
                    continue
                t = lt.local(r["time_utc"])
                if day and t.strftime("%Y-%m-%d") != day:
                    continue
                seen[r["time_utc"]] = {
                    "time_local": t.isoformat(), "label": f"{t:%H:%M:%S} {t.tzname()}", "time_utc": r["time_utc"],
                    "lat": float(r["latitude"]), "lon": float(r["longitude"]),
                    "alt": float(r["altitude_m"] or 0), "hdop": r.get("accuracy_hdop", ""),
                    "sats": r.get("sats_used", ""), "recording": r.get("recording") == "1",
                }
    return sorted(seen.values(), key=lambda p: p["time_utc"])


def recording_marks(day_dir: Path, points: list[dict]) -> list[dict]:
    """Where each recording started: the position stored in the WAV, else the nearest GPS point."""
    marks = []
    times = [datetime.fromisoformat(p["time_local"]) for p in points]
    for wav in sorted(day_dir.glob("*.wav")):
        start = lt.file_start(wav.name)
        if not start:
            continue
        start_tz = lt.local(start)
        pos, seconds = wav_info(wav)
        mark = {"name": wav.name, "start": f"{start_tz:%H:%M:%S} {start_tz.tzname()}", "seconds": round(seconds, 1),
                "time_utc": "", "alt": 0.0}
        if points:
            i = min(range(len(times)), key=lambda k: abs((times[k] - start_tz).total_seconds()))
            near = points[i]
            mark |= {"time_utc": near["time_utc"], "alt": near["alt"]}
        if pos:
            mark |= {"lat": pos["lat"], "lon": pos["lon"], "where": f"stored in recording (HDOP {pos['hdop']})"}
        elif points:
            gap = int(abs((times[i] - start_tz).total_seconds()))
            mark |= {"lat": near["lat"], "lon": near["lon"], "where": f"nearest log point, {gap} s away"}
        else:
            print(f"  {wav.name}: no position in the recording and no GPS log; not pinned")
            continue
        marks.append(mark)
    return marks


def write_kml(path: Path, title: str, points: list[dict], marks: list[dict]) -> None:
    coords = " ".join(f"{p['lon']:.7f},{p['lat']:.7f},{p['alt']:.1f}" for p in points)
    when = "".join(f"<when>{p['time_utc']}</when>" for p in points)
    gx = "".join(f"<gx:coord>{p['lon']:.7f} {p['lat']:.7f} {p['alt']:.1f}</gx:coord>" for p in points)
    pins = "".join(
        f"<Placemark><name>{html.escape(m['start'])} recording</name>"
        f"<description>{html.escape(m['name'])}, {m['seconds']} s; position {html.escape(m['where'])}</description>"
        f"<styleUrl>#rec</styleUrl><Point><coordinates>{m['lon']:.7f},{m['lat']:.7f},{m['alt']:.1f}"
        f"</coordinates></Point></Placemark>" for m in marks)
    track = (f"<Placemark><name>Track</name><styleUrl>#line</styleUrl><LineString><tessellate>1</tessellate>"
             f"<coordinates>{coords}</coordinates></LineString></Placemark>"
             f"<Placemark><name>Track over time</name><styleUrl>#line</styleUrl><gx:Track>{when}{gx}</gx:Track>"
             f"</Placemark>") if len(points) > 1 else ""
    path.write_text(f"""<?xml version="1.0" encoding="UTF-8"?>
<kml xmlns="http://www.opengis.net/kml/2.2" xmlns:gx="http://www.google.com/kml/ext/2.2">
<Document><name>{html.escape(title)}</name>
<Style id="line"><LineStyle><color>ff0066ff</color><width>4</width></LineStyle></Style>
<Style id="rec"><IconStyle><color>ff0000ff</color><scale>1.1</scale></IconStyle></Style>
{track}
<Folder><name>Recordings</name>{pins}</Folder>
</Document></kml>
""")


def write_gpx(path: Path, title: str, points: list[dict], marks: list[dict]) -> None:
    wpts = "".join(f'<wpt lat="{m["lat"]:.7f}" lon="{m["lon"]:.7f}">' + (f'<time>{m["time_utc"]}</time>' if m["time_utc"] else '') +
                   f'<name>{html.escape(m["start"])} recording</name><desc>{html.escape(m["name"])}</desc></wpt>\n'
                   for m in marks)
    trkpts = "".join(f'<trkpt lat="{p["lat"]:.7f}" lon="{p["lon"]:.7f}"><ele>{p["alt"]:.1f}</ele>'
                     f'<time>{p["time_utc"]}</time><sat>{p["sats"]}</sat><hdop>{p["hdop"]}</hdop></trkpt>\n'
                     for p in points)
    path.write_text(f"""<?xml version="1.0" encoding="UTF-8"?>
<gpx version="1.1" creator="Project Alpha" xmlns="http://www.topografix.com/GPX/1/1">
<metadata><name>{html.escape(title)}</name></metadata>
{wpts}<trk><name>{html.escape(title)}</name><trkseg>
{trkpts}</trkseg></trk></gpx>
""")


def write_geojson(path: Path, title: str, points: list[dict], marks: list[dict]) -> None:
    features = [{"type": "Feature", "properties": {"name": title, "times": [p["time_local"] for p in points]},
                 "geometry": {"type": "LineString", "coordinates": [[p["lon"], p["lat"], p["alt"]] for p in points]}}
                ] if len(points) > 1 else []
    features += [{"type": "Feature", "properties": {"name": f"{m['start']} recording", "file": m["name"], "seconds": m["seconds"], "position": m["where"]},
                  "geometry": {"type": "Point", "coordinates": [m["lon"], m["lat"], m["alt"]]}} for m in marks]
    path.write_text(json.dumps({"type": "FeatureCollection", "features": features}, indent=1))


def write_html(path: Path, title: str, points: list[dict], marks: list[dict]) -> None:
    data = json.dumps({"track": [[p["lat"], p["lon"], p["label"], p["hdop"], p["sats"]] for p in points],
                       "marks": [[m["lat"], m["lon"], m["start"], m["name"], m["seconds"], m["where"]] for m in marks]})
    note = "" if points else "<br><i>GPS track not uploaded yet: pins only</i>"
    path.write_text(f"""<!doctype html>
<html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>{html.escape(title)}</title>
<link rel="stylesheet" href="https://unpkg.com/leaflet@1.9.4/dist/leaflet.css">
<script src="https://unpkg.com/leaflet@1.9.4/dist/leaflet.js"></script>
<style>html,body,#map{{height:100%;margin:0}} .info{{position:absolute;z-index:1000;top:10px;right:10px;
background:#fff;padding:8px 12px;border-radius:6px;font:14px system-ui;box-shadow:0 1px 4px #0004}}</style>
</head><body><div id="map"></div><div class="info">{html.escape(title)}<br>{len(points)} points,
{len(marks)} recordings{note}</div><script>
const d = {data};
const map = L.map('map');
L.tileLayer('https://tile.openstreetmap.org/{{z}}/{{x}}/{{y}}.png', {{maxZoom: 19,
  attribution: '&copy; OpenStreetMap contributors'}}).addTo(map);
const line = L.polyline(d.track.map(p => [p[0], p[1]]), {{color: '#e65100', weight: 4}}).addTo(map);
d.track.forEach(p => L.circleMarker([p[0], p[1]], {{radius: 3, color: '#e65100'}})
  .bindTooltip(p[2] + ' · HDOP ' + p[3] + ' · ' + p[4] + ' sats').addTo(map));
d.marks.forEach(m => L.marker([m[0], m[1]]).bindTooltip(m[2], {{permanent: true, direction: 'top', offset: [-15, -12]}})
  .bindPopup('<b>' + m[2] + ' recording</b><br>' + m[3] + '<br>' + m[4] + ' s · position ' + m[5]).addTo(map));
const all = d.track.map(p => [p[0], p[1]]).concat(d.marks.map(m => [m[0], m[1]]));
if (all.length > 1) map.fitBounds(L.latLngBounds(all), {{padding: [40, 40], maxZoom: 18}});
else if (all.length) map.setView(all[0], 17);
</script></body></html>
""")


def make_maps(cfg, day: str | None = None) -> None:
    root = cfg.fetch_dest
    live = root.parent / "gps-live"  # logs pulled over USB before the device uploads them
    out_root = root.parent / "maps"
    folders = lambda base: {p.name for p in base.glob("20??-??-??") if p.is_dir()}  # noqa: E731
    days = [day] if day else sorted(folders(root) | folders(live))
    for d in days:
        day_dir = root / d
        logs = [f for n in lt.neighbours(d) for base in (root, live) for f in sorted((base / n).glob("*GPS-*.csv"))]
        points = read_points(logs, d)
        marks = recording_marks(day_dir, points) if day_dir.is_dir() else []
        if not points and not marks:
            continue
        out = out_root / d
        out.mkdir(parents=True, exist_ok=True)
        title = f"Project Alpha {d} ({lt.zone_name()})"
        write_kml(out / "track.kml", title, points, marks)
        write_gpx(out / "track.gpx", title, points, marks)
        write_geojson(out / "track.geojson", title, points, marks)
        write_html(out / "map.html", title, points, marks)
        span = f", {points[0]['label']} to {points[-1]['label']}" if points else " (no GPS log yet)"
        print(f"{d}: {len(points)} points{span}, {len(marks)} recordings -> {out}")
