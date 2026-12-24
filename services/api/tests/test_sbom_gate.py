"""The SBOM's known-exploited vulnerability gate (Rscribe T8.19, 10 §8.4): `tools/sbom-gate.py`.
Fixtures only: no download here."""

from __future__ import annotations

import importlib.util
import json
import zipfile
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[3]
spec = importlib.util.spec_from_file_location("sbom_gate", ROOT / "tools" / "sbom-gate.py")
sg = importlib.util.module_from_spec(spec)
spec.loader.exec_module(sg)

TODAY = "2026-12-23"


def sbom(*purls: str) -> dict:
    return {"bomFormat": "CycloneDX", "specVersion": "1.6",
            "components": [{"type": "library", "purl": p} for p in purls] + [{"type": "library", "name": "app-only"}]}


def advisory(id_: str, eco: str, name: str, *, aliases=(), versions=(), events=None, withdrawn=False) -> dict:
    a = {"package": {"ecosystem": eco, "name": name}, "versions": list(versions)}
    if events is not None:
        a["ranges"] = [{"type": "ECOSYSTEM", "events": events}]
    rec = {"id": id_, "aliases": list(aliases), "summary": f"{name} problem", "affected": [a]}
    if withdrawn:
        rec["withdrawn"] = "2026-01-01T00:00:00Z"
    return rec


@pytest.fixture
def feeds(tmp_path):
    kev = tmp_path / "kev.json"
    kev.write_text(json.dumps({"dateReleased": "2026-12-20T00:00:00Z",
                               "vulnerabilities": [{"cveID": "CVE-2026-1111"}, {"cveID": "CVE-2025-9"}]}))
    osv = tmp_path / "osv"
    osv.mkdir()
    for rec in [
        advisory("GHSA-okhttp", "Maven", "com.squareup.okhttp3:okhttp", aliases=["CVE-2026-1111"],
                 events=[{"introduced": "5.0.0"}, {"fixed": "5.5.2"}]),
        advisory("GHSA-okio", "Maven", "com.squareup.okio:okio", aliases=["CVE-2026-2222"],
                 events=[{"introduced": "0"}, {"last_affected": "3.18.1"}]),
        advisory("GHSA-gone", "Maven", "com.squareup.okio:okio", aliases=["CVE-2025-9"], versions=["3.18.1"], withdrawn=True),
    ]:
        (osv / f"{rec['id']}.json").write_text(json.dumps(rec))
    with zipfile.ZipFile(tmp_path / "pypi.zip", "w") as z:
        z.writestr("PYSEC-1.json", json.dumps(advisory("PYSEC-1", "PyPI", "Jinja2", aliases=["CVE-2025-9"],
                                                       events=[{"introduced": "3.0"}, {"fixed": "3.1.5"}])))
    return kev, osv, tmp_path / "pypi.zip"


def run(tmp_path, bom: dict, *extra: str) -> tuple[int, dict]:
    path = tmp_path / "bom.json"
    path.write_text(json.dumps(bom))
    out = tmp_path / "result.json"
    code = sg.main(["--sbom", str(path), "--report", str(out), "--today", TODAY, *extra])
    return code, json.loads(out.read_text()) if out.exists() else {}


@pytest.mark.parametrize("a,b,want", [
    ("1.2", "1.2.0", 0), ("1.2", "1.2.1", -1), ("1.2-rc1", "1.2", -1), ("1.2.1", "1.2-rc1", 1),
    ("1.2.post1", "1.2", 1), ("5.5.1", "5.5.2", -1), ("10.0", "9.9", 1), ("1.0-alpha", "1.0-beta", -1),
    ("2.4.21", "2.4.3", 1),
])
def test_versions_order_like_maven_and_pep_440(a, b, want):
    assert sg.compare(a, b) == want
    assert sg.compare(b, a) == -want


def test_ranges_follow_osv_events():
    e = {"ranges": [{"type": "ECOSYSTEM", "events": [{"introduced": "5.0.0"}, {"fixed": "5.5.2"}]}]}
    assert sg.affected("5.5.1", e) and sg.affected("5.0.0", e)
    assert not sg.affected("5.5.2", e) and not sg.affected("4.12.0", e)
    last = {"ranges": [{"type": "ECOSYSTEM", "events": [{"introduced": "0"}, {"last_affected": "3.18.1"}]}]}
    assert sg.affected("3.18.1", last) and not sg.affected("3.18.2", last)
    assert sg.affected("1.0", {"versions": ["1.0"]})
    open_ended = {"ranges": [{"type": "SEMVER", "events": [{"introduced": "2.0.0"}]}]}
    assert sg.affected("9.0.0", open_ended) and not sg.affected("1.9.9", open_ended)
    assert not sg.affected("1.0", {"ranges": [{"type": "GIT", "events": [{"introduced": "0"}]}]})


