"""Storm summary PDF (plan 5.2): a golden file from a fixed synthetic summary, the pure parts, then the
endpoint. All synthetic: the photos in fixtures/stormpdf are generated colour ramps.

Regenerate the golden file after a deliberate change with FV_UPDATE_GOLDEN=1, and look at it before
committing. When Ghostscript is installed the tests also read the PDF's text back with it.
"""

from __future__ import annotations

import os
import random
import re
import shutil
import subprocess
import tempfile
import uuid
from datetime import datetime, timedelta, timezone
from decimal import Decimal
from zoneinfo import ZoneInfo

import pytest

from fieldvoice_api.pdfdoc import Image, ImageError, width, wrap
from fieldvoice_api.stormpdf import by_day, costs, group, render

from .conftest import Caller, jpeg, photo_put
from .test_operations import org_w  # noqa: F401 - fixture

HERE = os.path.join(os.path.dirname(__file__), "fixtures", "stormpdf")
BEFORE = open(os.path.join(HERE, "synthetic-before.jpg"), "rb").read()
AFTER = open(os.path.join(HERE, "synthetic-after.png"), "rb").read()
T0 = datetime(2026, 12, 14, 22, 30, tzinfo=timezone.utc)


def pdf_text(data: bytes) -> str | None:
    """The PDF's text as Ghostscript reads it, or None without Ghostscript."""
    gs = shutil.which("gs")
    if not gs:
        return None
    with tempfile.NamedTemporaryFile(suffix=".pdf") as f:
        f.write(data)
        f.flush()
        out = subprocess.run([gs, "-q", "-dNOPAUSE", "-dBATCH", "-dSAFER", "-sDEVICE=txtwrite", "-o", "-", f.name],
                             capture_output=True, check=True)
    return re.sub(r"\s+", " ", out.stdout.decode("utf-8", "replace"))


def well_formed(data: bytes) -> int:
    """Checks the cross-reference table points at each object; the page count."""
    assert data.startswith(b"%PDF-1.4\n") and data.endswith(b"%%EOF\n")
    start = int(data.rsplit(b"startxref\n", 1)[1].split(b"\n")[0])
    assert data[start:start + 5] == b"xref\n"
    lines = data[start:].split(b"\n")
    n = int(lines[1].split()[1])
    for i, entry in enumerate(lines[3:3 + n - 1], 1):
        off = int(entry[:10])
        assert data[off:].startswith(b"%d 0 obj\n" % i), i
    return int(re.search(rb"/Type /Pages /Kids \[[^\]]*\] /Count (\d+)", data).group(1))


def fault(n: int, **kw) -> dict:
    base = {"id": f"flt_{n:032x}", "hazard_type": "tree_on_line", "severity": "high", "status": "reported",
            "created_at": T0 + timedelta(hours=n), "circuit": "Feeder 12", "zone": "North",
            "lon": -97.5 + n / 1000, "lat": 35.4 + n / 1000}
    return {**base, **kw}


