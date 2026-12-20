"""The drive test's host side: the car's GPS, the dispatcher, and the server-side checks.

The phone test (capture-sdk e2e/DriveEndToEndTest) drives it over HTTP on 127.0.0.1:8099, which
`adb reverse tcp:8099 tcp:8099` makes the phone's localhost:8099:

  POST /setup {sub, device_id}       storm event (a drill), a crew with the worker in it, a patrol zone over
                                     the route, the route's spans in the asset register; the car to the yard
  POST /drive {leg}                  play a leg of route.LEGS as 1 Hz fixes (returns at once)
  GET  /status                       where the car is, whether a leg is playing
  POST /dispatch/crew-alert {...}    the dispatcher reports a roadblock (default: ahead on the way out)
  POST /dispatch/work-order {flag_id} the dispatcher gives the fault to the worker's crew
  GET  /check/trail                  the phone's trail as the server stored it (count, speeds, tiers, ...)
  GET  /check/faults                 the faults filed since setup, and fast-path audit records
  GET  /check/coverage               the patrol zone's coverage, overall and per street
  POST /report {...}                 the phone's measurements, written to --report

Fixes go to the emulator through its console (`adb emu geo fix LON LAT ALT SATS KNOTS`) once a second,
whether the car moves or not, so the phone always has a fresh fix. The emulator's console takes speed
but not heading: heading on the phone stays 0 (a limit of the emulator, reported as such).

Run (tools/e2e-drive.sh does all of this):
    deploy/dev-cli.sh on
    uv run --project services/api python apps/android/tools/drive/controller.py --report out.json
"""

from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
import threading
import time
import traceback
import uuid
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any

sys.path.insert(0, str(Path(__file__).parent))
import route  # noqa: E402
from api import ApiError, Console, read_env  # noqa: E402

REPO = Path(__file__).resolve().parents[4]
SOURCE = "drive_test"
ALT_M = 230.0
SATS = 9


class Car:
    """The emulator's GPS: a feeder thread sends the current sample every second; a leg replaces it."""

    def __init__(self, adb: list[str]) -> None:
        self.adb = adb
        self.lock = threading.Lock()
        self.sample = route.Sample(route.DEPOT[0], route.DEPOT[1], 0.0, 90.0)
        self.leg: str | None = None
        self.index, self.total = 0, 0
        self.sent, self.errors = 0, 0
        self.legs_done: list[str] = []
        threading.Thread(target=self._feed, daemon=True).start()

    def place(self, lonlat: route.LonLat) -> None:
        with self.lock:
            self.sample = route.Sample(lonlat[0], lonlat[1], 0.0, self.sample.bearing_deg)

    def play(self, name: str) -> dict[str, Any]:
        samples = route.leg(name)
        with self.lock:
            if self.leg is not None:
                raise ApiError(409, {"driving": self.leg}, "a leg is already playing")
            self.leg, self.index, self.total = name, 0, len(samples)
        threading.Thread(target=self._play, args=(name, samples), daemon=True).start()
        return {"leg": name, "seconds": len(samples), "metres": round(route.length_m(samples)),
                "top_mps": round(max(s.speed_mps for s in samples), 2)}

    def _play(self, name: str, samples: list[route.Sample]) -> None:
        t0 = time.monotonic()
        for i, s in enumerate(samples):
            with self.lock:
                self.sample, self.index = s, i + 1
            time.sleep(max(0.0, t0 + i + 1 - time.monotonic()))
        with self.lock:
            self.leg = None
            self.legs_done.append(name)

    def _feed(self) -> None:
        while True:
            t = time.monotonic()
            with self.lock:
                s = self.sample
            r = subprocess.run([*self.adb, "emu", "geo", "fix", f"{s.lon:.7f}", f"{s.lat:.7f}", str(ALT_M), str(SATS),
                                f"{s.knots:.2f}"], capture_output=True, timeout=10)
            if r.returncode == 0 and b"OK" in r.stdout:
                self.sent += 1
            else:
                self.errors += 1
            time.sleep(max(0.05, 1.0 - (time.monotonic() - t)))

    def status(self) -> dict[str, Any]:
        with self.lock:
            s = self.sample
            return {"leg": self.leg, "index": self.index, "total": self.total, "legs_done": list(self.legs_done),
                    "lon": s.lon, "lat": s.lat, "speed_mps": round(s.speed_mps, 2), "fixes_sent": self.sent,
                    "fix_errors": self.errors}


