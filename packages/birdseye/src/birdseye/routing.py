"""`birdseye routing import FILE.osm.pbf` and the routing preflight check (Rscribe T7.18).

The appliance's `routing` service is OSRM (osrm-routed, MLD) on a road graph built here from an
OpenStreetMap extract the admin brings as a file (Geofabrik's state extracts are free and need no account;
the same `.osm.pbf` path as the OSM power seed). Nothing is downloaded: the build runs in the bundle's OSRM
image with `--network none`.

    /srv/birdseye/routing/
        current -> graph-20261223T142300Z     what `routing` serves (swapped atomically)
        graph-20261223T142300Z/territory.osrm.*  and meta.json (source file, sha256, OSM data date, build time)
        previous -> graph-…                    the one before, kept for a quick swap back; older ones removed

Measured on an M5 Pro Mac, Docker VM 4 GB / 2 vCPU, osrm-backend v6.0.0 arm64, car profile (2026-12-23):
    Delaware  21 MB pbf:   13 s, 0.5 GB peak, 0.15 GB graph
    Colorado 373 MB pbf:  130 s, 3.2 GB peak (osrm-extract), 1.2 GB graph; serving 0.85 GB RSS;
                          a 200-scouter table to one fault in ~55 ms
Extraction is the memory peak: budget about 9× the pbf size. A 4 GB Docker VM with other containers running
was killed (exit 137) on Colorado; the appliance's floor is well above that.
"""

from __future__ import annotations

import hashlib
import json
import shutil
import struct
import zlib
from datetime import UTC, datetime
from pathlib import Path

from .host import Docker, Layout, OpError

IMAGE = "ghcr.io/project-osrm/osrm-backend:v6.0.0"
NAME = "territory"
#: The car profile in the image. Line trucks are cars to OSRM; their own limits come later if they matter.
PROFILE = "/opt/car.lua"
#: Road data older than this gets a preflight warning: new subdivisions and closures are missing.
STALE_DAYS = 180
#: osrm-extract's peak is about 9× the pbf (Colorado: 373 MB → 3.2 GB).
PEAK_PER_PBF_BYTE = 9


def routing_dir(layout: Layout) -> Path:
    return layout.srv / "routing"


# ---- the .osm.pbf header ----

def _varint(b: bytes, i: int) -> tuple[int, int]:
    shift = out = 0
    while True:
        c = b[i]
        i += 1
        out |= (c & 0x7F) << shift
        if c < 0x80:
            return out, i
        shift += 7


def _fields(b: bytes):
    """(field number, wire type, value) for a protobuf message: ints for varints, bytes for length-delimited."""
    i = 0
    while i < len(b):
        key, i = _varint(b, i)
        f, wt = key >> 3, key & 7
        if wt == 0:
            v, i = _varint(b, i)
        elif wt == 2:
            n, i = _varint(b, i)
            v, i = b[i:i + n], i + n
        elif wt == 1:
            v, i = b[i:i + 8], i + 8
        elif wt == 5:
            v, i = b[i:i + 4], i + 4
        else:
            raise ValueError(f"wire type {wt}")
        yield f, wt, v


def pbf_header(path: Path) -> dict:
    """The OSMHeader block: `osmosis_replication_timestamp` (the data's date) and the writing program.
    Raises ValueError for a file that isn't an .osm.pbf."""
    with path.open("rb") as fh:
        raw = fh.read(4)
        if len(raw) < 4:
            raise ValueError("empty file")
        (n,) = struct.unpack(">I", raw)
        if n > 64 * 1024:
            raise ValueError("not an .osm.pbf (bad first blob header)")
        header = dict((f, v) for f, _, v in _fields(fh.read(n)))
        if header.get(1) != b"OSMHeader":
            raise ValueError("not an .osm.pbf (the first block isn't OSMHeader)")
        blob = dict((f, v) for f, _, v in _fields(fh.read(header[3])))
    data = blob.get(1) or (zlib.decompress(blob[3]) if 3 in blob else None)
    if data is None:
        raise ValueError("an .osm.pbf header in an unsupported compression")
    out: dict = {"features": []}
    for f, _, v in _fields(data):
        if f == 4:
            out["features"].append(v.decode())
        elif f == 16:
            out["writing_program"] = v.decode(errors="replace")
        elif f == 32:
            out["replication_timestamp"] = datetime.fromtimestamp(v, UTC).isoformat()
    return out


def _sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


# ---- import ----

