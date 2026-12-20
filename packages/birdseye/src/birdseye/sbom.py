"""The release SBOM (plan 6.2): CycloneDX 1.6 JSON, made offline from what the build already knows.

Components:

* every Python package the api image installs: the runtime closure of `fieldvoice-api` in
  services/api/uv.lock (dev dependencies left out, extras followed), each with its locked sdist (or first
  wheel) SHA-256 and a `pkg:pypi` purl;
* every container image in the bundle, by image id (`pkg:oci` purl with the digest);
* for a models artefact, each model directory with the SHA-256 of its files' table.

What it doesn't list: the OS packages inside the third-party images (Postgres, Keycloak, SeaweedFS, …). A
scanner such as syft can add them on the build machine; the metadata says so instead of pretending.
"""

from __future__ import annotations

import hashlib
import tomllib
import uuid
from collections import deque
from pathlib import Path
from typing import Any

NAMESPACE = uuid.UUID("6f0c7a52-3a4e-4a53-9d0e-6b1c1f0d2b61")   # serialNumber = uuid5(NAMESPACE, kind:version)


def _norm(name: str) -> str:
    return name.lower().replace("_", "-").replace(".", "-")


def python_closure(lock_path: Path, root: str = "fieldvoice-api") -> list[dict[str, Any]]:
    """The packages `root` needs at run time, from a uv.lock, sorted by name."""
    lock = tomllib.loads(Path(lock_path).read_text())
    by_name: dict[str, dict] = {}
    for p in lock["package"]:
        by_name.setdefault(_norm(p["name"]), p)
    seen: dict[str, dict] = {}
    todo: deque[tuple[str, tuple[str, ...]]] = deque([(_norm(root), ())])
    while todo:
        name, extras = todo.popleft()
        pkg = by_name.get(name)
        if pkg is None:
            continue
        first = name not in seen
        seen[name] = pkg
        deps = list(pkg.get("dependencies", [])) if first else []
        for extra in extras:
            deps += pkg.get("optional-dependencies", {}).get(extra, [])
        for d in deps:
            todo.append((_norm(d["name"]), tuple(d.get("extra", []))))
    return [seen[n] for n in sorted(seen)]


def _hash_of(pkg: dict) -> str | None:
    art = pkg.get("sdist") or (pkg.get("wheels") or [None])[0]
    h = (art or {}).get("hash", "")
    return h.split(":", 1)[1] if h.startswith("sha256:") else None


def python_components(lock_path: Path, root: str = "fieldvoice-api") -> list[dict[str, Any]]:
    out = []
    for p in python_closure(lock_path, root):
        local = "registry" not in p.get("source", {})
        c: dict[str, Any] = {"type": "application" if p["name"] == root else "library", "name": p["name"],
                             "version": p["version"], "bom-ref": f"pypi:{_norm(p['name'])}@{p['version']}"}
        if not local:
            c["purl"] = f"pkg:pypi/{_norm(p['name'])}@{p['version']}"
        h = _hash_of(p)
        if h:
            c["hashes"] = [{"alg": "SHA-256", "content": h}]
        if local:
            c["properties"] = [{"name": "birdseye:source", "value": "this repository"}]
        out.append(c)
    return out


def image_components(images: dict[str, dict[str, Any]]) -> list[dict[str, Any]]:
    out = []
    for ref, img in sorted(images.items()):
        name, _, tag = ref.rpartition(":") if ":" in ref.split("/")[-1] else (ref, "", "latest")
        digest = img["id"]
        out.append({"type": "container", "name": name, "version": tag, "bom-ref": f"oci:{ref}",
                    "purl": f"pkg:oci/{name.split('/')[-1]}@{digest.replace(':', '%3A')}"
                            f"?repository_url={name}&tag={tag}",
                    "hashes": [{"alg": "SHA-256", "content": digest.split(":", 1)[1]}]})
    return out


def model_components(models: dict[str, str]) -> list[dict[str, Any]]:
    """{model directory name: sha256 of its file table}."""
    return [{"type": "machine-learning-model", "name": n, "bom-ref": f"model:{n}",
             "hashes": [{"alg": "SHA-256", "content": h}]} for n, h in sorted(models.items())]


def document(kind: str, version: str, created_at: str, components: list[dict[str, Any]]) -> dict[str, Any]:
    return {
        "bomFormat": "CycloneDX", "specVersion": "1.6",
        "serialNumber": f"urn:uuid:{uuid.uuid5(NAMESPACE, f'{kind}:{version}')}", "version": 1,
        "metadata": {
            "timestamp": created_at,
            "tools": {"components": [{"type": "application", "name": "birdseye-release"}]},
            "component": {"type": "application", "name": f"birdseye-{kind}", "version": version,
                          "bom-ref": f"birdseye-{kind}@{version}"},
            "properties": [{"name": "birdseye:coverage",
                            "value": "Python packages from uv.lock and image ids; not the OS packages "
                                     "inside third-party images"}],
        },
        "components": components,
    }


def table_digest(files: dict[str, dict[str, Any]]) -> str:
    h = hashlib.sha256()
    for name in sorted(files):
        h.update(f"{name}\0{files[name]['sha256']}\0{files[name]['bytes']}\n".encode())
    return h.hexdigest()
