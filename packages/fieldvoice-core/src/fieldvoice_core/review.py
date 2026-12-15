"""Review bundle: GET /sessions/{sid}/result (/schemas/review-bundle.schema.json)."""

from __future__ import annotations

from typing import Annotated, Any, Literal

from pydantic import BaseModel, ConfigDict, Field

Unit = Annotated[float, Field(ge=0, le=1)]
LonLat = tuple[Annotated[float, Field(ge=-180, le=180)], Annotated[float, Field(ge=-90, le=90)]]


class _Open(BaseModel):
    model_config = ConfigDict(extra="allow", frozen=True)


class SessionState(_Open):
    id: Annotated[str, Field(pattern=r"^[0-9A-HJKMNP-TV-Z]{26}$")]
    state: Literal["receiving", "queued", "processing", "processed", "failed"]
    stage: str | None = None
    outcome: Literal["report", "answer", "command", "empty"] | None = None
    poll_after_s: Annotated[int, Field(ge=1)] | None = None


class Word(_Open):
    w: str
    t_ms: Annotated[int, Field(ge=0)]
    end_ms: Annotated[int, Field(ge=0)] | None = None
    conf: Unit | None = None


class Segment(_Open):
    idx: Annotated[int, Field(ge=0)]
    start_ms: Annotated[int, Field(ge=0)]
    end_ms: Annotated[int, Field(ge=0)]
    text: str
    words: list[Word] | None = None


class Transcript(_Open):
    id: str
    kind: Literal["draft", "final", "human"]
    engine: str
    segments: list[Segment]


class Evidence(_Open):
    text: str
    start_ms: Annotated[int, Field(ge=0)]
    end_ms: Annotated[int, Field(ge=0)]


class Slot(_Open):
    key: str
    label: str
    display: str
    confidence: Unit
    editable: bool
    evidence: Evidence | None = None


class GeoPoint(_Open):
    type: Literal["Point"]
    coordinates: LonLat


class GeoPolygon(_Open):
    type: Literal["Polygon"]
    coordinates: list[Annotated[list[LonLat], Field(min_length=4)]]


class GeoLine(_Open):
    type: Literal["LineString"]
    coordinates: Annotated[list[LonLat], Field(min_length=2)]


class ReportLocation(_Open):
    verdict: Literal["pin", "cloud", "candidates", "corridor", "unresolved"]
    point: GeoPoint | None = None
    radius68_m: Annotated[float, Field(ge=0)] | None = None
    radius95_m: Annotated[float, Field(ge=0)] | None = None
    region68: GeoPolygon | None = None
    region95: GeoPolygon | None = None
    corridor: GeoLine | None = None
    candidates: list[GeoPoint] | None = None
    explanation: str | None = None

    def model_post_init(self, _: Any) -> None:
        needs = {
            "pin": ("point", "radius68_m"),
            "cloud": ("point", "region68", "region95"),
            "candidates": ("candidates",),
            "corridor": ("corridor",),
        }.get(self.verdict, ())
        missing = [f for f in needs if getattr(self, f) is None]
        if missing:
            raise ValueError(f"verdict {self.verdict!r} needs {missing}")


class Confidence(_Open):
    overall: Unit
    asr_mean: Unit | None = None
    low_conf_word_share: Unit | None = None
    geo: Unit | None = None


class Implicit(_Open):
    kind: Literal["implicit"]
    undo_seconds: Annotated[int, Field(ge=1)] | None = None


class Explicit(_Open):
    kind: Literal["explicit"]
    offer_escalation: bool | None = None


class AskSlot(_Open):
    kind: Literal["ask_slot"]
    slot: str
    heard: str


class ScreenOnly(_Open):
    kind: Literal["screen_only"]


class AnswerPolicy(_Open):
    kind: Literal["answer"]
    citation: str


ReviewPolicy = Annotated[Implicit | Explicit | AskSlot | ScreenOnly | AnswerPolicy, Field(discriminator="kind")]


class Report(_Open):
    id: str
    version: Annotated[int, Field(ge=1)]
    type: Annotated[str, Field(pattern=r"^[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)+@[0-9]+\.[0-9]+\.[0-9]+$")]
    severity: Literal["info", "low", "medium", "high", "critical"]
    urgent: bool
    review_state: Literal["machine_draft", "pending_review", "confirmed", "auto_accepted", "withdrawn"]
    fields: dict[str, Any]
    slots: list[Slot]
    confidence: Confidence
    review_policy: ReviewPolicy
    spoken_summary: str
    auto_accept_eligible: bool | None = None
    title: str | None = None
    location: ReportLocation | None = None


class Citation(_Open):
    doc_id: str
    version: str
    section_path: str
    quote: str


class Answer(_Open):
    question: str
    covered: bool
    refused: bool
    citations: list[Citation]
    answer: str | None = None


class ReviewBundle(_Open):
    session: SessionState
    reports: list[Report]
    transcript: Transcript | None = None
    answer: Answer | None = None
