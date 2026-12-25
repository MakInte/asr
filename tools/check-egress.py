#!/usr/bin/env python3
"""The appliance makes no outbound internet connections (plan "Working rules"). This check fails CI when:

* the appliance's configuration, server code or web console names a host outside the appliance: an http(s) URL whose
  host is not loopback, a Compose service, or a reserved test name (.invalid, .example, .test, .local);
* Compose runs an image that exists to reach the internet (tunnels);
* the Android app depends on Google services: `com.google.firebase`, `com.google.android.gms`,
  `play-services`, Firebase plugins.

Known exceptions live in tools/egress-baseline.txt, one per line, `path<TAB>finding<TAB>why`. A finding
not in the baseline fails; so does a baseline line that no longer matches anything, so the list only
shrinks. Run: python3 tools/check-egress.py
"""

from __future__ import annotations

import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
BASELINE = ROOT / "tools" / "egress-baseline.txt"

SERVER_GLOBS = ["deploy/*.yml", "deploy/*.yaml", "deploy/Caddyfile", "deploy/.env.example", "deploy/*.sh",
                "deploy/keycloak/**/*", "deploy/initdb/**/*", "deploy/appliance/**/*", "services/api/src/**/*.py",
                "services/api/src/**/*.ini", "services/api/src/**/*.json", "services/api/sql/*.sql",
                "apps/console/index.html", "apps/console/src/**/*.ts", "apps/console/src/**/*.tsx", "apps/console/src/**/*.css"]
APP_GLOBS = ["apps/android/**/*.kts", "apps/android/**/*.toml", "apps/android/**/AndroidManifest.xml",
             "apps/android/**/*.kt", "apps/android/**/*.json"]
SKIP_PARTS = {"build", ".gradle", "node_modules", "__pycache__", ".venv"}

URL = re.compile(r"\bhttps?://([A-Za-z0-9.-]+)")
LOCAL = re.compile(r"^(localhost|127\.\d+\.\d+\.\d+|0\.0\.0\.0|host\.docker\.internal)$"
                   r"|\.(invalid|example|test|local|localhost)$|^example\.(com|org|net)$")
TUNNEL_IMAGES = re.compile(r"image:\s*\S*(cloudflared|tailscale|ngrok|frpc)\S*")
GOOGLE = re.compile(r"com\.google\.firebase|com\.google\.android\.gms|play-services|firebase-|google-services")


def files(globs: list[str]):
    seen = set()
    for g in globs:
        for p in sorted(ROOT.glob(g)):
            if p.is_file() and not SKIP_PARTS & set(p.relative_to(ROOT).parts) and p not in seen:
                seen.add(p)
                yield p


def compose_services() -> set[str]:
    out = set()
    for f in ("deploy/docker-compose.yml", "deploy/appliance/docker-compose.yml"):
        text = (ROOT / f).read_text()
        block = text.split("\nservices:\n", 1)[1] if "\nservices:\n" in text else text
        block = block.split("\nvolumes:\n", 1)[0].split("\nnetworks:\n", 1)[0]
        out |= set(re.findall(r"^  ([a-z][a-z0-9_-]*):\s*$", block, re.M))
    return out


def findings() -> set[tuple[str, str]]:
    services = compose_services()
    out = set()
    for p in files(SERVER_GLOBS):
        rel, text = str(p.relative_to(ROOT)), p.read_text(errors="replace")
        for host in URL.findall(text):
            host = host.rstrip(".").lower()
            if host not in services and not LOCAL.search(host):
                out.add((rel, f"host {host}"))
        for m in TUNNEL_IMAGES.finditer(text):
            out.add((rel, f"image {m.group(1)}"))
    for p in files(APP_GLOBS):
        rel, text = str(p.relative_to(ROOT)), p.read_text(errors="replace")
        for m in sorted(set(GOOGLE.findall(text))):
            out.add((rel, f"google {m}"))
    return out


def baseline() -> dict[tuple[str, str], str]:
    out = {}
    for line in BASELINE.read_text().splitlines():
        if line.strip() and not line.startswith("#"):
            path, finding, why = (line.split("\t") + ["", ""])[:3]
            if not why.strip():
                sys.exit(f"{BASELINE.name}: every exception needs a reason: {line!r}")
            out[(path, finding)] = why
    return out


def main() -> int:
    found, known = findings(), baseline()
    new, stale = sorted(found - set(known)), sorted(set(known) - found)
    for path, finding in new:
        print(f"OUTBOUND  {path}: {finding}")
    for path, finding in stale:
        print(f"STALE     {path}: {finding} is in the baseline but no longer found: remove the line")
    if new or stale:
        print(f"\n{len(new)} new, {len(stale)} stale. The appliance makes no outbound connections; see "
              f"tools/check-egress.py for what counts and {BASELINE.relative_to(ROOT)} for the exceptions.")
        return 1
    print(f"egress check: ok ({len(known)} known exceptions)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
