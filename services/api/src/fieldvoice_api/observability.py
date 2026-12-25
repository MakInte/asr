"""OpenTelemetry metrics (plan 13 T5.18, 09 §8, 07 §7).

The API's own side: how long a Session took from the speaker's last word to a committed report, and from
finalize to that report. Exported over OTLP/HTTP to the collector at `FV_OTEL_ENDPOINT`; with no endpoint
the instruments are no-ops. `session_id` and `org_id` are never attributes (09 §8: cardinality), and no
attribute carries content: `urgent` is a boolean and `outcome` the bundle's closed enum.

Also the relay for the phone's own metrics (`POST /telemetry/metrics`, telemetry.py), which goes to the
same collector.
"""

from __future__ import annotations

import asyncio
import json
import urllib.error
import urllib.request
from datetime import datetime
from typing import Any

from opentelemetry.metrics import NoOpMeterProvider
from opentelemetry.sdk.metrics import MeterProvider
from opentelemetry.sdk.metrics.export import MetricReader, PeriodicExportingMetricReader
from opentelemetry.sdk.resources import Resource
from pydantic import ValidationError

from fieldvoice_core.session import SessionManifest, speech_end_utc_ms

# Seconds. 07 §7's target is under 60 s online; the tail covers a phone that was offline for hours.
LATENCY_BUCKETS_S = [1, 2, 5, 10, 20, 30, 60, 120, 300, 600, 1800, 3600, 4 * 3600, 24 * 3600]
OUTCOMES = {"report", "answer", "command", "empty"}  # review-bundle session.outcome


class Metrics:
    """The API's instruments. Build with a [MeterProvider] (tests pass one over an in-memory reader)."""

    def __init__(self, provider: MeterProvider | None = None) -> None:
        self.provider = provider
        meter = (provider or NoOpMeterProvider()).get_meter("fieldvoice.api", "1")
        # Prometheus names (09 §8): fv_speech_end_to_report_seconds, fv_session_e2e_seconds.
        self.speech_end_to_report = meter.create_histogram(
            "fv.speech_end_to_report", unit="s",
            description="Phone end of speech (from the manifest, as the phone computes it) to the report committed",
            explicit_bucket_boundaries_advisory=LATENCY_BUCKETS_S)
        self.session_e2e = meter.create_histogram(
            "fv.session_e2e", unit="s", description="Session finalized to its report committed",
            explicit_bucket_boundaries_advisory=LATENCY_BUCKETS_S)

    def report_committed(self, session: dict[str, Any], outcome: str | None, now: datetime) -> None:
        """A Session's result was stored (the stub's first fetch today; the pipeline's commit later).

        End of speech is the phone's wall clock: a phone whose clock runs ahead gives a negative value,
        which is dropped rather than clamped (the pipeline's clock fit, 09 §8, will correct it). A Session
        that isn't finalized yet has neither a manifest nor a finalize time, so nothing is recorded.
        """
        attrs = {"urgent": bool(session.get("urgent")), "outcome": outcome if outcome in OUTCOMES else "other"}
        finalized = session.get("finalized_at")
        if finalized is not None:
            self.session_e2e.record(max(0.0, (now - finalized).total_seconds()), attrs)
        if session.get("manifest") is None:
            return
        try:
            end_ms = speech_end_utc_ms(SessionManifest.model_validate(session["manifest"]))
        except (ValidationError, ValueError, KeyError):
            return
        latency = now.timestamp() - end_ms / 1000
        if latency >= 0:
            self.speech_end_to_report.record(latency, {"urgent": attrs["urgent"]})

    def shutdown(self) -> None:
        if self.provider is not None:
            self.provider.shutdown()


def make_metrics(endpoint: str | None, interval_ms: int, reader: MetricReader | None = None) -> Metrics:
    """The exporter when an endpoint is set (or [reader] in tests); otherwise no-op instruments."""
    if reader is None and not endpoint:
        return Metrics()
    if reader is None:
        from opentelemetry.exporter.otlp.proto.http.metric_exporter import OTLPMetricExporter

        reader = PeriodicExportingMetricReader(
            OTLPMetricExporter(endpoint=endpoint.rstrip("/") + "/v1/metrics"), export_interval_millis=interval_ms)
    resource = Resource.create({"service.name": "fieldvoice-api"})
    return Metrics(MeterProvider(resource=resource, metric_readers=[reader]))


class RelayUnavailable(Exception):
    """The collector didn't take the batch: the phone keeps it and retries."""


class OtlpRelay:
    """Passes a checked phone batch to the collector's OTLP/HTTP JSON endpoint. Blocking urllib in a thread."""

    def __init__(self, endpoint: str | None, timeout_s: float = 5.0) -> None:
        self.url = endpoint.rstrip("/") + "/v1/metrics" if endpoint else None
        self.timeout = timeout_s

    def _post(self, body: bytes) -> None:
        req = urllib.request.Request(self.url, data=body, method="POST",
                                     headers={"Content-Type": "application/json"})
        try:
            with urllib.request.urlopen(req, timeout=self.timeout) as r:
                r.read()
        except urllib.error.HTTPError as e:
            raise RelayUnavailable(f"collector answered {e.code}") from e
        except (urllib.error.URLError, TimeoutError, OSError) as e:
            raise RelayUnavailable(f"collector: {e}") from e

    async def forward(self, batch: dict[str, Any]) -> bool:
        """True when sent; False when no collector is configured (the batch is dropped)."""
        if self.url is None:
            return False
        await asyncio.to_thread(self._post, json.dumps(batch, separators=(",", ":")).encode())
        return True
