"""The APK reproducibility check and provenance (Rscribe T8.19, 10 §8.4): `apps/android/tools/apk-repro.py`."""

from __future__ import annotations

import importlib.util
import json
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
spec = importlib.util.spec_from_file_location("apk_repro", ROOT / "apps" / "android" / "tools" / "apk-repro.py")
ar = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ar)


def apk(path: Path, files: dict[str, bytes], when=(2026, 12, 23, 10, 0, 0)) -> Path:
    with zipfile.ZipFile(path, "w") as z:
        for name, data in files.items():
            z.writestr(zipfile.ZipInfo(name, when), data)
    return path


BASE = {"AndroidManifest.xml": b"<m/>", "classes.dex": b"dex", "lib/arm64-v8a/libx.so": b"so"}


def test_same_entries_match_whatever_the_order_timestamps_and_signatures(tmp_path):
    a = apk(tmp_path / "a.apk", {**BASE, "META-INF/CERT.SF": b"one", "META-INF/CERT.RSA": b"one", "META-INF/MANIFEST.MF": b"1"})
    b = apk(tmp_path / "b.apk", {**dict(reversed(BASE.items())), "META-INF/OTHER.EC": b"two"}, when=(2027, 1, 1, 0, 0, 0))
    r = ar.compare(a, b)
    assert r["reproducible"] and r["entries"] == 3 and r["digest_first"] == r["digest_second"]
    assert ar.main(["compare", str(a), str(b)]) == 0


def test_a_changed_missing_or_extra_entry_is_reported(tmp_path):
    a = apk(tmp_path / "a.apk", {**BASE, "META-INF/services/x": b"kept"})
    b = apk(tmp_path / "b.apk", {**BASE, "classes.dex": b"dex2", "assets/new": b"n"})
    r = ar.compare(a, b)
    assert not r["reproducible"]
    assert (r["differ"], r["only_first"], r["only_second"]) == (["classes.dex"], ["META-INF/services/x"], ["assets/new"])
    out = tmp_path / "r.json"
    assert ar.main(["compare", str(a), str(b), "--report", str(out)]) == 1
    assert json.loads(out.read_text())["differ"] == ["classes.dex"]


def test_provenance_names_the_apk_its_content_the_commit_and_the_pinned_inputs(tmp_path):
    a = apk(tmp_path / "a.apk", BASE)
    sbom = tmp_path / "s.json"
    sbom.write_text("{}")
    meta = tmp_path / "verification-metadata.xml"
    meta.write_text("<x/>")
    repro = tmp_path / "c.json"
    repro.write_text(json.dumps({"reproducible": True}))
    out = tmp_path / "p.json"
    assert ar.main(["provenance", str(a), "--sbom", str(sbom), "--commit", "abc123", "--source-date-epoch", "1766484000",
                    "--material", str(meta), "--repro", str(repro), "--builder", '{"gradle":"9.8.1"}', "--out", str(out)]) == 0
    s = json.loads(out.read_text())
    assert s["_type"] == "https://in-toto.io/Statement/v1" and s["predicateType"] == "https://slsa.dev/provenance/v1"
    assert s["subject"][0]["digest"]["sha256"] == ar.sha256_file(a)
    assert s["subject"][1]["digest"]["sha256"] == ar.content_digest(ar.entries(a))
    d = s["predicate"]["buildDefinition"]
    assert d["externalParameters"] == {"task": ":app-fieldcrew:assembleRelease", "commit": "abc123", "SOURCE_DATE_EPOCH": "1766484000"}
    kinds = [x.get("annotations", {}).get("kind") for x in d["resolvedDependencies"]]
    assert kinds.count("sbom") == 1 and len(d["resolvedDependencies"]) == 3
    assert s["predicate"]["runDetails"]["metadata"]["reproducibility"] == {"reproducible": True}
