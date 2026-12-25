#!/usr/bin/env python3
"""Known-exploited vulnerability gate for an SBOM (Rscribe T8.19, docs/android-research/10 §8.4).

Reads a CycloneDX SBOM (the APK's `<variant>Sbom` task, or the appliance's `birdseye sbom`) and checks every
`pkg:maven` / `pkg:pypi` component against OSV advisories. A vulnerability whose CVE is in CISA's Known
Exploited Vulnerabilities catalog fails the gate; any other affecting advisory is listed as a warning.

Offline by default: the advisories are files you bring.

    --kev   known_exploited_vulnerabilities.json (CISA)
    --osv   a directory of OSV records (*.json) or an OSV ecosystem export (Maven/all.zip, PyPI/all.zip),
            repeatable

`--fetch DIR` downloads both into DIR first (public, no account, generic User-Agent "rscribe"): CISA's
catalog and OSV's export for each ecosystem the SBOM has. Nothing about the SBOM is sent.

An ecosystem with components but no OSV data fails ("can't say") unless --allow-missing. A KEV catalog older
than --max-age-days (default 30) fails: a stale list passes everything. Exceptions go in --allow, a JSON list
of {"id", "purl", "reason", "expires": "YYYY-MM-DD"}; an expired one no longer counts.

Exit 0: pass. 1: a known-exploited vulnerability (or stale or missing data). 2: bad input.
"""

from __future__ import annotations

import argparse
import datetime as dt
import io
import json
import re
import sys
import urllib.parse
import urllib.request
import zipfile
from pathlib import Path

KEV_URL = "https://www.cisa.gov/sites/default/files/feeds/known_exploited_vulnerabilities.json"
OSV_URL = "https://osv-vulnerabilities.storage.googleapis.com/{eco}/all.zip"
USER_AGENT = "rscribe"
ECOSYSTEMS = {"maven": "Maven", "pypi": "PyPI"}


# ---- versions ------------------------------------------------------------------------------------------

_QUALIFIERS = {"alpha": 1, "a": 1, "beta": 2, "b": 2, "milestone": 3, "m": 3, "rc": 4, "cr": 4, "c": 4,
               "snapshot": 5, "dev": 0, "pre": 1, "preview": 1, "": 6, "final": 6, "ga": 6, "release": 6,
               "post": 7, "sp": 7}


def _tokens(v: str) -> list[tuple[int, int | str]]:
    """Comparable tokens: numbers as numbers, known qualifiers by rank, other words after them."""
    out: list[tuple[int, int | str]] = []
    for part in re.findall(r"\d+|[a-zA-Z]+", v.lower()):
        if part.isdigit():
            out.append((2, int(part)))
        elif part in _QUALIFIERS:
            out.append((0, _QUALIFIERS[part]))
        else:
            out.append((1, part))
    while out and out[-1] == (2, 0):  # 1.0.0 == 1.0 == 1
        out.pop()
    return out


def compare(a: str, b: str) -> int:
    """Maven/PEP 440-ish ordering: 1.2 < 1.2.1, 1.2-rc1 < 1.2 < 1.2.post1. Enough for advisory ranges."""
    ta, tb = _tokens(a), _tokens(b)
    for i in range(max(len(ta), len(tb))):
        x = ta[i] if i < len(ta) else (0, _QUALIFIERS[""])  # a missing tail is a release
        y = tb[i] if i < len(tb) else (0, _QUALIFIERS[""])
        if x == y:
            continue
        if x[0] != y[0]:
            # A number beats a qualifier at the same place (1.2.1 > 1.2-rc1 > ...): rank numbers highest.
            return -1 if x[0] < y[0] else 1
        return -1 if x[1] < y[1] else 1  # type: ignore[operator]
    return 0


def affected(version: str, entry: dict) -> bool:
    """Whether `version` is in an OSV `affected` entry: its explicit versions or one of its ranges."""
    if version in entry.get("versions", []):
        return True
    for r in entry.get("ranges", []):
        if r.get("type") not in ("ECOSYSTEM", "SEMVER"):
            continue
        for lo, hi, hi_inclusive in _intervals(r.get("events", [])):
            if (lo == "0" or compare(version, lo) >= 0) and (
                    hi is None or (compare(version, hi) <= 0 if hi_inclusive else compare(version, hi) < 0)):
                return True
    return False


