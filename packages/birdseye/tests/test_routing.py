"""`birdseye routing import` and the routing preflight checks (Rscribe T7.18), against a temporary root and a
fake docker. The real build was measured by hand (routing.py's docstring); this checks the swap, the
failure paths and what preflight says."""

from __future__ import annotations

import json
import struct
import zlib
from datetime import UTC, datetime
from pathlib import Path

import pytest

from birdseye import cli, routing
from birdseye.host import Layout, OpError

DATA_DATE = datetime(2026, 12, 22, 21, 21, 12, tzinfo=UTC)


def _varint(n: int) -> bytes:
    out = bytearray()
    while True:
        b, n = n & 0x7F, n >> 7
        out.append(b | 0x80 if n else b)
        if not n:
            return bytes(out)


def _f(num: int, payload: bytes | int) -> bytes:
    if isinstance(payload, int):
        return _varint(num << 3) + _varint(payload)
    return _varint(num << 3 | 2) + _varint(len(payload)) + payload


def pbf(path: Path, when: datetime | None = DATA_DATE, *, kind: bytes = b"OSMHeader", compress=True) -> Path:
    """An .osm.pbf with just its header block: what the importer reads before the build."""
    header = _f(4, b"OsmSchema-V0.6") + _f(4, b"DenseNodes") + _f(16, b"osmium/1.16.0")
    if when is not None:
        header += _f(32, int(when.timestamp()))
    blob = _f(2, len(header)) + _f(3, zlib.compress(header)) if compress else _f(1, header)
    bh = _f(1, kind) + _f(3, len(blob))
    path.write_bytes(struct.pack(">I", len(bh)) + bh + blob + b"\0" * 2048)
    return path


class FakeDocker:
    """`docker run` of the build: writes the graph files the real one would, or fails with `code`."""

    def __init__(self, code: int = 0, files: bool = True):
        self.code, self.files, self.calls = code, files, []

    def run(self, args, *, check=True, interactive=False, timeout=3600):
        self.calls.append(args)
        if args[0] == "run":
            data = Path(args[args.index("-v") + 1].split(":")[0])
            assert (data / "territory.osm.pbf").is_file()
            (data / "build.log").write_text("[info] extract\n[error] std::bad_alloc\n" if self.code else "[info] ok\n")
            if not self.code and self.files:
                for ext in ("mldgr", "partition", "cells", "ebg"):
                    (data / f"territory.osrm.{ext}").write_bytes(b"graph")
            return self.code, ""
        return 0, ""


@pytest.fixture
def layout(tmp_path):
    return Layout(tmp_path / "root")


def test_the_header_gives_the_osm_data_date(tmp_path):
    h = routing.pbf_header(pbf(tmp_path / "co.osm.pbf"))
    assert h["replication_timestamp"] == DATA_DATE.isoformat()
    assert h["writing_program"] == "osmium/1.16.0" and "DenseNodes" in h["features"]
    assert "replication_timestamp" not in routing.pbf_header(pbf(tmp_path / "x.osm.pbf", None, compress=False))
    with pytest.raises(ValueError):
        routing.pbf_header(pbf(tmp_path / "y.osm.pbf", kind=b"OSMData"))
    (tmp_path / "z.osm.pbf").write_bytes(b"<?xml version='1.0'?><osm/>")
    with pytest.raises(ValueError):
        routing.pbf_header(tmp_path / "z.osm.pbf")


def test_an_import_builds_offline_then_swaps_current_and_keeps_one_previous(layout, tmp_path):
    src = pbf(tmp_path / "colorado-latest.osm.pbf")
    docker, restarts = FakeDocker(), []
    times = [datetime(2026, 12, 23, 14, m, tzinfo=UTC) for m in (0, 1, 2)]
    for t in times:
        meta = routing.import_pbf(layout, docker, src, restart=lambda: restarts.append(1), now=t, say=lambda _: None)
    root = layout.srv / "routing"
    assert sorted(p.name for p in root.iterdir()) == ["current", "graph-20261223T140100Z", "graph-20261223T140200Z",
                                                      "previous"]
    assert (root / "current").readlink() == Path("graph-20261223T140200Z")
    assert (root / "previous").readlink() == Path("graph-20261223T140100Z")
    assert not (root / "current" / "territory.osm.pbf").exists(), "the copy of the extract is removed"
    assert json.loads((root / "current" / "meta.json").read_text()) == meta
    assert meta["source"] == "colorado-latest.osm.pbf" and meta["data_timestamp"] == DATA_DATE.isoformat()
    assert len(meta["source_sha256"]) == 64 and meta["image"] == routing.IMAGE
    run = docker.calls[0]
    assert run[:4] == ["run", "--rm", "--network", "none"], "the build never has a network"
    assert "osrm-extract -p /opt/car.lua" in run[-1] and "osrm-customize" in run[-1]
    assert restarts == [1, 1, 1]
    assert "routing-import" in layout.history.read_text()


