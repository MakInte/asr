"""The app implements exactly schemas/openapi.yaml's operations, each with the credentials it declares."""

from __future__ import annotations

import yaml
from fastapi.routing import APIRoute

from fieldvoice_api import (accuracy_api, assets, attention, audit_api, breakglass, config, crewalerts, dataimport, devices,
                            drill, events, evidence, exports, faults, fleet, giskeys, guides, kpis, layers, licence,
                            materialuse, mutualaid, ogc, operations, patrol, photos, reports, reportview, retention,
                            sessions, setup, signoffs, stormpdf, summaries, support, telemetry, tiles, triage,
                            verification, webkeys, me, scouterstate, roster, feed, messages, recommend, links, analysis,
                            protocols, imagery, weatherpull, publicdata, revocation, apprelease, search, situation, digestdraft)
from fieldvoice_api.auth import StaticKeySource
from fieldvoice_api.main import API_PREFIX, PUBLIC_ROUTES, create_app
from fieldvoice_api.settings import Settings
from fieldvoice_api.store import MemoryStore

from .conftest import SCHEMAS, jwks

SPEC = yaml.safe_load((SCHEMAS / "openapi.yaml").read_text())
METHODS = {"get", "put", "post", "delete", "patch", "head"}


def app():
    return create_app(Settings(check_db_role=False, receipt_key_secret="x"), store=MemoryStore(), keys=StaticKeySource(jwks()))


def spec_operations() -> dict[str, tuple[str, str, frozenset[str]]]:
    out = {}
    for path, item in SPEC["paths"].items():
        for method, op in item.items():
            if method in METHODS:
                scopes = frozenset(s for req in op["security"] for v in req.values() for s in v)
                out[op["operationId"]] = (method.upper(), API_PREFIX + path, scopes)
    return out


def all_routes():
    """The app's own routes plus those of the routers it includes under /api/v1."""
    yield from ((r.path, r) for r in app().routes if isinstance(r, APIRoute))
    for module in (sessions, devices, reports, telemetry, support, faults, events, config, dataimport, assets,
                   setup, accuracy_api, crewalerts, operations, photos, signoffs, guides, mutualaid,
                   triage, attention, patrol, reportview, kpis, materialuse, fleet, layers, tiles, summaries,
                   exports, stormpdf, giskeys, ogc, audit_api, evidence, breakglass, retention, drill, licence,
                   webkeys, me, verification, scouterstate, roster, feed, messages, recommend, links, analysis,
                   protocols, imagery, weatherpull, publicdata, revocation, apprelease, search, situation, digestdraft):
        yield from ((API_PREFIX + r.path, r) for r in module.router.routes)


def app_operations() -> dict[str, tuple[str, str, frozenset[str]]]:
    out = {}
    for path, route in all_routes():
        if path in PUBLIC_ROUTES:
            continue
        scopes = [getattr(d.call, "accepted_scopes", None) for d in route.dependant.dependencies]
        scopes = [s for s in scopes if s is not None] or [frozenset()]  # no require(): `security: []`
        assert len(scopes) == 1, f"{route.path}: a route has at most one require(...)"
        for method in route.methods:
            out[route.operation_id] = (method, path, scopes[0])
    return out


def test_app_implements_every_operation_with_the_declared_scopes():
    assert app_operations() == spec_operations()


def test_only_health_routes_are_public():
    paths = {path for path, _ in all_routes()}
    assert paths - {p for _, p, _ in spec_operations().values()} == PUBLIC_ROUTES


def test_the_attestation_challenge_guest_enrolment_and_wipe_acks_are_the_only_unauthenticated_operations():
    # The phone fetches the challenge before it has a key or a token (T5.3); a visiting worker redeems an
    # enrolment code before they have an account (plan 3.7).
    # A wiped phone acknowledges with its device key's signature, its tokens gone (T8.19).
    assert sorted(op for op, (_, _, scopes) in spec_operations().items() if not scopes) == [
        "enrolGuest", "getAttestationChallenge", "postWipeAck"]
