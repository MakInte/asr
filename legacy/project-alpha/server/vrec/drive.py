"""Downloads the recorder's WAV files from Google Drive into one folder per day, in the device's time zone.

It signs in as the same Google "app" the recorder uses (the client ID and secret in
firmware/secrets.defaults), so it sees exactly the files the recorder uploaded and nothing
else in the Drive.
"""

import calendar
import fcntl
import hashlib
import json
import os
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from datetime import datetime, timedelta, timezone
from pathlib import Path

from . import localtime as lt
from .config import ROOT

# Like the receiver's rule: a recording or GPS file name, never a path (no "/", no leading dot).
_SAFE_NAME = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,119}\.(wav|m4a|mp3|flac|ogg|opus|csv)$", re.IGNORECASE)

SCOPE = "https://www.googleapis.com/auth/drive.file"
DEVICE_URL = "https://oauth2.googleapis.com/device/code"
TOKEN_URL = "https://oauth2.googleapis.com/token"
FILES_URL = "https://www.googleapis.com/drive/v3/files"
TOKEN_FILE = ROOT / "drive_token.json"
SECRETS_FILE = ROOT.parent / "firmware" / "secrets.defaults"


class SignInNeeded(Exception):
    pass


# ---- Google sign-in ------------------------------------------------------------------------

def client_credentials(cfg) -> tuple[str, str]:
    client_id, secret = cfg.drive_client_id, cfg.drive_client_secret
    if not (client_id and secret) and SECRETS_FILE.exists():
        values = dict(re.findall(r'^(CONFIG_VREC_GOOGLE_CLIENT_\w+)="?([^"\n]*)"?', SECRETS_FILE.read_text(), re.M))
        client_id = client_id or values.get("CONFIG_VREC_GOOGLE_CLIENT_ID", "")
        secret = secret or values.get("CONFIG_VREC_GOOGLE_CLIENT_SECRET", "")
    if not (client_id and secret):
        sys.exit(f"No Google client ID/secret: set them in {SECRETS_FILE} or [drive] in config.toml")
    return client_id, secret


def _post(url: str, fields: dict) -> dict:
    data = urllib.parse.urlencode(fields).encode()
    try:
        with urllib.request.urlopen(urllib.request.Request(url, data=data), timeout=30) as r:
            return json.load(r)
    except urllib.error.HTTPError as e:
        body = e.read()
        try:
            return json.loads(body)
        except ValueError:
            raise RuntimeError(f"{url} returned HTTP {e.code}") from None


def sign_in(client_id: str, secret: str) -> None:
    """Google's sign-in for devices without a browser: approve a code on any phone or computer."""
    start = _post(DEVICE_URL, {"client_id": client_id, "scope": SCOPE})
    if "device_code" not in start:
        sys.exit(f"Google refused the sign-in: {start.get('error_description') or start.get('error')}")
    url = start.get("verification_url") or start.get("verification_uri")
    print(f"\nOpen {url} and enter the code  {start['user_code']}")
    print("Sign in with the Google account the recorder uploads to, then allow access.\n")
    interval = int(start.get("interval", 5))
    deadline = time.time() + int(start.get("expires_in", 1800))
    while time.time() < deadline:
        time.sleep(interval)
        r = _post(TOKEN_URL, {"client_id": client_id, "client_secret": secret,
                              "device_code": start["device_code"],
                              "grant_type": "urn:ietf:params:oauth:grant-type:device_code"})
        if "refresh_token" in r:
            TOKEN_FILE.write_text(json.dumps({"refresh_token": r["refresh_token"]}))
            TOKEN_FILE.chmod(0o600)
            print("Signed in.")
            return
        if r.get("error") == "slow_down":
            interval += 5
        elif r.get("error") != "authorization_pending":
            sys.exit(f"Sign-in failed: {r.get('error_description') or r.get('error')}")
    sys.exit("The code expired before it was approved. Run it again.")


def access_token(client_id: str, secret: str) -> str:
    if not TOKEN_FILE.exists():
        raise SignInNeeded("Not signed in to Google Drive yet.")
    refresh = json.loads(TOKEN_FILE.read_text())["refresh_token"]
    r = _post(TOKEN_URL, {"client_id": client_id, "client_secret": secret,
                          "refresh_token": refresh, "grant_type": "refresh_token"})
    if "access_token" not in r:
        if r.get("error") == "invalid_grant":
            raise SignInNeeded("Google sign-in expired or was removed.")
        raise RuntimeError(f"Token refresh failed: {r.get('error_description') or r.get('error')}")
    return r["access_token"]