@pytest.mark.parametrize("code,files,said", [(137, True, "out of memory"), (1, True, "bad_alloc"),
                                             (0, False, "no .mldgr")])
def test_a_failed_build_leaves_the_served_graph_alone(layout, tmp_path, code, files, said):
    src = pbf(tmp_path / "de.osm.pbf")
    routing.import_pbf(layout, FakeDocker(), src, now=datetime(2026, 12, 1, tzinfo=UTC), say=lambda _: None)
    root = layout.srv / "routing"
    before = (root / "current").readlink()
    restarts = []
    with pytest.raises(OpError, match=said):
        routing.import_pbf(layout, FakeDocker(code, files), src, restart=lambda: restarts.append(1),
                           now=datetime(2026, 12, 23, tzinfo=UTC), say=lambda _: None)
    assert (root / "current").readlink() == before and not restarts
    assert sorted(p.name for p in root.iterdir()) == ["current", before.name]


def test_an_import_refuses_what_is_not_an_extract(layout, tmp_path):
    with pytest.raises(OpError, match="no file"):
        routing.import_pbf(layout, FakeDocker(), tmp_path / "missing.osm.pbf")
    (tmp_path / "roads.shp").write_bytes(b"x")
    with pytest.raises(OpError, match=r"\.osm\.pbf"):
        routing.import_pbf(layout, FakeDocker(), tmp_path / "roads.shp")
    (tmp_path / "bad.osm.pbf").write_bytes(b"\0\0\0\x05hello")
    with pytest.raises(OpError, match="not a readable"):
        routing.import_pbf(layout, FakeDocker(), tmp_path / "bad.osm.pbf")


class FakeCompose:
    def __init__(self, code=0, body='{"code":"Ok","waypoints":[]}'):
        self.code, self.body, self.calls = code, body, []

    def __call__(self, *args, check=True, **_):
        self.calls.append(args)
        return self.code, self.body


def test_preflight_says_when_there_is_no_graph_and_when_it_is_old_or_down(layout, tmp_path):
    [c] = routing.checks(layout)
    assert c[:2] == ("routing-data", "warn") and "straight-line" in c[2] and "routing import" in c[2]

    routing.import_pbf(layout, FakeDocker(), pbf(tmp_path / "co.osm.pbf"), say=lambda _: None,
                       now=datetime(2026, 12, 23, tzinfo=UTC))
    fresh = routing.checks(layout, FakeCompose(), now=datetime(2027, 1, 10, tzinfo=UTC))
    assert fresh == [("routing-data", "ok", "co.osm.pbf, OSM data 18 days old"), ("routing", "ok", "OSRM answers")]
    old = routing.checks(layout, FakeCompose(1, ""), now=datetime(2027, 7, 1, tzinfo=UTC))
    assert old[0][1] == "warn" and "newer extract" in old[0][2]
    assert old[1][1] == "warn" and "straight-line" in old[1][2]


def test_the_cli_imports_into_a_development_data_dir_without_a_restart(tmp_path, capsys):
    layout, docker = Layout(tmp_path / "root"), FakeDocker()
    src = pbf(tmp_path / "de.osm.pbf")
    assert cli.run(["routing", "import", str(src), "--data-dir", str(tmp_path / "dev")], layout, docker) == 0
    assert (tmp_path / "dev" / "current" / "territory.osrm.mldgr").is_file()
    assert [c[0] for c in docker.calls] == ["run"], "nothing installed: no compose restart"
    assert "routing now serves" in capsys.readouterr().out
    assert not layout.history.exists(), "a development import writes no appliance history"
    with pytest.raises(OpError):
        cli.run(["routing", "import"], layout, docker)
    assert cli.run(["routing", "status"], layout, docker) == 0
    assert "no road graph" in capsys.readouterr().out
