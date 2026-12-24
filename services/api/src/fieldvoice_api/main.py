"""FastAPI app: `uvicorn fieldvoice_api.main:app` (settings from FV_* env), or `create_app(...)` in tests."""

from __future__ import annotations

import uuid
from contextlib import asynccontextmanager

from fastapi import FastAPI, Request
from opentelemetry.sdk.metrics.export import MetricReader
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from starlette.exceptions import HTTPException as StarletteHTTPException

from . import (accuracy_api, analysis, assets, attention, audit_api, breakglass, config, crewalerts, dataimport, devices, drill, events, feed, imagery,
               evidence, exports, faults, fleet, giskeys, guides, kpis, layers, licence, materialuse, messages,
               links, mutualaid, ogc, operations, patrol, photos, protocols, recommend, reports, reportview, retention, roster, scouterstate, search, sessions, setup, signoffs, situation, digestdraft,
               stormpdf, summaries, support, telemetry, tiles, triage, verification, weatherpull, webkeys, me, publicdata, revocation, apprelease)
from .guests import GuestAccounts
from .guests import from_settings as guest_accounts
from .attestation import Attestor, Challenges, parse_apps, revocation_list
from .auth import JwksKeySource, KeySource, Verifier
from .db import Database
from .dpop import DpopChecker
from .observability import OtlpRelay, make_metrics
from .problems import ApiError, problem
from .settings import Settings
from .signing import ReceiptKeys
from .store import FileStore, ObjectStore, S3Store
from .stub import FixtureCatalog, find_fixtures_dir
from .unwrap import HttpUnwrapper, Unwrapper

API_PREFIX = "/api/v1"
PUBLIC_ROUTES = {"/healthz", "/readyz"}
HTTP_CODES = {404: "not_found", 405: "invalid_request", 413: "payload_too_large", 415: "unsupported_media_type"}


def make_store(s: Settings, *, evidence: bool = False) -> ObjectStore:
    """The upload store, or with `evidence` the store for audit anchors (the Object Lock bucket)."""
    if s.store == "file":
        return FileStore(s.file_store_root.rstrip("/") + ("-evidence" if evidence else ""))
    return S3Store(s.s3_evidence_bucket if evidence else s.s3_bucket, endpoint=s.s3_endpoint, region=s.s3_region,
                   access_key_id=s.s3_access_key_id, secret_access_key=s.s3_secret_access_key)