def _intervals(events: list[dict]) -> list[tuple[str, str | None, bool]]:
    """OSV range events as [introduced, fixed) or [introduced, last_affected] intervals."""
    out: list[tuple[str, str | None, bool]] = []
    start: str | None = None
    for e in events:
        if "introduced" in e:
            start = e["introduced"]
        elif "fixed" in e and start is not None:
            out.append((start, e["fixed"], False))
            start = None
        elif "last_affected" in e and start is not None:
            out.append((start, e["last_affected"], True))
            start = None
    if start is not None:
        out.append((start, None, False))
    return out


# ---- inputs --------------------------------------------------------------------------------------------

def components(sbom: dict) -> list[dict]:
    """(ecosystem, name, version, purl) of each pkg:maven / pkg:pypi component."""
    out = []
    for c in sbom.get("components", []):
        purl = c.get("purl") or ""
        m = re.match(r"pkg:(maven|pypi)/([^@?#]+)@([^?#]+)", purl)
        if not m:
            continue
        kind, path, version = m.group(1), urllib.parse.unquote(m.group(2)), urllib.parse.unquote(m.group(3))
        name = path.replace("/", ":") if kind == "maven" else _pep503(path)
        out.append({"ecosystem": ECOSYSTEMS[kind], "name": name, "version": version, "purl": purl})
    return out


def _pep503(name: str) -> str:
    return re.sub(r"[-_.]+", "-", name).lower()


def load_osv(paths: list[Path], wanted: set[tuple[str, str]]) -> tuple[dict[tuple[str, str], list[dict]], set[str]]:
    """Advisories by (ecosystem, name) for the packages in `wanted`, and the ecosystems seen at all."""
    index: dict[tuple[str, str], list[dict]] = {}
    seen: set[str] = set()

    def add(raw: bytes) -> None:
        try:
            rec = json.loads(raw)
        except (json.JSONDecodeError, UnicodeDecodeError):
            return
        if not isinstance(rec, dict) or rec.get("withdrawn"):
            return
        for a in rec.get("affected", []):
            pkg = a.get("package", {})
            eco = pkg.get("ecosystem", "")
            name = pkg.get("name", "")
            seen.add(eco)
            key = (eco, _pep503(name) if eco == "PyPI" else name)
            if key in wanted:
                index.setdefault(key, []).append({"rec": rec, "affected": a})

    for p in paths:
        if p.is_dir():
            for f in sorted(p.rglob("*")):
                if f.suffix == ".json":
                    add(f.read_bytes())
                elif f.suffix == ".zip":
                    _add_zip(f, add)
        elif p.suffix == ".zip":
            _add_zip(p, add)
        elif p.suffix == ".json":
            add(p.read_bytes())
    return index, seen


def _add_zip(path: Path, add) -> None:
    with zipfile.ZipFile(path) as z:
        for n in z.namelist():
            if n.endswith(".json"):
                add(z.read(n))


def load_kev(path: Path) -> tuple[set[str], str | None]:
    doc = json.loads(path.read_text())
    return {v["cveID"] for v in doc.get("vulnerabilities", []) if "cveID" in v}, doc.get("dateReleased")


def load_allow(path: Path | None, today: dt.date) -> set[tuple[str, str]]:
    if path is None:
        return set()
    out = set()
    for a in json.loads(path.read_text()):
        if not a.get("reason"):
            raise ValueError(f"exception {a.get('id')} has no reason")
        if dt.date.fromisoformat(a["expires"]) >= today:
            out.add((a["id"], a["purl"]))
    return out


def fetch(dest: Path, ecosystems: set[str]) -> tuple[Path, list[Path]]:
    dest.mkdir(parents=True, exist_ok=True)

    def get(url: str, to: Path) -> Path:
        req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
        with urllib.request.urlopen(req, timeout=300) as r, open(to, "wb") as f:  # noqa: S310 (fixed https URLs)
            while chunk := r.read(1 << 20):
                f.write(chunk)
        return to

    kev = get(KEV_URL, dest / "known_exploited_vulnerabilities.json")
    osv = [get(OSV_URL.format(eco=e), dest / f"osv-{e}.zip") for e in sorted(ecosystems)]
    return kev, osv