# ---- Drive ---------------------------------------------------------------------------------

def _get(token: str, url: str, params: dict | None = None):
    if params:
        url += "?" + urllib.parse.urlencode(params)
    req = urllib.request.Request(url, headers={"Authorization": f"Bearer {token}"})
    return urllib.request.urlopen(req, timeout=60)


def _with_retries(fn, *args, attempts: int = 4):
    for attempt in range(attempts):
        try:
            return fn(*args)
        except urllib.error.HTTPError as e:
            if e.code < 500 and e.code != 429 or attempt == attempts - 1:
                raise
        except (urllib.error.URLError, TimeoutError, ConnectionError):
            if attempt == attempts - 1:
                raise
        time.sleep(15 * (attempt + 1))


def list_recordings(token: str, folder_name: str) -> list[dict]:
    def query(q: str, fields: str) -> list[dict]:
        found, page = [], None
        while True:
            params = {"q": q, "fields": f"nextPageToken,files({fields})", "pageSize": 1000,
                      "spaces": "drive"}
            if page:
                params["pageToken"] = page
            with _with_retries(_get, token, FILES_URL, params) as r:
                data = json.load(r)
            found += data.get("files", [])
            page = data.get("nextPageToken")
            if not page:
                return found

    name = folder_name.replace("\\", "\\\\").replace("'", "\\'")
    folders = query(f"name = '{name}' and mimeType = 'application/vnd.google-apps.folder' "
                    "and trashed = false", "id")
    files = []
    for folder in folders:
        files += query(f"'{folder['id']}' in parents and trashed = false",
                       "id,name,size,md5Checksum,createdTime,description")
    return [f for f in files if f["name"].lower().endswith(".wav")
            or re.search(r"(?:^|_)GPS-\d{8}-[A-Za-z]{2,5}\.csv$", f["name"])]


def local_day(f: dict) -> str:
    return lt.file_day(f["name"], f["createdTime"])


def download(token: str, f: dict, target: Path) -> None:
    part = target.with_name(target.name + ".part")
    md5 = hashlib.md5()

    def fetch():
        md5.__init__()
        with _get(token, f"{FILES_URL}/{f['id']}", {"alt": "media"}) as r, open(part, "wb") as out:
            while chunk := r.read(1 << 20):
                out.write(chunk)
                md5.update(chunk)

    _with_retries(fetch)
    if f.get("md5Checksum") and md5.hexdigest() != f["md5Checksum"]:
        part.unlink(missing_ok=True)
        raise RuntimeError(f"{f['name']}: download was corrupted (checksum mismatch)")
    part.rename(target)
    created = datetime.fromisoformat(f["createdTime"].replace("Z", "+00:00")).timestamp()
    os.utime(target, (created, created))


def same_file(path: Path, f: dict) -> bool:
    if path.stat().st_size != int(f.get("size", -1)):
        return False
    if not f.get("md5Checksum"):
        return True
    md5 = hashlib.md5()
    with open(path, "rb") as fh:
        while chunk := fh.read(1 << 20):
            md5.update(chunk)
    return md5.hexdigest() == f["md5Checksum"]


# ---- fetch ---------------------------------------------------------------------------------