def test_a_known_exploited_cve_fails_and_other_advisories_only_warn(tmp_path, feeds):
    kev, osv, pypi = feeds
    code, r = run(tmp_path, sbom("pkg:maven/com.squareup.okhttp3/okhttp@5.5.1", "pkg:maven/com.squareup.okio/okio@3.18.1",
                                 "pkg:pypi/jinja2@3.1.6"),
                  "--kev", str(kev), "--osv", str(osv), "--osv", str(pypi))
    assert code == 1 and not r["pass"] and r["blocking"] == 1 and r["components"] == 3
    first, second = r["findings"]
    assert (first["id"], first["known_exploited"]) == ("GHSA-okhttp", ["CVE-2026-1111"])
    # okio: affected, but its CVE isn't known exploited; the withdrawn KEV-listed advisory doesn't count.
    assert (second["id"], second["known_exploited"]) == ("GHSA-okio", [])


def test_a_fixed_version_passes(tmp_path, feeds):
    kev, osv, pypi = feeds
    code, r = run(tmp_path, sbom("pkg:maven/com.squareup.okhttp3/okhttp@5.5.2", "pkg:pypi/Jinja2@3.1.4"),
                  "--kev", str(kev), "--osv", str(osv), "--osv", str(pypi))
    # Jinja2 3.1.4 is affected and its CVE is known exploited: PyPI names are compared normalized.
    assert code == 1 and [f["purl"] for f in r["findings"]] == ["pkg:pypi/Jinja2@3.1.4"]
    code, r = run(tmp_path, sbom("pkg:maven/com.squareup.okhttp3/okhttp@5.5.2", "pkg:pypi/jinja2@3.1.5"),
                  "--kev", str(kev), "--osv", str(osv), "--osv", str(pypi))
    assert code == 0 and r["pass"] and r["findings"] == []


def test_an_exception_needs_a_reason_and_lapses(tmp_path, feeds):
    kev, osv, _ = feeds
    bom = sbom("pkg:maven/com.squareup.okhttp3/okhttp@5.5.1")
    allow = tmp_path / "allow.json"
    allow.write_text(json.dumps([{"id": "CVE-2026-1111", "purl": "pkg:maven/com.squareup.okhttp3/okhttp@5.5.1",
                                  "reason": "the vulnerable call isn't reachable: no HTTP/2 server push", "expires": "2027-01-31"}]))
    code, r = run(tmp_path, bom, "--kev", str(kev), "--osv", str(osv), "--allow", str(allow))
    assert code == 0 and r["findings"][0]["excepted"]
    allow.write_text(json.dumps([{"id": "GHSA-okhttp", "purl": "pkg:maven/com.squareup.okhttp3/okhttp@5.5.1",
                                  "reason": "x", "expires": "2026-12-01"}]))
    assert run(tmp_path, bom, "--kev", str(kev), "--osv", str(osv), "--allow", str(allow))[0] == 1
    allow.write_text(json.dumps([{"id": "GHSA-okhttp", "purl": "p", "reason": "", "expires": "2027-01-01"}]))
    assert run(tmp_path, bom, "--kev", str(kev), "--osv", str(osv), "--allow", str(allow))[0] == 2


def test_no_data_or_a_stale_catalog_fails_rather_than_passing(tmp_path, feeds):
    kev, osv, _ = feeds
    bom = sbom("pkg:pypi/jinja2@3.1.6")
    code, r = run(tmp_path, bom, "--kev", str(kev), "--osv", str(osv))
    assert code == 1 and "no OSV data for PyPI" in r["problems"][0]
    assert run(tmp_path, bom, "--kev", str(kev), "--osv", str(osv), "--allow-missing")[0] == 0
    code, r = run(tmp_path, bom, "--kev", str(kev), "--osv", str(osv), "--allow-missing", "--today", "2027-02-01")
    assert code == 1 and "days old" in r["problems"][0]


def test_bad_input_is_exit_2(tmp_path, feeds):
    kev, osv, _ = feeds
    assert run(tmp_path, {"spdxVersion": "SPDX-2.3"}, "--kev", str(kev))[0] == 2
    assert run(tmp_path, sbom(), "--osv", str(osv))[0] == 2


def test_the_apk_sbom_shape_is_read(tmp_path):
    """What app-fieldcrew's <variant>Sbom task writes: purls, and modules without one (skipped)."""
    bom = {"bomFormat": "CycloneDX", "components": [
        {"type": "library", "bom-ref": "pkg:maven/androidx.room/room-runtime@2.8.5", "purl": "pkg:maven/androidx.room/room-runtime@2.8.5"},
        {"type": "library", "bom-ref": "project::sync", "name": "sync", "version": "0.1.0"},
    ]}
    assert sg.components(bom) == [{"ecosystem": "Maven", "name": "androidx.room:room-runtime", "version": "2.8.5",
                                   "purl": "pkg:maven/androidx.room/room-runtime@2.8.5"}]
