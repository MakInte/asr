"""Project Alpha's local time: whatever time zone the device is set to.

The device's Time zone setting is the source. Each upload's Drive description ends with
"device time zone America/Denver"; `vrec fetch` saves the newest one in
<recordings>/.device-timezone, and day folders, summaries and maps use it. To pin a zone on the
Mac instead, set `timezone = "America/Denver"` under [fetch] in config.toml.

File names carry the zone they were written in, so files keep reading correctly after a change:
    REC-20261206-160512-MST.wav   recording started 16:05:12 Mountain standard time
    REC-20261207-005412-IST.wav   India time
    GPS-20261206-MST.csv          the device's GPS log for 6 Dec, started in MST
"""

import re
from datetime import date, datetime, timedelta, timezone
from pathlib import Path
from zoneinfo import ZoneInfo

DEFAULT = "America/Denver"
LOCAL = ZoneInfo(DEFAULT)
SOURCE = "default"


def _fixed(name: str, hours: float) -> timezone:
    return timezone(timedelta(hours=hours), name)


# The abbreviations the device's zones produce in file names (see the firmware's s_zones).
FIXED = {n: _fixed(n, h) for n, h in {
    "HST": -10, "AKST": -9, "AKDT": -8, "PST": -8, "PDT": -7, "MST": -7, "MDT": -6, "CST": -6,
    "CDT": -5, "EST": -5, "EDT": -4, "UTC": 0, "GMT": 0, "BST": 1, "CET": 1, "CEST": 2,
    "IST": 5.5, "JST": 9, "AEST": 10, "AEDT": 11}.items()}

FILE_NAME = re.compile(r"(?:^|_)(REC|GPS)-(\d{4})(\d{2})(\d{2})(?:-(\d{6}))?-([A-Za-z]{2,5})"
                       r"(?:-\d+)?\.(wav|csv)$")
DEVICE_ZONE = re.compile(r"device time zone ([A-Za-z_]+(?:/[A-Za-z_+-]+)*)")


def zone_file(cfg) -> Path:
    return cfg.fetch_dest / ".device-timezone"


def init(cfg) -> None:
    """Use config.toml's [fetch] timezone if set, else the zone the device last reported."""
    global LOCAL, SOURCE
    name, SOURCE = DEFAULT, "default"
    if getattr(cfg, "timezone", ""):
        name, SOURCE = cfg.timezone, "config.toml"
    elif zone_file(cfg).exists():
        name, SOURCE = zone_file(cfg).read_text().strip() or DEFAULT, "device"
    LOCAL = ZoneInfo(name)


def remember_device_zone(cfg, files: list[dict]) -> str | None:
    """From the newest upload that names its device's time zone; saved and applied. Returns
    the zone if it changed."""
    newest = None
    for f in files:
        m = DEVICE_ZONE.search(f.get("description") or "")
        if m and (newest is None or f["createdTime"] > newest[0]):
            newest = (f["createdTime"], m[1])
    if not newest:
        return None
    try:
        ZoneInfo(newest[1])
    except Exception:
        return None
    zf = zone_file(cfg)
    old = zf.read_text().strip() if zf.exists() else None
    if old != newest[1]:
        zf.parent.mkdir(parents=True, exist_ok=True)
        zf.write_text(newest[1] + "\n")
        init(cfg)
        return newest[1]
    return None


def zone_name() -> str:
    return str(LOCAL.key)


def now() -> datetime:
    return datetime.now(LOCAL)


def today() -> str:
    return now().strftime("%Y-%m-%d")


def file_start(name: str) -> datetime | None:
    """When a recording started, from its name (aware datetime), or None if the name has no time
    or an unknown zone (then the file's date, Drive's exact upload time, is used)."""
    m = FILE_NAME.search(name)
    if not m or not m[5]:
        return None
    zone = FIXED.get(m[6].upper())
    if zone is None:
        return None
    return datetime.strptime(m[2] + m[3] + m[4] + m[5], "%Y%m%d%H%M%S").replace(tzinfo=zone)


def file_day(name: str, created_utc: str | None = None) -> str | None:
    """The day folder for a file, in the device's time zone. Recordings go by when they started;
    a GPS log by the date in its name (map days also read the neighbouring folders, so logs that
    cross midnight are covered)."""
    m = FILE_NAME.search(name)
    if m and m[1].upper() == "GPS":
        return f"{m[2]}-{m[3]}-{m[4]}"
    start = file_start(name)
    if start:
        return start.astimezone(LOCAL).strftime("%Y-%m-%d")
    if created_utc:
        return datetime.fromisoformat(created_utc.replace("Z", "+00:00")).astimezone(LOCAL).strftime("%Y-%m-%d")
    return None


def local(t: datetime | str) -> datetime:
    """Any aware time (or ISO string) in the device's time zone."""
    if isinstance(t, str):
        t = datetime.fromisoformat(t.replace("Z", "+00:00"))
    return t.astimezone(LOCAL)


def hm(t: datetime | str) -> str:
    """'16:05 MST'."""
    t = local(t)
    return f"{t:%H:%M} {t.tzname()}"


def neighbours(day: str) -> list[str]:
    d = date.fromisoformat(day)
    return [(d + timedelta(days=k)).isoformat() for k in (-1, 0, 1)]
