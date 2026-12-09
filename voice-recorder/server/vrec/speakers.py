"""Remembers voices across recordings so the same person gets the same name every time.

Each person is stored as an averaged voice embedding in speakers.json. Unrecognized voices
are saved as Speaker-1, Speaker-2, ... and can be renamed to real names later.
"""

import json
import re
import threading
from pathlib import Path

import numpy as np

# Cap on how many recordings feed a voice's running average, so it keeps adapting slowly.
_MAX_WEIGHT = 20


def _unit(vector) -> np.ndarray:
    v = np.asarray(vector, dtype=np.float32)
    norm = np.linalg.norm(v)
    return v / norm if norm > 0 else v


class SpeakerRegistry:
    def __init__(self, path: Path):
        self.path = path
        self._lock = threading.Lock()
        self._people: dict[str, dict] = {}
        if path.exists():
            self._people = json.loads(path.read_text())

    def _save(self) -> None:
        tmp = self.path.with_suffix(".tmp")
        tmp.write_text(json.dumps(self._people, indent=1))
        tmp.replace(self.path)

    def _next_auto_name(self) -> str:
        numbers = [int(m.group(1)) for n in self._people if (m := re.fullmatch(r"Speaker-(\d+)", n))]
        return f"Speaker-{max(numbers, default=0) + 1}"

    def _best_match(self, embedding: np.ndarray, exclude: set[str]) -> tuple[str | None, float]:
        best, best_score = None, -1.0
        for name, person in self._people.items():
            if name in exclude:
                continue
            score = float(np.dot(embedding, np.asarray(person["embedding"], dtype=np.float32)))
            if score > best_score:
                best, best_score = name, score
        return best, best_score

    def _blend(self, name: str, embedding: np.ndarray) -> None:
        person = self._people[name]
        weight = min(person["count"], _MAX_WEIGHT)
        mixed = np.asarray(person["embedding"], dtype=np.float32) * weight + embedding
        person["embedding"] = _unit(mixed).tolist()
        person["count"] += 1

    def identify(self, embedding, threshold: float, exclude: set[str]) -> tuple[str, float]:
        """Return (name, similarity) for a voice, adding it as a new speaker if unknown.

        `exclude` holds names already given to other voices in the same recording, so two
        different people in one conversation never get the same name.
        """
        e = _unit(embedding)
        with self._lock:
            name, score = self._best_match(e, exclude)
            if name is not None and score >= threshold:
                self._blend(name, e)
            else:
                name, score = self._next_auto_name(), 1.0
                self._people[name] = {"embedding": e.tolist(), "count": 1, "enrolled": False}
            self._save()
            return name, score

    def enroll(self, name: str, embedding, threshold: float) -> str | None:
        """Add or update a named voice. If an unnamed Speaker-N already matches it, that
        speaker is merged in and its name is returned."""
        merged = None
        with self._lock:
            e = _unit(embedding)
            named = {n for n, p in self._people.items() if p["enrolled"] or n == name}
            match, score = self._best_match(e, exclude=named)
            if match is not None and score >= threshold:
                person = self._people.pop(match)
                if name not in self._people:
                    self._people[name] = person
                else:
                    self._blend(name, _unit(person["embedding"]))
                merged = match
            if name in self._people:
                self._blend(name, e)
                self._people[name]["enrolled"] = True
            else:
                self._people[name] = {"embedding": e.tolist(), "count": 1, "enrolled": True}
            self._save()
        return merged

    def rename(self, old: str, new: str) -> None:
        """Rename a speaker. If `new` already exists, the two voices are merged."""
        with self._lock:
            if old not in self._people:
                raise KeyError(old)
            person = self._people.pop(old)
            if new in self._people:
                target = self._people[new]
                total = target["count"] + person["count"]
                mixed = (np.asarray(target["embedding"]) * target["count"]
                         + np.asarray(person["embedding"]) * person["count"]) / total
                target["embedding"] = _unit(mixed).tolist()
                target["count"] = total
            else:
                self._people[new] = person
            self._save()

    def remove(self, name: str) -> None:
        with self._lock:
            del self._people[name]
            self._save()

    def list(self) -> list[tuple[str, int, bool]]:
        return [(n, p["count"], p["enrolled"]) for n, p in sorted(self._people.items())]
