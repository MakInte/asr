"""RFC 9457 problem responses with the stable `code` strings of 09 §2.5."""

from __future__ import annotations

from typing import Any

from fastapi import Request
from fastapi.responses import JSONResponse

TITLES = {
    400: "Bad request", 401: "Unauthenticated", 403: "Forbidden", 404: "Not found", 405: "Method not allowed",
    409: "Conflict", 412: "Precondition failed", 413: "Payload too large", 415: "Unsupported media type", 422: "Unprocessable content",
    428: "Precondition required", 429: "Too many requests", 503: "Service unavailable",
}


class ApiError(Exception):
    def __init__(self, status: int, code: str, detail: str | None = None, *,
                 errors: list[dict[str, str]] | None = None, headers: dict[str, str] | None = None,
                 extra: dict[str, Any] | None = None):
        super().__init__(f"{status} {code}: {detail}")
        self.status, self.code, self.detail, self.errors, self.headers = status, code, detail, errors, headers
        self.extra = extra or {}  # RFC 9457 extension members, e.g. the current report on 412


def not_found(detail: str = "no such resource") -> ApiError:
    # Also for another org's (or another worker's) ids: existence must not leak (12 R9).
    return ApiError(404, "not_found", detail)


def unavailable(detail: str) -> ApiError:
    return ApiError(503, "dependency_unavailable", detail, headers={"Retry-After": "5"})


def problem(request: Request, err: ApiError) -> JSONResponse:
    body: dict[str, Any] = {
        "type": f"https://errors.fieldvoice.invalid/{err.code}",
        "title": TITLES.get(err.status, "Error"),
        "status": err.status,
        "code": err.code,
        "request_id": getattr(request.state, "request_id", None),
    }
    if err.detail:
        body["detail"] = err.detail
    if err.errors:
        body["errors"] = err.errors
    for k, v in err.extra.items():
        body.setdefault(k, v)
    headers = dict(err.headers or {})
    if err.status == 401:
        headers.setdefault("WWW-Authenticate", 'Bearer realm="fieldvoice"')
    return JSONResponse(body, status_code=err.status, headers=headers, media_type="application/problem+json")
