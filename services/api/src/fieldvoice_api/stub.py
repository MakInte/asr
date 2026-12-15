"""Canned review bundles for the stub report endpoint (plan 13 P7, T4.1).

The fixtures are `schemas/fixtures/review-bundle/*.json`, the same files the phone's JVM tests and both
conformance suites read. Each is validated with `fieldvoice-core` when the catalog loads, so a broken
fixture stops the server instead of reaching a phone.
"""

from __future__ import annotations

import copy
import itertools
import json
import threading
from pathlib import Path
from typing import Any

from fieldvoice_core.review import ReviewBundle

from .problems import ApiError

FIXTURES_REL = Path("schemas") / "fixtures" / "review-bundle"
HEADER = "X-Stub-Fixture"


def find_fixtures_dir(configured: str | None) -> Path:
    if configured:
        return Path(configured)
    for base in (Path(__file__).resolve(), Path.cwd().resolve()):
        for parent in base.parents if base.is_file() else (base, *base.parents):
            if (parent / FIXTURES_REL).is_dir():
                return parent / FIXTURES_REL
    raise RuntimeError(f"stub reports are on but no {FIXTURES_REL} was found; set FV_STUB_FIXTURES_DIR")


class FixtureCatalog:
    def __init__(self, directory: Path, rotation: list[str] | None = None) -> None:
        self.fixtures: dict[str, dict[str, Any]] = {}
        for path in sorted(directory.glob("*.json")):
            raw = json.loads(path.read_text())
            ReviewBundle.model_validate(raw)
            self.fixtures[path.stem] = raw
        if not self.fixtures:
            raise RuntimeError(f"no review-bundle fixtures in {directory}")
        # The round robin, or only the named fixtures (`FV_STUB_ROTATION`): a scripted run (T4.7) gets the
        # same report every time without the phone sending the dev header.
        unknown = sorted(set(rotation or []) - set(self.fixtures))
        if unknown:
            raise RuntimeError(f"FV_STUB_ROTATION names unknown fixtures {unknown}; one of {self.names}")
        self.rotation: list[str] = list(rotation) if rotation else self.names
        self._next = itertools.cycle(self.rotation)
        self._lock = threading.Lock()

    @property
    def names(self) -> list[str]:
        return sorted(self.fixtures)

    def pick(self, requested: str | None) -> str:
        """The named fixture, or the next one in round robin (one pick per new session)."""
        if requested:
            if requested not in self.fixtures:
                raise ApiError(400, "invalid_request", f"unknown {HEADER} {requested!r}; one of {', '.join(self.names)}")
            return requested
        with self._lock:
            return next(self._next)

    def bundle(self, name: str) -> dict[str, Any]:
        return copy.deepcopy(self.fixtures[name])