def create_app(settings: Settings | None = None, *, store: ObjectStore | None = None,
               keys: KeySource | None = None,
               attestor: Attestor | None = None, unwrapper: Unwrapper | None = None,
               metric_reader: MetricReader | None = None, relay: OtlpRelay | None = None,
               guests: GuestAccounts | None = None) -> FastAPI:
    settings = settings or Settings()

    @asynccontextmanager
    async def lifespan(app: FastAPI):
        await app.state.db.open()
        if settings.check_db_role:
            await app.state.db.check_runtime_role()
        app.state.events.start()
        yield
        await app.state.events.close()
        await app.state.db.close()
        app.state.metrics.shutdown()

    app = FastAPI(title="Rscribe API", version="1.0.0", lifespan=lifespan, openapi_url=None, docs_url=None,
                  redoc_url=None)  # schemas/openapi.yaml is the contract, not the generated one
    app.state.settings = settings
    app.state.db = Database(settings.database_url, settings.db_pool_max)
    app.state.events = events.EventHub(app.state.db, settings.events_poll_s)
    app.state.store = store or make_store(settings)
    app.state.pipeline = settings.pipeline
    app.state.guests = guests or guest_accounts(settings)   # plan 3.7; None: guest enrolment answers 503
    app.state.fixtures = FixtureCatalog(find_fixtures_dir(settings.stub_fixtures_dir), settings.stub_rotation_names) if settings.stub_reports else None
    app.state.dpop = DpopChecker(
        iat_window=settings.dpop_iat_window_s, nonce_ttl=settings.dpop_nonce_ttl_s,
        require_nonce=settings.dpop_require_nonce,
        nonce_secret=settings.dpop_nonce_secret.encode() if settings.dpop_nonce_secret else None)
    app.state.attestor = attestor or Attestor(
        challenges=Challenges(settings.dpop_nonce_secret.encode() if settings.dpop_nonce_secret else None,
                              settings.attestation_challenge_ttl_s),
        status=revocation_list(settings.attestation_status_file, settings.attestation_status_url),
        apps=parse_apps(settings.attestation_apps),
        allow_software=settings.attestation_allow_software)
    if not settings.receipt_key_secret:
        raise RuntimeError("FV_RECEIPT_KEY_SECRET is required: it derives the orgs' receipt-signing keys (T5.4)")
    app.state.receipt_keys = ReceiptKeys(settings.receipt_key_secret)
    # Hardened mode (T5.8): the private upload keys stay in the unwrap service, never in this process.
    app.state.unwrapper = unwrapper or (HttpUnwrapper(settings.unwrap_url, settings.unwrap_token or "")
                                        if settings.unwrap_url else None)
    # Metrics (T5.18): the API's own, and the relay for the phone's, both to the collector.
    app.state.metrics = make_metrics(settings.otel_endpoint, settings.otel_export_interval_ms, metric_reader)
    app.state.relay = relay or OtlpRelay(settings.otel_endpoint)
    app.state.verifier = Verifier(keys or JwksKeySource(settings.jwks_url), issuer=settings.oidc_issuer,
                                  audience=settings.oidc_audience, algorithms=settings.oidc_algorithms,
                                  dpop=app.state.dpop)

    @app.middleware("http")
    async def request_ids(request: Request, call_next):
        incoming = request.headers.get("x-request-id", "")
        request.state.request_id = incoming if 0 < len(incoming) <= 64 and incoming.isprintable() else uuid.uuid4().hex
        response = await call_next(request)
        response.headers["X-Request-Id"] = request.state.request_id
        # The nonce for the client's next DPoP proof (RFC 9449 §8.2); a 401 use_dpop_nonce already set one.
        response.headers.setdefault("DPoP-Nonce", app.state.dpop.nonces.current())
        return response

    @app.exception_handler(ApiError)
    async def api_error(request: Request, exc: ApiError):
        return problem(request, exc)

    @app.exception_handler(RequestValidationError)
    async def invalid(request: Request, exc: RequestValidationError):
        errors = [{"pointer": "/" + "/".join(str(p) for p in e["loc"]), "message": e["msg"]} for e in exc.errors()]
        return problem(request, ApiError(400, "invalid_request", "request does not match the API", errors=errors[:50]))

    @app.exception_handler(StarletteHTTPException)
    async def http_error(request: Request, exc: StarletteHTTPException):
        return problem(request, ApiError(exc.status_code, HTTP_CODES.get(exc.status_code, "invalid_request"),
                                         str(exc.detail)))

    @app.get("/healthz", include_in_schema=False)
    async def healthz():
        return {"ok": True}

    @app.get("/readyz", include_in_schema=False)
    async def readyz():
        async with app.state.db.tx() as conn:
            await conn.execute("SELECT 1")
        await app.state.store.ping()
        return JSONResponse({"ok": True})

    for module in (sessions, devices, reports, telemetry, support, faults, events, config, dataimport, assets, setup,
                   accuracy_api, crewalerts, operations, photos, signoffs, guides, mutualaid, triage, attention, situation, digestdraft, patrol,
                   reportview, search, kpis, materialuse, fleet, layers, tiles, summaries, exports,
                   stormpdf, giskeys, ogc, audit_api, evidence, breakglass, retention, drill, licence, webkeys, me,
                   verification, scouterstate, roster, feed, messages, recommend, links, analysis, protocols, imagery, weatherpull, publicdata,
                   revocation, apprelease):   # after devices: GET /devices/{device_id} must not shadow /devices/attestation-challenge
        app.include_router(module.router, prefix=API_PREFIX)
    return app


def __getattr__(name: str):
    # `uvicorn fieldvoice_api.main:app` builds the app from the environment on first access.
    if name == "app":
        global app
        app = create_app()
        return app
    raise AttributeError(name)