def summary() -> dict:
    faults = [fault(1, severity="critical", hazard_type="wire_down", status="in_progress"),
              fault(2), fault(3, status="remediated"), fault(4, status="verified", zone=None),
              fault(5, hazard_type="pole_broken", circuit=None, status="cancelled", severity="medium"),
              fault(6, note="Ünïcode ✓ name", hazard_type="other", severity="low", zone="South (east)")]
    tz = ZoneInfo("America/Chicago")
    catalogue = {"XF25": {"unit_cost": Decimal("1850.00")}, "W2": {"unit_cost": Decimal("0.85")},
                 "XARM8": {"unit_cost": None}}
    totals = [{"code": "W2", "name": "Wire #2 ACSR", "unit": "ft", "quantity": 1200.5, "reports": 2,
               "unquantified": 0},
              {"code": "XARM8", "name": "Crossarm 8 ft", "unit": "ea", "quantity": 3, "reports": 2,
               "unquantified": 0},
              {"code": "XF25", "name": "25 kVA transformer", "unit": "ea", "quantity": 2, "reports": 3,
               "unquantified": 1}]
    photos = [{"id": "01JPHOTO0000000000000000AA", "flag_id": faults[0]["id"], "kind": "before",
               "content_type": "image/jpeg", "taken_at": T0 + timedelta(hours=1, minutes=5), "lon": -97.499,
               "lat": 35.401, "hazard_type": "wire_down", "severity": "critical"},
              {"id": "01JPHOTO0000000000000000AB", "flag_id": faults[0]["id"], "kind": "after",
               "content_type": "image/png", "taken_at": T0 + timedelta(hours=9), "lon": -97.499, "lat": 35.401,
               "hazard_type": "wire_down", "severity": "critical"},
              {"id": "01JPHOTO0000000000000000AC", "flag_id": faults[1]["id"], "kind": "before",
               "content_type": "image/webp", "taken_at": T0 + timedelta(hours=2), "lon": -97.498, "lat": 35.402,
               "hazard_type": "tree_on_line", "severity": "high"}]
    return {
        "storm": {"id": "stm_" + "5" * 32, "name": "Synthetic ice storm (test)", "status": "active",
                  "exercise": True, "started_at": T0, "ended_at": None},
        "made": T0 + timedelta(days=1), "made_by": "Synthetic Supervisor", "tz": "America/Chicago",
        "kpis": {"faults": {"total": 7, "open": 2, "by_status": {"reported": 1, "in_progress": 1, "remediated": 1,
                                                                 "verified": 1, "cancelled": 1, "duplicate": 1},
                            "open_by_severity": {"critical": 1, "high": 1, "medium": 0, "low": 0, "info": 0}},
                 "work_orders": {"total": 2, "by_status": {"open": 1, "assigned": 0, "in_progress": 0,
                                                           "complete": 1, "cancelled": 0}},
                 "reports": {"total": 9, "urgent": 2},
                 "customers_out": {"value": 340, "assets_counted": 2, "label": "Estimate: synthetic counts.",
                                   "missing": [{"count": 1, "detail": "open faults not tied to an asset"}]}},
        "counted": len(faults),
        "by_type": group(faults, "hazard_type"), "by_circuit": group(faults, "circuit"),
        "by_zone": group(faults, "zone"),
        "by_day": by_day(faults, [T0 + timedelta(hours=8), T0 + timedelta(hours=30)], tz),
        "costs": costs(totals, catalogue), "faults": faults, "photos": photos, "photo_total": 4,
    }


IMAGES = {"01JPHOTO0000000000000000AA": BEFORE, "01JPHOTO0000000000000000AB": AFTER,
          "01JPHOTO0000000000000000AC": "image/webp is not shown in PDFs"}


def test_the_summary_matches_its_golden_file():
    got = render(summary(), IMAGES)
    path = os.path.join(HERE, "summary.pdf")
    if os.environ.get("FV_UPDATE_GOLDEN"):
        open(path, "wb").write(got)
    assert got == open(path, "rb").read()
    assert render(summary(), IMAGES) == got                     # deterministic
    assert well_formed(got) >= 2
    assert got.count(b"/Subtype /Image") == 2 and b"/DCTDecode" in got and b"/Predictor 15" in got


def test_the_summary_says_what_it_should():
    text = pdf_text(render(summary(), IMAGES))
    if text is None:
        pytest.skip("Ghostscript (gs) is not installed")
    for want in ("EXERCISE · drill data, not real damage", "Storm summary: Synthetic ice storm (test)",
                 "6 counted (1 duplicates left out)", "340 across 2 asset(s)", "wire down", "Feeder 12",
                 "no circuit (no asset linked)", "South (east)", "Day (America/Chicago)", "2026-12-14",
                 "$1,020.43", "$3,700.00", "Known total $4,720.43", "XARM8 Crossarm 8 ft: no unit cost",
                 "XF25 25 kVA transformer: 1 report(s) gave no quantity", "3 of 4 photos",
                 "Not shown (image/webp is not shown in PDFs)", "2026-12-14 17:35 CST", "Page 1 of"):
        assert want in text, want


def test_group_counts_by_status_and_severity_with_the_empty_value_last():
    got = group([fault(1), fault(2, circuit=None), fault(3, status="verified"), fault(4, status="cancelled")],
                "circuit")
    assert [(g["name"], g["total"], g["open"], g["resolved"], g["cancelled"]) for g in got] == [
        ("Feeder 12", 3, 1, 1, 1), (None, 1, 1, 0, 0)]
    assert got[0]["by_severity"]["high"] == 3


def test_days_follow_the_time_zone():
    late = [fault(0, created_at=datetime(2026, 12, 15, 3, 0, tzinfo=timezone.utc))]
    assert by_day(late, [], ZoneInfo("UTC")) == [{"day": "2026-12-15", "filed": 1, "resolved": 0}]
    assert by_day(late, [], ZoneInfo("America/Chicago")) == [{"day": "2026-12-14", "filed": 1, "resolved": 0}]