# ---- the gate ------------------------------------------------------------------------------------------

def gate(sbom: dict, kev: set[str], osv: dict, seen: set[str], allow: set[tuple[str, str]],
         allow_missing: bool) -> dict:
    comps = components(sbom)
    findings, problems = [], []
    for eco in sorted({c["ecosystem"] for c in comps}):
        if eco not in seen and not allow_missing:
            problems.append(f"no OSV data for {eco}: the gate can't say whether its components are affected")
    for c in comps:
        for hit in osv.get((c["ecosystem"], c["name"]), []):
            if not affected(c["version"], hit["affected"]):
                continue
            rec = hit["rec"]
            ids = [rec["id"], *rec.get("aliases", [])]
            cves = sorted(i for i in ids if i.startswith("CVE-"))
            exploited = sorted(set(cves) & kev)
            excepted = any((i, c["purl"]) in allow for i in ids)
            findings.append({"purl": c["purl"], "id": rec["id"], "cves": cves, "known_exploited": exploited,
                             "excepted": excepted, "summary": (rec.get("summary") or "")[:160]})
    findings.sort(key=lambda f: (not f["known_exploited"], f["purl"], f["id"]))
    blocking = [f for f in findings if f["known_exploited"] and not f["excepted"]]
    return {"components": len(comps), "findings": findings, "blocking": len(blocking), "problems": problems,
            "pass": not blocking and not problems}


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    ap.add_argument("--sbom", type=Path, required=True)
    ap.add_argument("--kev", type=Path)
    ap.add_argument("--osv", type=Path, action="append", default=[])
    ap.add_argument("--fetch", type=Path, metavar="DIR", help="download the KEV catalog and OSV exports into DIR")
    ap.add_argument("--allow", type=Path)
    ap.add_argument("--allow-missing", action="store_true")
    ap.add_argument("--max-age-days", type=int, default=30)
    ap.add_argument("--today", type=dt.date.fromisoformat, default=dt.date.today())
    ap.add_argument("--report", type=Path, help="write the result as JSON")
    a = ap.parse_args(argv)
    try:
        sbom = json.loads(a.sbom.read_text())
        if sbom.get("bomFormat") != "CycloneDX":
            raise ValueError("not a CycloneDX SBOM")
        if a.fetch:
            a.kev, fetched = fetch(a.fetch, {c["ecosystem"] for c in components(sbom)})
            a.osv += fetched
        if a.kev is None:
            raise ValueError("--kev (or --fetch) is required")
        kev, released = load_kev(a.kev)
        allow = load_allow(a.allow, a.today)
    except (OSError, ValueError, KeyError, json.JSONDecodeError) as e:
        print(f"sbom-gate: {e}", file=sys.stderr)
        return 2
    wanted = {(c["ecosystem"], c["name"]) for c in components(sbom)}
    osv, seen = load_osv(a.osv, wanted)
    result = gate(sbom, kev, osv, seen, allow, a.allow_missing)
    if released:
        age = (a.today - dt.date.fromisoformat(released[:10])).days
        result["kev_released"] = released
        if age > a.max_age_days:
            result["problems"].append(f"the KEV catalog is {age} days old (limit {a.max_age_days}): fetch a fresh one")
            result["pass"] = False
    else:
        result["problems"].append("the KEV catalog has no dateReleased")
        result["pass"] = False
    for f in result["findings"]:
        tag = "KNOWN EXPLOITED" if f["known_exploited"] else "advisory"
        if f["excepted"]:
            tag += " (excepted)"
        print(f"{tag}: {f['purl']} {f['id']} {' '.join(f['cves'])} {f['summary']}")
    for p in result["problems"]:
        print(f"problem: {p}")
    print(f"sbom-gate: {result['components']} components, {len(result['findings'])} advisories, "
          f"{result['blocking']} known exploited -> {'PASS' if result['pass'] else 'FAIL'}")
    if a.report:
        a.report.write_text(json.dumps(result, indent=2) + "\n")
    return 0 if result["pass"] else 1


if __name__ == "__main__":
    sys.exit(main())