def fetch(cfg, day: str | None = None, include_today: bool = False, login: bool = False) -> None:
    client_id, secret = client_credentials(cfg)
    if login or not TOKEN_FILE.exists():
        if not sys.stdin.isatty():
            sys.exit("Not signed in to Google Drive. Run `uv run vrec fetch --login` in Terminal once.")
        sign_in(client_id, secret)

    dest = cfg.fetch_dest
    dest.mkdir(parents=True, exist_ok=True)
    lock = open(dest / ".fetch.lock", "w")
    try:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        sys.exit("Another fetch is already running.")

    ledger_file = dest / ".fetched.json"
    ledger = json.loads(ledger_file.read_text()) if ledger_file.exists() else {}

    stamp = lt.now().strftime("%Y-%m-%d %H:%M %Z")
    try:
        token = _with_retries(access_token, client_id, secret, attempts=6)
        files = list_recordings(token, cfg.drive_folder)
    except SignInNeeded as e:
        sys.exit(f"[{stamp}] {e} Run `uv run vrec fetch --login` in Terminal.")

    changed = lt.remember_device_zone(cfg, files)
    if changed and lt.SOURCE == "device":
        print(f"[{stamp}] device time zone is now {changed}; new downloads are filed by it")
        stamp = lt.now().strftime("%Y-%m-%d %H:%M %Z")
    today = lt.today()
    wanted = []
    for f in files:
        if not _SAFE_NAME.fullmatch(f["name"]):
            # The name becomes a path: one like "../../x.wav", put in Drive with the app's token,
            # would land outside the download folder.
            print(f"[{stamp}] skipping a Drive file with an unsafe name: {f['name']!r}")
            continue
        d = local_day(f)
        if f["id"] in ledger:
            continue
        if day and d != day:
            continue
        if not day and d >= today and not include_today:
            continue  # today isn't finished yet; it's fetched after midnight (device time zone)
        wanted.append((d, f))

    print(f"[{stamp}] {len(files)} recording(s) in Drive, {len(wanted)} new to download to {dest}")
    failed = 0
    for d, f in sorted(wanted, key=lambda x: (x[0], x[1]["name"])):
        folder = dest / d
        folder.mkdir(exist_ok=True)
        target = folder / f["name"]
        try:
            # Drive can hold several uploads with the same name (resends). Identical copies are
            # kept once; a different file with the same name gets a -2, -3... suffix.
            n = 1
            while target.exists() and not same_file(target, f):
                n += 1
                target = folder / f"{Path(f['name']).stem}-{n}{Path(f['name']).suffix}"
            if not target.exists():
                download(token, f, target)
            mb = int(f.get("size", 0)) / 1e6
            print(f"  {d}/{f['name']}  {mb:.1f} MB")
        except Exception as e:  # keep going; it's retried on the next run
            failed += 1
            print(f"  FAILED {d}/{f['name']}: {e}")
            continue
        ledger[f["id"]] = {"name": f["name"], "day": d, "fetched": stamp}
        ledger_file.write_text(json.dumps(ledger, indent=1))

    if failed:
        sys.exit(f"{failed} download(s) failed; they will be retried next run.")


# ---- daily schedule (launchd) --------------------------------------------------------------

LABEL = "com.projectalpha.fetch"  # separate from the voice recorder's daily job
PLIST = Path.home() / "Library/LaunchAgents" / f"{LABEL}.plist"
LOG = Path.home() / "Library/Logs/alpha-fetch.log"


def run_times(minutes_after_midnight: int = 10) -> list[tuple[int, int]]:
    """This Mac's clock times just after midnight in the device's time zone, in both standard and
    daylight time (00:10 when the Mac and the device are in the same zone). Running twice is harmless: the second run finds nothing new."""
    times = set()
    year = datetime.now().year
    for month in (1, 7):
        mt = datetime(year, month, 15, 0, minutes_after_midnight, tzinfo=lt.LOCAL)
        local = time.localtime(calendar.timegm(mt.astimezone(timezone.utc).timetuple()))
        times.add((local.tm_hour, local.tm_min))
    return sorted(times)


def schedule(action: str) -> None:
    import plistlib
    import shutil
    import subprocess

    domain = f"gui/{os.getuid()}"
    if action in ("install", "remove"):
        subprocess.run(["launchctl", "bootout", f"{domain}/{LABEL}"], capture_output=True)
    if action == "remove":
        PLIST.unlink(missing_ok=True)
        print("Daily download, transcription and translation removed.")
        return
    if action == "install":
        uv = shutil.which("uv") or "/opt/homebrew/bin/uv"
        times = run_times()
        PLIST.parent.mkdir(parents=True, exist_ok=True)
        LOG.parent.mkdir(parents=True, exist_ok=True)
        plistlib.dump({
            "Label": LABEL,
            "ProgramArguments": [uv, "run", "--project", str(ROOT), "vrec", "daily"],
            "WorkingDirectory": str(ROOT),
            "StartCalendarInterval": [{"Hour": h, "Minute": m} for h, m in times],
            "StandardOutPath": str(LOG),
            "StandardErrorPath": str(LOG),
            "EnvironmentVariables": {"PATH": "/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin"},
        }, PLIST.open("wb"))
        subprocess.run(["launchctl", "bootstrap", domain, str(PLIST)], check=True)
        when = " and ".join(f"{h:02d}:{m:02d}" for h, m in times)
        print(f"Daily download, transcription and translation installed: runs at {when} local time (just after midnight, {lt.zone_name()}).")
        print(f"Log: {LOG}")
        return
    loaded = subprocess.run(["launchctl", "print", f"{domain}/{LABEL}"], capture_output=True).returncode == 0
    print(f"Daily download, transcription and translation: {'installed' if loaded else 'not installed'}")
    if LOG.exists():
        print("Last log lines:")
        print("".join(LOG.read_text().splitlines(keepends=True)[-8:]), end="")