class Drive:
    def __init__(self, console: Console, car: Car, report: Path) -> None:
        self.console, self.car, self.report = console, car, report
        self.ids: dict[str, Any] = {}
        self.since: str | None = None

    # ---- setup -----------------------------------------------------------------------------------------

    def setup(self, body: dict[str, Any]) -> dict[str, Any]:
        c = self.console
        if c.token is None:
            c.sign_in()
        device_id = body.get("device_id")
        user_id = body.get("user_id")
        if user_id is None:   # the phone knows its Keycloak subject; crews take the server's user id
            sub = str(uuid.UUID(body["sub"]))
            rows = c.psql(f"SELECT id FROM app.app_user WHERE kc_sub = '{sub}'")
            if not rows:
                raise ApiError(404, {"sub": sub}, "no server user for this subject (sign in first)")
            user_id = rows[0]["id"]
        self.since = datetime.now(timezone.utc).isoformat()
        self.import_spans()
        shift_trail = self.allow_shift_trail()
        cleared = self.clear_faults()
        stamp = datetime.now().strftime("%m-%d %H:%M:%S")
        storm = c.call("POST", "/storm-events", {"name": f"Drive test {stamp}", "exercise": True})
        crew = c.call("POST", "/crews", {"name": f"Truck 12 ({stamp})", "storm_event_id": storm["id"]})
        c.call("PUT", f"/crews/{crew['id']}/members/{user_id}", {"lead": True})
        ring = [list(p) for p in route.zone()]
        zone = c.call("POST", "/patrol-zones", {"storm_event_id": storm["id"], "name": f"Elm Street area ({stamp})",
                                                "geometry": {"type": "Polygon", "coordinates": [ring]},
                                                "crew_id": crew["id"]})
        self.car.place(route.DEPOT)
        self.ids = {"user_id": user_id, "device_id": device_id, "storm_event_id": storm["id"], "crew_id": crew["id"],
                    "zone_id": zone["id"], "spans": len(route.spans()), "since": self.since,
                    "shift_trail_upload": shift_trail, "import": self.ids.get("import"),
                    "cleared_faults": cleared}
        return {**self.ids, "legs": {n: {"start": list(v[0]), "end": list(v[1][-1].to)} for n, v in route.LEGS.items()},
                "site": list(route.SITE), "roadblock": list(route.ROADBLOCK)}

    def clear_faults(self) -> int:
        """Cancels, as the dispatcher, the open faults an earlier run left in the zone, so this run's filings are
        new (not `possible_duplicate`) and the phone's approach alerts are this run's."""
        ring = ", ".join(f"{x} {y}" for x, y in route.zone())
        rows = self.console.psql(f"""SELECT id, version FROM app.hazard_flag
            WHERE status IN ('reported', 'assigned', 'in_progress')
              AND ST_Intersects(geom, ST_GeogFromText('SRID=4326;POLYGON(({ring}))'))""")
        for r in rows:
            self.console.call("POST", f"/hazard-flags/{r['id']}/transitions", {"to": "cancelled", "note": "drive test reset"},
                              headers={"If-Match": f'"{r["version"]}"'})
        return len(rows)

    def allow_shift_trail(self) -> str:
        """SEC-29: the phone sends its trail between reports only when the org turns `shift_trail_upload` on.
        Turned on here as an administrator would: a tenant layer signed with a config key made for it, newest
        version, keeping the settings the current layer has. Left on (the dev org is for tests)."""
        c = self.console
        rows = c.psql("""SELECT l.version, l.settings FROM app.config_layer l JOIN app.org o ON o.id = l.org_id
                         WHERE o.slug = 'dev-org' AND l.layer = 'tenant' ORDER BY l.version DESC LIMIT 1""")
        version, settings = (rows[0]["version"], rows[0]["settings"] or {}) if rows else (0, {})
        if settings.get("shift_trail_upload") is True:
            return f"already on (tenant v{version})"
        pem = f"/tmp/drive-config-{uuid.uuid4().hex[:8]}.pem"
        key = c.admin("config-keygen", pem).strip().splitlines()[-1]
        c.admin("config-key", "dev-org", key)
        tmp = Path(os.environ.get("TMPDIR", "/tmp")) / f"drive-config-{uuid.uuid4().hex[:8]}"
        tmp.mkdir(parents=True)
        (tmp / "settings.json").write_text(json.dumps({**settings, "shift_trail_upload": True}))
        c.compose("cp", str(tmp / "settings.json"), "api:/tmp/drive-settings.json")
        jws = c.admin("config-sign", pem, "dev-org", "tenant", "", str(version + 1), "/tmp/drive-settings.json").strip()
        (tmp / "layer.jws").write_text(jws.splitlines()[-1] + "\n")
        c.compose("cp", str(tmp / "layer.jws"), "api:/tmp/drive-layer.jws")
        c.admin("config-import", "dev-org", "/tmp/drive-layer.jws")
        c.compose("exec", "-T", "-u", "0", "api", "rm", "-f", pem, "/tmp/drive-settings.json", "/tmp/drive-layer.jws")
        return f"turned on (tenant v{version + 1})"

    def import_spans(self) -> None:
        """The route's spans as a CSV of WKT lines, replacing this source's earlier import (`--full`), so the
        register has the same spans on every run."""
        rows = ["external_id,name,wkt"] + [
            f'{name},Span {name},"LINESTRING({", ".join(f"{x:.7f} {y:.7f}" for x, y in line)})"'
            for name, line in route.spans()]
        mapping = {"external_id": "external_id", "asset_type_value": "span", "name": "name", "wkt": "wkt",
                   "srid": 4326}
        tmp = Path(os.environ.get("TMPDIR", "/tmp")) / f"drive-spans-{uuid.uuid4().hex[:8]}"
        tmp.mkdir(parents=True)
        (tmp / "spans.csv").write_text("\n".join(rows) + "\n")
        (tmp / "mapping.json").write_text(json.dumps(mapping))
        c = self.console
        for f in ("spans.csv", "mapping.json"):
            c.compose("cp", str(tmp / f), f"api:/tmp/{f}")
        out = c.admin("import-assets", "dev-org", "/tmp/spans.csv", SOURCE, "/tmp/mapping.json", "--full")
        self.ids["import"] = out.strip().splitlines()[-1] if out.strip() else ""

    # ---- dispatch --------------------------------------------------------------------------------------

    def crew_alert(self, body: dict[str, Any]) -> dict[str, Any]:
        lon, lat = body.get("lon", route.ROADBLOCK[0]), body.get("lat", route.ROADBLOCK[1])
        return self.console.call("POST", "/crew-alerts", {
            "alert_type": body.get("alert_type", "roadblock"), "point": {"type": "Point", "coordinates": [lon, lat]},
            "note": body.get("note", "Tree across the road; use the alley"),
            "storm_event_id": self.ids.get("storm_event_id")}, headers={"Idempotency-Key": uuid.uuid4().hex})

    def work_order(self, body: dict[str, Any]) -> dict[str, Any]:
        return self.console.call("POST", "/work-orders", {
            "flag_ids": [body["flag_id"]], "storm_event_id": self.ids.get("storm_event_id"),
            "crew_id": self.ids["crew_id"], "priority": 1, "note": "Make safe and clear"})

    # ---- checks ----------------------------------------------------------------------------------------

    def trail(self) -> dict[str, Any]:
        dev = self.ids.get("device_id")
        rows = self.console.psql(f"""
            SELECT count(*) AS points, count(*) FILTER (WHERE speed_mps > 0) AS moving,
                   round(max(speed_mps)::numeric, 2) AS max_speed_mps,
                   count(DISTINCT round(bearing_deg::numeric)) AS distinct_bearings,
                   min(t_utc) AS first_utc, max(t_utc) AS last_utc,
                   json_object_agg_strict(coalesce(provider, '?'), 1) AS providers,
                   (SELECT json_object_agg(tier, n) FROM (SELECT tier, count(*) n FROM app.device_trail
                      WHERE device_id = '{dev}' AND t_utc >= '{self.since}' GROUP BY tier) x) AS tiers,
                   count(*) FILTER (WHERE (payload->>'mock')::boolean) AS mock,
                   round(max(gap)::numeric, 1) AS max_gap_s,
                   round(max(hop)::numeric) AS max_hop_m
            FROM (SELECT *, extract(epoch FROM t_utc - lag(t_utc) OVER w) AS gap,
                         ST_Distance(geom, lag(geom) OVER w) AS hop
                  FROM app.device_trail WHERE device_id = '{dev}' AND t_utc >= '{self.since}'
                  WINDOW w AS (ORDER BY t_utc)) t""") if dev else []
        return rows[0] if rows else {}

    def faults(self) -> dict[str, Any]:
        c = self.console
        flags = c.psql(f"""
            SELECT f.id, f.hazard_type, f.severity, f.status, f.report_id,
                   round(ST_X(f.geom::geometry)::numeric, 6) AS lon, round(ST_Y(f.geom::geometry)::numeric, 6) AS lat,
                   round(ST_Distance(f.geom, ST_SetSRID(ST_MakePoint({route.SITE[0]}, {route.SITE[1]}), 4326)::geography)::numeric, 1)
                     AS from_site_m, f.storm_event_id = '{self.ids.get("storm_event_id")}' AS in_storm, f.created_at
            FROM app.hazard_flag f WHERE f.created_at >= '{self.since}' ORDER BY f.created_at""")
        audit = c.psql(f"""SELECT action, subject, actor, at FROM app.audit_event
                             WHERE (action LIKE 'fault.%' OR action LIKE 'crew_alert.%' OR action LIKE 'work_order.%' OR action = 'session.finalized')
                               AND at >= '{self.since}' ORDER BY seq""")
        reports = c.psql(f"""
            SELECT r.id, r.session_id, r.placeholder, r.review_state, r.severity,
                   r.body->'location'->'point'->'coordinates' AS point
            FROM app.report r WHERE r.created_at >= '{self.since}' ORDER BY r.created_at""")
        return {"flags": flags, "audit": audit, "reports": reports}

    def coverage(self) -> dict[str, Any]:
        zone = self.ids["zone_id"]
        overall = self.console.call("GET", f"/patrol-zones/{zone}/coverage?buffer_ft=100")
        if not self.ids.get("device_id"):
            return {**overall, "per_street": []}
        per_street = self.console.psql(f"""
            WITH z AS (SELECT geom FROM app.patrol_zone WHERE id = '{zone}'),
                 s AS (SELECT a.external_id, a.geom FROM app.asset a, z WHERE a.source = '{SOURCE}'
                       AND a.retired_at IS NULL AND ST_Intersects(a.geom, z.geom)),
                 t AS (SELECT geom FROM app.device_trail WHERE device_id = '{self.ids.get("device_id")}'
                       AND t_utc >= '{self.since}')
            SELECT split_part(external_id, '-', 1) AS street, count(*) AS spans,
                   count(*) FILTER (WHERE EXISTS (SELECT 1 FROM t WHERE ST_DWithin(s.geom, t.geom, 30.48))) AS patrolled
            FROM s GROUP BY 1 ORDER BY 1""")
        return {**overall, "per_street": per_street}

    def save(self, body: dict[str, Any]) -> dict[str, Any]:
        out = {"at": datetime.now(timezone.utc).isoformat(), "ids": self.ids, "phone": body,
               "car": self.car.status()}
        for name, fn in (("trail", self.trail), ("faults", self.faults), ("coverage", self.coverage)):
            try:
                out[name] = fn()
            except Exception as e:  # noqa: BLE001 — a report with a hole beats no report
                out[name] = {"error": str(e)}
        self.report.write_text(json.dumps(out, indent=2, default=str))
        return {"written": str(self.report)}


