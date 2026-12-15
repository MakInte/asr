package fieldvoice.core.model.review

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonClassDiscriminator
import kotlinx.serialization.json.JsonObject

/** GET /sessions/{sid}/result (schemas/review-bundle.schema.json). Decode with FieldVoiceJson. */
@Serializable
data class ReviewBundle(
    val session: SessionState,
    val reports: List<Report>,
    val transcript: Transcript? = null,
    val answer: Answer? = null,
)

/**
 * What the phone keeps per report (Room `report.payloadJson`, T4.2): the report with the parts of its
 * bundle that review needs, the transcript (evidence playback, T4.6) and a Q&A answer (read-back, T4.3).
 * Phone-side only: not a wire type.
 */
@Serializable
data class ReviewItem(val report: Report, val transcript: Transcript? = null, val answer: Answer? = null)

@Serializable data class SessionState(
    val id: String,
    val state: ProcessingState,
    val stage: String? = null,
    val outcome: Outcome? = null,
    val pollAfterS: Int? = null,
)

@Serializable enum class ProcessingState {
    @SerialName("receiving") RECEIVING, @SerialName("queued") QUEUED, @SerialName("processing") PROCESSING,
    @SerialName("processed") PROCESSED, @SerialName("failed") FAILED,
}
@Serializable enum class Outcome { @SerialName("report") REPORT, @SerialName("answer") ANSWER, @SerialName("command") COMMAND, @SerialName("empty") EMPTY }

@Serializable data class Transcript(val id: String, val kind: TranscriptKind, val engine: String, val segments: List<Segment>)
@Serializable enum class TranscriptKind { @SerialName("draft") DRAFT, @SerialName("final") FINAL, @SerialName("human") HUMAN }
@Serializable data class Segment(val idx: Int, val startMs: Long, val endMs: Long, val text: String, val words: List<Word>? = null)
@Serializable data class Word(val w: String, val tMs: Long, val endMs: Long? = null, val conf: Double? = null)

@Serializable
data class Report(
    val id: String,
    val version: Int,
    /** Report type id and version, e.g. `utility.hazard@1.0.0`. */
    val type: String,
    val severity: Severity,
    val urgent: Boolean,
    val reviewState: ReviewState,
    val fields: JsonObject,
    val slots: List<Slot>,
    val confidence: Confidence,
    val reviewPolicy: ReviewPolicy,
    val spokenSummary: String,
    val autoAcceptEligible: Boolean? = null,
    val title: String? = null,
    val location: ReportLocation? = null,
)

@Serializable enum class Severity {
    @SerialName("info") INFO, @SerialName("low") LOW, @SerialName("medium") MEDIUM, @SerialName("high") HIGH, @SerialName("critical") CRITICAL,
}
@Serializable enum class ReviewState {
    @SerialName("machine_draft") MACHINE_DRAFT, @SerialName("pending_review") PENDING_REVIEW, @SerialName("confirmed") CONFIRMED,
    @SerialName("auto_accepted") AUTO_ACCEPTED, @SerialName("withdrawn") WITHDRAWN,
}

@Serializable data class Slot(
    val key: String, val label: String, val display: String, val confidence: Double, val editable: Boolean,
    val evidence: Evidence? = null,
)
@Serializable data class Evidence(val text: String, val startMs: Long, val endMs: Long)
@Serializable data class Confidence(
    val overall: Double, val asrMean: Double? = null, val lowConfWordShare: Double? = null, val geo: Double? = null,
)

@Serializable data class ReportLocation(
    val verdict: GeoVerdict,
    val point: GeoPoint? = null,
    val radius68M: Double? = null,
    val radius95M: Double? = null,
    val region68: GeoPolygon? = null,
    val region95: GeoPolygon? = null,
    val corridor: GeoLine? = null,
    val candidates: List<GeoPoint>? = null,
    val explanation: String? = null,
)
@Serializable enum class GeoVerdict {
    @SerialName("pin") PIN, @SerialName("cloud") CLOUD, @SerialName("candidates") CANDIDATES,
    @SerialName("corridor") CORRIDOR, @SerialName("unresolved") UNRESOLVED,
}

/** GeoJSON geometries. `coordinates` are [lon, lat]. */
@Serializable data class GeoPoint(val type: String, val coordinates: List<Double>)
@Serializable data class GeoPolygon(val type: String, val coordinates: List<List<List<Double>>>)
@Serializable data class GeoLine(val type: String, val coordinates: List<List<Double>>)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
@JsonClassDiscriminator("kind")
sealed interface ReviewPolicy {
    @Serializable @SerialName("implicit") data class Implicit(val undoSeconds: Int? = null) : ReviewPolicy
    @Serializable @SerialName("explicit") data class Explicit(val offerEscalation: Boolean? = null) : ReviewPolicy
    @Serializable @SerialName("ask_slot") data class AskSlot(val slot: String, val heard: String) : ReviewPolicy
    @Serializable @SerialName("screen_only") data object ScreenOnly : ReviewPolicy
    /** A Q&A answer: read back, never "confirmed". */
    @Serializable @SerialName("answer") data class AnswerPolicy(val citation: String) : ReviewPolicy
}

@Serializable data class Answer(
    val question: String, val covered: Boolean, val refused: Boolean, val citations: List<Citation>, val answer: String? = null,
)
@Serializable data class Citation(val docId: String, val version: String, val sectionPath: String, val quote: String)