def import_pbf(layout: Layout, docker: Docker, pbf: Path, *, data_dir: Path | None = None, image: str = IMAGE,
               restart=None, now: datetime | None = None, say=print) -> dict:
    """Builds a road graph from `pbf` next to the served one, then swaps `current` to it and restarts
    `routing` (`restart`). A failed build leaves the served graph alone. Returns the new graph's meta."""
    if not pbf.is_file():
        raise OpError(f"no file {pbf}")
    if not pbf.name.endswith(".osm.pbf"):
        raise OpError(f"{pbf.name}: give an OpenStreetMap extract ending in .osm.pbf")
    try:
        header = pbf_header(pbf)
    except (ValueError, KeyError, zlib.error, struct.error) as e:
        raise OpError(f"{pbf.name} is not a readable .osm.pbf: {e}") from e
    root = data_dir or routing_dir(layout)
    root.mkdir(parents=True, exist_ok=True)
    size = pbf.stat().st_size
    free = shutil.disk_usage(root).free
    if free < size * 6:
        raise OpError(f"{free / 2**30:.1f} GiB free under {root}; building from a {size / 2**20:.0f} MB extract "
                      f"needs about {size * 6 / 2**30:.1f} GiB")
    now = now or datetime.now(UTC)
    stamp = now.strftime("%Y%m%dT%H%M%SZ")
    build = root / f".build-{stamp}"
    final = root / f"graph-{stamp}"
    if build.exists() or final.exists():
        raise OpError(f"{final} exists already; wait a second and run it again")
    build.mkdir()
    try:
        say(f"hashing {pbf.name} ({size / 2**20:.0f} MB)")
        digest = _sha256(pbf)
        shutil.copyfile(pbf, build / f"{NAME}.osm.pbf")
        say(f"building the road graph (osrm-extract needs about {size * PEAK_PER_PBF_BYTE / 2**30:.1f} GB of memory)")
        started = datetime.now(UTC)
        steps = (f"osrm-extract -p {PROFILE} /data/{NAME}.osm.pbf && osrm-partition /data/{NAME}.osrm"
                 f" && osrm-customize /data/{NAME}.osrm")
        code, _ = docker.run(["run", "--rm", "--network", "none", "-v", f"{build}:/data", "--entrypoint", "sh",
                              image, "-c", f"{steps} > /data/build.log 2>&1"], check=False, timeout=6 * 3600)
        if code:
            tail = ""
            log = build / "build.log"
            if log.is_file():
                tail = "\n".join(log.read_text(errors="replace").splitlines()[-5:])
            hint = " (killed: probably out of memory)" if code == 137 else ""
            raise OpError(f"the road graph build failed ({code}){hint}; the served graph is unchanged\n{tail}")
        if not (build / f"{NAME}.osrm.mldgr").is_file():
            raise OpError("the road graph build left no .mldgr file; the served graph is unchanged")
        (build / f"{NAME}.osm.pbf").unlink()
        meta = {
            "source": pbf.name, "source_sha256": digest, "source_bytes": size,
            "data_timestamp": header.get("replication_timestamp"),
            "writing_program": header.get("writing_program"),
            "built_at": now.replace(microsecond=0).isoformat(),
            "build_seconds": round((datetime.now(UTC) - started).total_seconds()),
            "image": image, "profile": PROFILE,
        }
        (build / "meta.json").write_text(json.dumps(meta, indent=1) + "\n")
        build.rename(final)
    except BaseException:
        shutil.rmtree(build, ignore_errors=True)
        raise
    current, previous = root / "current", root / "previous"
    old = current.resolve() if current.is_symlink() else None
    layout.point(current, Path(final.name))
    if old is not None and old.exists():
        layout.point(previous, Path(old.name))
    keep = {final.name, old.name if old else None}
    for d in root.glob("graph-*"):
        if d.name not in keep:
            shutil.rmtree(d, ignore_errors=True)
    if restart is not None:
        restart()
    if data_dir is None:   # the appliance's history; a development data dir has none
        layout.log("routing-import", source=pbf.name, sha256=digest, graph=final.name)
    say(f"routing now serves {final.name} (OSM data of {meta['data_timestamp'] or 'unknown date'})")
    return meta


# ---- preflight ----

def checks(layout: Layout, compose=None, *, now: datetime | None = None) -> list[tuple[str, str, str]]:
    """routing-data: the graph is there and how old its OSM data is; routing: the service answers."""
    now = now or datetime.now(UTC)
    current = routing_dir(layout) / "current"
    meta_p = current / "meta.json"
    if not meta_p.is_file():
        return [("routing-data", "warn", "no road graph: recommendations use straight-line distance × 1.4 "
                                         "(marked approximate); run `birdseye routing import FILE.osm.pbf`")]
    meta = json.loads(meta_p.read_text())
    when = meta.get("data_timestamp") or meta.get("built_at")
    age = (now - datetime.fromisoformat(when)).days
    what = f"{meta.get('source')}, OSM data {age} days old" if meta.get("data_timestamp") else \
        f"{meta.get('source')}, built {age} days ago (the file has no data date)"
    out = [("routing-data", "warn" if age > STALE_DAYS else "ok",
            what + (f": import a newer extract (over {STALE_DAYS} days)" if age > STALE_DAYS else ""))]
    if compose is not None:
        code, body = compose("exec", "-T", "routing", "wget", "-q", "-O-", "-T", "5",
                             "http://127.0.0.1:5000/nearest/v1/driving/0,0", check=False)
        ok = code == 0 and '"code":"Ok"' in body.replace(" ", "")
        out.append(("routing", "ok" if ok else "warn", "OSRM answers" if ok else
                    "the routing service does not answer: recommendations fall back to straight-line estimates"))
    return out