def test_costs_price_only_what_is_known():
    got = costs([{"code": "A", "name": "a", "unit": "ea", "quantity": 0, "reports": 1, "unquantified": 1},
                 {"code": "B", "name": "b", "unit": "ft", "quantity": 10.25, "reports": 1, "unquantified": 0},
                 {"code": "C", "name": "c", "unit": "ea", "quantity": 4, "reports": 1, "unquantified": 0}],
                {"A": {"unit_cost": Decimal("5")}, "B": {"unit_cost": Decimal("1.10")}})
    assert [x["cost"] for x in got["lines"]] == [None, Decimal("11.28"), None]
    assert got["known_total"] == Decimal("11.28")
    assert [(x["code"], x["why"]) for x in got["unpriced"]] == [
        ("A", "1 report(s) gave no quantity"), ("C", "no unit cost in the catalogue")]


def test_images_the_pdf_cannot_show_are_refused():
    assert Image.read(BEFORE, "image/jpeg").w == 40 and Image.read(AFTER, "image/png").h == 24
    for data, kind in ((jpeg(), "image/jpeg"), (b"RIFF0000WEBP", "image/webp"), (BEFORE, "image/png"),
                       (AFTER[:40], "image/png")):
        with pytest.raises(ImageError):
            Image.read(data, kind)


def test_wrap_fits_the_room_and_cuts_long_words():
    lines = wrap("a " * 50 + "x" * 200, 10, 100)
    assert all(width(line, 10) <= 100 for line in lines) and "".join(lines).endswith("x" * 5)


def test_the_endpoint_serves_the_storm_with_its_photos(client, org_w, superuser):  # noqa: F811
    boss, worker = Caller(client, org="W", roles=("supervisor",)), Caller(client, org="W")
    assert client.get("/api/v1/config", headers=worker.read).status_code == 200
    tag = uuid.uuid4().hex[:8]
    storm = client.post("/api/v1/storm-events", headers=boss.read,
                        json={"name": f"PDF drill {tag}", "exercise": True}).json()["id"]
    lon, lat = round(random.uniform(-110, -85), 4), round(random.uniform(33, 44), 4)
    ids = []
    for dx, sev in ((0.001, "critical"), (0.002, "low"), (0.003, "low")):
        r = client.post("/api/v1/hazard-flags", headers=worker.read, json={
            "hazard_type": "wire_down", "severity": sev, "confirm_new": True,
            "point": {"type": "Point", "coordinates": [lon + dx, lat]}})
        assert r.status_code == 201, r.text
        ids.append(r.json()["id"])
    superuser.execute("UPDATE app.hazard_flag SET storm_event_id = %s WHERE org_id = %s AND id = ANY(%s)",
                      (storm, str(org_w), ids))
    superuser.execute("UPDATE app.hazard_flag SET status = 'duplicate', duplicate_of = %s "
                      "WHERE org_id = %s AND id = %s",
                      (ids[0], str(org_w), ids[2]))
    device = worker.enrol()
    for data, fid, dx in ((BEFORE, ids[0], 0.001), (jpeg(), ids[1], 0.002)):
        r = photo_put(worker, device, data, flag_id=fid, kind="before", where=(lon + dx, lat))
        assert r.status_code == 201, r.text

    path = f"/api/v1/storm-events/{storm}/summary.pdf"
    assert client.get(path, headers=worker.read).status_code == 403
    r = client.get(path, headers=boss.read, params={"tz": "America/Denver"})
    assert r.status_code == 200, r.text
    assert r.headers["content-type"] == "application/pdf" and "attachment" in r.headers["content-disposition"]
    well_formed(r.content)
    assert r.content.count(b"/Subtype /Image") == 1                 # the fake JPEG is listed, not drawn
    text = pdf_text(r.content)
    if text is not None:
        for want in ("EXERCISE", f"PDF drill {tag}", "2 counted (0 duplicates left out)", "Day (America/Denver)",
                     ids[0], "no materials reported", "matched the SHA-256"):
            assert want in text, want
        assert ids[2] not in text
        assert re.search(r"Not shown \([^)]*JPEG[^)]*\): before · wire down · low · " + ids[1], text)
    assert client.get(path, headers=boss.read, params={"photos": 0}).content.count(b"/Subtype /Image") == 0

    audited = superuser.execute(
        "SELECT detail FROM app.audit_event WHERE org_id = %s AND action = 'export.storm_summary' AND subject = %s "
        "ORDER BY seq DESC LIMIT 1", (str(org_w), storm)).fetchone()
    assert audited[0]["format"] == "pdf" and audited[0]["faults"] == 2

    assert client.get(path, headers=boss.read, params={"tz": "Mars/Olympus"}).status_code == 400
    assert client.get(path, headers=boss.read, params={"photos": 99}).status_code == 400
    assert client.get(f"/api/v1/storm-events/stm_{'0' * 32}/summary.pdf", headers=boss.read).status_code == 404
