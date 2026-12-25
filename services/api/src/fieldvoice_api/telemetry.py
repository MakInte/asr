"""The phone's metrics (plan 13 T5.18, 07 §7): `POST /telemetry/metrics`, checked, then passed to the collector.

The body is phone-metrics.schema.json, an OTLP/HTTP JSON subset that has no room for content: a closed list
of metric names and units, boolean attributes, and a resource that names the app version and Android level.
The models below mirror the schema (extra fields forbidden) and [check] adds what a schema can't say: the
histogram adds up. The batch the collector gets is the parsed model, re-serialised, never the raw body.
"""

from __future__ import annotations

import re
from typing import Annotated, Literal

from fastapi import APIRouter, Depends, Request
from fastapi.responses import JSONResponse
from pydantic import BaseModel, ConfigDict, Field, ValidationError

from .auth import READ, UPLOAD
from .db import Principal
from .deps import require
from .observability import RelayUnavailable
from .problems import ApiError, unavailable
from .sessions import read_json, require_media_type, validation_errors

router = APIRouter(tags=["telemetry"])

MAX_METRICS_BYTES = 256 * 1024

#: name → (unit, the attribute keys it may carry). The schema's `metric` oneOf, in the same order.
PHONE_METRICS: dict[str, tuple[str, frozenset[str]]] = {
    "fv.phone.speech_end_to_report": ("ms", frozenset({"urgent"})),
    "fv.phone.upload_queue_lag": ("ms", frozenset({"urgent"})),
    "fv.phone.shift_battery_used": ("%", frozenset({"charged"})),
    "fv.phone.shift_duration": ("min", frozenset()),
}
RESOURCE_ATTRIBUTES: dict[str, re.Pattern[str]] = {
    "service.name": re.compile(r"fieldvoice-android"),
    "service.version": re.compile(r"[0-9A-Za-z][0-9A-Za-z.+_-]{0,31}"),
    "os.version": re.compile(r"[1-9][0-9]{1,2}"),
}

U64 = Annotated[str, Field(pattern=r"^(0|[1-9][0-9]{0,19})$")]
NonNegative = Annotated[float, Field(ge=0, allow_inf_nan=False)]


class _Closed(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)


class StringValue(_Closed):
    stringValue: str  # noqa: N815 (OTLP/JSON field names)


class BoolValue(_Closed):
    boolValue: bool  # noqa: N815


class StringAttribute(_Closed):
    key: str
    value: StringValue


class BoolAttribute(_Closed):
    key: str
    value: BoolValue


class HistogramPoint(_Closed):
    attributes: Annotated[list[BoolAttribute], Field(max_length=1)] = []
    startTimeUnixNano: U64  # noqa: N815
    timeUnixNano: U64  # noqa: N815
    count: U64
    sum: NonNegative
    min: NonNegative | None = None
    max: NonNegative | None = None
    bucketCounts: Annotated[list[U64], Field(min_length=1, max_length=33)]  # noqa: N815
    explicitBounds: Annotated[list[NonNegative], Field(max_length=32)]  # noqa: N815


class Histogram(_Closed):
    aggregationTemporality: Literal[1]  # noqa: N815 (delta)
    dataPoints: Annotated[list[HistogramPoint], Field(min_length=1, max_length=8)]  # noqa: N815


class Metric(_Closed):
    name: str
    unit: str
    histogram: Histogram


class Scope(_Closed):
    name: Literal["fieldvoice.phone"]
    version: Annotated[str, Field(pattern=r"^[0-9]{1,3}$")] | None = None


class ScopeMetrics(_Closed):
    scope: Scope
    metrics: Annotated[list[Metric], Field(min_length=1, max_length=16)]


class Resource(_Closed):
    attributes: Annotated[list[StringAttribute], Field(max_length=3)]


class ResourceMetrics(_Closed):
    resource: Resource
    scopeMetrics: Annotated[list[ScopeMetrics], Field(min_length=1, max_length=1)]  # noqa: N815


class PhoneMetrics(_Closed):
    resourceMetrics: Annotated[list[ResourceMetrics], Field(min_length=1, max_length=1)]  # noqa: N815


def check(batch: PhoneMetrics) -> list[dict[str, str]]:
    """What the models can't say: known names, units and attribute keys, and histograms that add up."""
    errors: list[dict[str, str]] = []

    def bad(pointer: str, message: str) -> None:
        errors.append({"pointer": pointer, "message": message})

    rm = batch.resourceMetrics[0]
    seen: set[str] = set()
    for i, a in enumerate(rm.resource.attributes):
        pattern = RESOURCE_ATTRIBUTES.get(a.key)
        if pattern is None or a.key in seen or not pattern.fullmatch(a.value.stringValue):
            bad(f"/resourceMetrics/0/resource/attributes/{i}", f"resource attribute {a.key!r} is not allowed")
        seen.add(a.key)
    if "service.name" not in seen:
        bad("/resourceMetrics/0/resource/attributes", "service.name is required")
    for m_i, m in enumerate(rm.scopeMetrics[0].metrics):
        at = f"/resourceMetrics/0/scopeMetrics/0/metrics/{m_i}"
        spec = PHONE_METRICS.get(m.name)
        if spec is None:
            bad(f"{at}/name", f"unknown metric {m.name!r}")
            continue
        if m.unit != spec[0]:
            bad(f"{at}/unit", f"{m.name} is in {spec[0]}")
        for p_i, p in enumerate(m.histogram.dataPoints):
            pat = f"{at}/histogram/dataPoints/{p_i}"
            if any(a.key not in spec[1] for a in p.attributes):
                bad(f"{pat}/attributes", f"{m.name} carries only {sorted(spec[1]) or 'no attributes'}")
            bounds, counts = p.explicitBounds, [int(c) for c in p.bucketCounts]
            if len(counts) != len(bounds) + 1:
                bad(f"{pat}/bucketCounts", "one more bucket than bounds")
            if any(b >= c for b, c in zip(bounds, bounds[1:], strict=False)):
                bad(f"{pat}/explicitBounds", "bounds must increase")
            if int(p.count) < 1 or sum(counts) != int(p.count):
                bad(f"{pat}/count", "count must be the buckets' total, at least 1")
            if int(p.startTimeUnixNano) > int(p.timeUnixNano):
                bad(f"{pat}/startTimeUnixNano", "starts after it ends")
            if p.min is not None and p.max is not None and p.min > p.max:
                bad(f"{pat}/min", "min is above max")
    return errors[:50]


def points(batch: PhoneMetrics) -> int:
    return sum(len(m.histogram.dataPoints) for m in batch.resourceMetrics[0].scopeMetrics[0].metrics)


@router.post("/telemetry/metrics", operation_id="postMetrics")
async def post_metrics(request: Request, p: Principal = Depends(require(UPLOAD, READ))):
    require_media_type(request, "application/json")
    raw = await read_json(request, MAX_METRICS_BYTES)
    try:
        batch = PhoneMetrics.model_validate(raw)
    except ValidationError as e:
        raise ApiError(422, "schema_invalid_fields", "not a phone metrics batch",
                       errors=validation_errors(e)) from e
    errors = check(batch)
    if errors:
        raise ApiError(422, "schema_invalid_fields", "not a phone metrics batch", errors=errors)
    try:
        forwarded = await request.app.state.relay.forward(batch.model_dump(exclude_none=True))
    except RelayUnavailable as e:
        raise unavailable(str(e)) from e
    return JSONResponse({"points": points(batch), "forwarded": forwarded}, status_code=202)
