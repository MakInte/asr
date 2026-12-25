#!/usr/bin/env python3
"""Reproducible APK check and provenance (Rscribe T8.19, docs/android-research/10 §8.4).

    apk-repro.py compare A.apk B.apk          exit 0 when every entry matches, signatures aside
    apk-repro.py provenance APK --sbom S ...  a SLSA-style provenance statement for one build

Two builds of the same commit with the same SOURCE_DATE_EPOCH must hold the same entries with the same bytes.
Signature files (META-INF/*.SF, *.RSA, *.EC, *.DSA, MANIFEST.MF) are left out: they differ by signer, and the
APK Signing Block lives outside the zip entries anyway. Entry order and zip timestamps don't count either;
only names and contents do.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import sys
import zipfile
from pathlib import Path

SIGNATURE = re.compile(r"^META-INF/([^/]+\.(SF|RSA|EC|DSA)|MANIFEST\.MF)$", re.IGNORECASE)


def entries(apk: Path) -> dict[str, str]:
    """sha256 of each entry's uncompressed bytes, signature files left out."""
    with zipfile.ZipFile(apk) as z:
        return {i.filename: hashlib.sha256(z.read(i)).hexdigest()
                for i in z.infolist() if not i.is_dir() and not SIGNATURE.match(i.filename)}


def content_digest(e: dict[str, str]) -> str:
    """One sha256 over the sorted (name, sha256) list: equal for two reproducible builds."""
    return hashlib.sha256("".join(f"{n}\0{h}\n" for n, h in sorted(e.items())).encode()).hexdigest()


def compare(a: Path, b: Path) -> dict:
    ea, eb = entries(a), entries(b)
    only_a, only_b = sorted(ea.keys() - eb.keys()), sorted(eb.keys() - ea.keys())
    differ = sorted(n for n in ea.keys() & eb.keys() if ea[n] != eb[n])
    return {"entries": len(ea), "only_first": only_a, "only_second": only_b, "differ": differ,
            "digest_first": content_digest(ea), "digest_second": content_digest(eb),
            "reproducible": not (only_a or only_b or differ)}


def sha256_file(p: Path) -> str:
    h = hashlib.sha256()
    with open(p, "rb") as f:
        while chunk := f.read(1 << 20):
            h.update(chunk)
    return h.hexdigest()


def provenance(apk: Path, *, sbom: Path | None, commit: str, source_date_epoch: str, builder: dict,
               materials: list[Path], repro: dict | None) -> dict:
    """An in-toto Statement with a SLSA v1 provenance predicate. Unsigned: sign it where releases are signed."""
    subject = [{"name": apk.name, "digest": {"sha256": sha256_file(apk)}},
               {"name": f"{apk.name}#content", "digest": {"sha256": content_digest(entries(apk))}}]
    deps = [{"uri": f"git+repo@{commit}", "digest": {"gitCommit": commit}}]
    deps += [{"uri": str(m), "digest": {"sha256": sha256_file(m)}} for m in materials]
    if sbom:
        deps.append({"uri": str(sbom), "digest": {"sha256": sha256_file(sbom)}, "annotations": {"kind": "sbom"}})
    return {
        "_type": "https://in-toto.io/Statement/v1",
        "subject": subject,
        "predicateType": "https://slsa.dev/provenance/v1",
        "predicate": {
            "buildDefinition": {
                "buildType": "https://rscribe.local/android-apk/v1",
                "externalParameters": {"task": ":app-fieldcrew:assembleRelease", "commit": commit,
                                       "SOURCE_DATE_EPOCH": source_date_epoch},
                "resolvedDependencies": deps,
            },
            "runDetails": {"builder": {"id": "local", "version": builder},
                           "metadata": {"reproducibility": repro} if repro else {}},
        },
    }


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    sub = ap.add_subparsers(dest="cmd", required=True)
    c = sub.add_parser("compare")
    c.add_argument("first", type=Path)
    c.add_argument("second", type=Path)
    c.add_argument("--report", type=Path)
    p = sub.add_parser("provenance")
    p.add_argument("apk", type=Path)
    p.add_argument("--sbom", type=Path)
    p.add_argument("--commit", required=True)
    p.add_argument("--source-date-epoch", required=True)
    p.add_argument("--builder", default="{}", help="JSON: tool versions")
    p.add_argument("--material", type=Path, action="append", default=[])
    p.add_argument("--repro", type=Path, help="a compare --report to embed")
    p.add_argument("--out", type=Path, required=True)
    a = ap.parse_args(argv)
    if a.cmd == "compare":
        r = compare(a.first, a.second)
        if a.report:
            a.report.write_text(json.dumps(r, indent=2) + "\n")
        for k in ("only_first", "only_second", "differ"):
            for n in r[k]:
                print(f"{k}: {n}")
        print(f"apk-repro: {r['entries']} entries -> {'REPRODUCIBLE' if r['reproducible'] else 'DIFFERENT'}")
        return 0 if r["reproducible"] else 1
    repro = json.loads(a.repro.read_text()) if a.repro else None
    stmt = provenance(a.apk, sbom=a.sbom, commit=a.commit, source_date_epoch=a.source_date_epoch,
                      builder=json.loads(a.builder), materials=a.material, repro=repro)
    a.out.write_text(json.dumps(stmt, indent=2) + "\n")
    print(f"apk-repro: provenance -> {a.out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