def handler(drive: Drive):
    routes = {
        ("POST", "/setup"): drive.setup,
        ("POST", "/drive"): lambda b: drive.car.play(b["leg"]),
        ("GET", "/status"): lambda b: drive.car.status(),
        ("POST", "/dispatch/crew-alert"): drive.crew_alert,
        ("POST", "/dispatch/work-order"): drive.work_order,
        ("GET", "/check/trail"): lambda b: drive.trail(),
        ("GET", "/check/faults"): lambda b: drive.faults(),
        ("GET", "/check/coverage"): lambda b: drive.coverage(),
        ("POST", "/report"): drive.save,
        ("GET", "/healthz"): lambda b: {"ok": True},
    }

    class H(BaseHTTPRequestHandler):
        def _go(self, method: str) -> None:
            fn = routes.get((method, self.path.split("?")[0]))
            if fn is None:
                return self._send(404, {"error": "no such route"})
            try:
                n = int(self.headers.get("content-length") or 0)
                body = json.loads(self.rfile.read(n)) if n else {}
                self._send(200, fn(body))
            except ApiError as e:
                self._send(e.status if 400 <= e.status < 600 else 502, {"error": str(e), "body": e.body})
            except Exception as e:  # noqa: BLE001
                traceback.print_exc()
                self._send(500, {"error": f"{type(e).__name__}: {e}"})

        def do_GET(self) -> None:  # noqa: N802
            self._go("GET")

        def do_POST(self) -> None:  # noqa: N802
            self._go("POST")

        def _send(self, status: int, body: Any) -> None:
            raw = json.dumps(body, default=str).encode()
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def log_message(self, fmt: str, *args: Any) -> None:
            if self.path.startswith("/status"):
                return  # polled every quarter second while a leg plays
            print(f"drive: {self.command} {self.path} -> {args[1] if len(args) > 1 else ''}", flush=True)

    return H


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    ap.add_argument("--port", type=int, default=8099)
    ap.add_argument("--report", type=Path, default=REPO / "apps/android/build/drive-report.json")
    ap.add_argument("--serial", default=os.environ.get("ANDROID_SERIAL"))
    args = ap.parse_args()
    env = read_env(REPO / "deploy" / ".env")
    adb = os.environ.get("ADB") or str(Path(os.environ.get("ANDROID_HOME", Path.home() / "Library/Android/sdk"))
                                       / "platform-tools/adb")
    car = Car([adb, *(["-s", args.serial] if args.serial else [])])
    console = Console(REPO, env["FV_PUBLIC_URL"], env["FV_DEV_PASSWORD"])
    args.report.parent.mkdir(parents=True, exist_ok=True)
    drive = Drive(console, car, args.report)
    server = ThreadingHTTPServer(("127.0.0.1", args.port), handler(drive))
    print(f"drive: controller on 127.0.0.1:{args.port}, report to {args.report}", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    return 0


if __name__ == "__main__":
    sys.exit(main())
