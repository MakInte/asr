package fieldvoice.ui.review

import fieldvoice.capture.sdk.review.QueueReport
import fieldvoice.capture.sdk.review.ReportPhase
import fieldvoice.capture.sdk.review.ReviewView
import fieldvoice.core.model.review.ReviewPolicy
import fieldvoice.core.model.review.Severity
import fieldvoice.core.model.review.TranscriptTokens
import fieldvoice.core.model.review.Revision
import fieldvoice.core.model.session.TrailPoint
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** What the review screen asks of the player (the app forwards it to a `PlaybackController`). */
sealed interface PlaybackCommand {
    data class PlayFrom(val ms: Long) : PlaybackCommand
    data object Pause : PlaybackCommand
    data class SeekBy(val ms: Long) : PlaybackCommand
    data class Speed(val x: Float) : PlaybackCommand
}

/** What tapping a chip does (04 §2.3 item 2). */
sealed interface ChipAction {
    /** A text field: `/fields/<key>` set to what the worker types ([current] prefilled). */
    data class EditText(val path: String, val current: String) : ChipAction
    /** `/fields/asset_id`: picked from the register's assets nearby, or typed (Rscribe T8.1). [assetType] ranks the list. */
    data class AssetId(val path: String, val current: String, val assetType: String?) : ChipAction
    data object Location : ChipAction
    data object Severity : ChipAction
    /** Not editable here: only its evidence can be heard. */
    data object None : ChipAction
}

data class ChipModel(
    val key: String,
    val label: String,
    val display: String,
    val unsure: Boolean,
    val edited: Boolean,
    val evidenceMs: Long?,
    val action: ChipAction,
)

/** The screen's pure decisions, kept out of the composables so they can be tested on their own. */
object ReviewModel {
    /** A slot below this confidence is flagged "check this" (04 §1.4 confidence gating). */
    const val UNSURE_SLOT = 0.6

    /** Below this overall confidence the header says "Best guess · check it"; at or above, nothing. */
    const val BEST_GUESS_BELOW = 0.8

    fun bestGuess(overall: Double) = overall < BEST_GUESS_BELOW

    /**
     * The place names in the server's explanation of a multi-modal location, by candidate letter: "A,
     * Griggs Reservoir substation (70%), and B, Antrim Lake substation (30%)" gives A and B their names.
     * A letter the sentence doesn't name is left out (the button says "Pick A").
     */
    fun candidateNames(explanation: String?): Map<String, String> =
        CANDIDATE.findAll(explanation.orEmpty()).associate { it.groupValues[1] to it.groupValues[2].trim() }

    private val CANDIDATE = Regex("""\b([A-Z]),\s+([^,()]+?)\s*\(\d+\s*%\)""")

    /** The field the asset picker edits; the server's verifier checks it against the register. */
    const val ASSET_ID = "asset_id"

    /** Played from this long before a tapped word (04 §2.3 item 4). */
    const val PRE_ROLL_MS = 1000L

    fun chips(v: ReviewView, severityLabel: String, severityDisplay: String): List<ChipModel> {
        val r = v.item.report
        val slots = r.slots.map { s ->
            val path = Revision.fieldPath(s.key)
            val field = r.fields[s.key]
            val text = when {
                s.key == "location" -> null
                !r.fields.containsKey(s.key) || !s.editable -> null
                field is JsonNull -> ""
                field is JsonPrimitive && field.isString -> field.content
                else -> null
            }
            val action = when {
                s.key == "location" -> ChipAction.Location
                s.key == ASSET_ID && text != null ->
                    ChipAction.AssetId(path, text, (r.fields["asset_type"] as? JsonPrimitive)?.takeIf { it.isString }?.content)
                text != null -> ChipAction.EditText(path, text)
                else -> ChipAction.None
            }
            val edited = path in v.edited || (s.key == "location" && "/location" in v.edited)
            // An edited field shows what the worker set, not the server's sentence about the old value.
            val display = if (edited && text != null) text.ifEmpty { "—" } else s.display
            ChipModel(s.key, s.label, display, !edited && s.confidence < UNSURE_SLOT, edited, s.evidence?.startMs, action)
        }
        return slots + ChipModel("severity", severityLabel, severityDisplay, false, "/severity" in v.edited, null, ChipAction.Severity)
    }

    /** A worker may raise the severity; only a supervisor lowers it (09 §2.3 R5: the server refuses). */
    fun severityChoices(current: Severity): List<Pair<Severity, Boolean>> = Severity.entries.map { it to (it.ordinal >= current.ordinal) }

    /** Press-and-hold for high severity, against pocket and glove mis-taps (04 §2.3 item 7). */
    fun holdToConfirm(s: Severity) = s.ordinal >= Severity.HIGH.ordinal

    /** Batch confirm from the queue: below high severity and not held by a conflict (04 §2.3 item 7 holds the rest). */
    fun batchConfirmable(r: QueueReport) = !holdToConfirm(r.severity) && !r.conflict && !r.answer

    /** A report type id as words when the report has no title: `utility.pole_damage@1.0.0` → "Pole damage". */
    fun typeName(type: String): String =
        type.substringBefore('@').substringAfterLast('.').replace('_', ' ').replaceFirstChar { it.titlecase() }

    fun canDecide(v: ReviewView) = (v.phase == ReportPhase.NEEDS_REVIEW || v.phase == ReportPhase.DRAFT) && !v.conflict && !isAnswer(v)

    fun canEdit(v: ReviewView) = v.phase != ReportPhase.DISCARDED && !v.conflict && !isAnswer(v)

    /** A Q&A answer (04 §1.4): read back, never confirmed or edited; the server refuses both (09 §2.3 R4). */
    fun isAnswer(v: ReviewView) = v.item.report.reviewPolicy is ReviewPolicy.AnswerPolicy

    /** What an answer says, and where it comes from (the policy's citation); null if [v] isn't an answer. */
    fun answer(v: ReviewView): Pair<String, String>? {
        val policy = v.item.report.reviewPolicy as? ReviewPolicy.AnswerPolicy ?: return null
        val said = v.item.report.spokenSummary.trim()
        val text = said.ifBlank { v.item.answer?.answer?.trim().orEmpty() }
        return text to policy.citation.trim()
    }

    fun offersEscalation(v: ReviewView) = (v.item.report.reviewPolicy as? ReviewPolicy.Explicit)?.offerEscalation == true

    fun lowConfidence(conf: Double?) = conf != null && conf < TranscriptTokens.LOW_CONFIDENCE

    /**
     * Distance (m) and average speed (m/s, null if unknown) of the track; null for fewer than two points.
     * A fix counts only once it is further from the last counted one than either fix's accuracy, so a
     * phone sitting still doesn't add up its GPS wander as "moved 70 ft".
     */
    fun movement(track: List<TrailPoint>): Pair<Double, Double?>? {
        if (track.size < 2) return null
        var d = 0.0
        var anchor = track.first()
        for (p in track.drop(1)) {
            val step = haversine(anchor.lat, anchor.lon, p.lat, p.lon)
            if (step > maxOf(anchor.accM ?: 0.0, p.accM ?: 0.0)) { d += step; anchor = p }
        }
        val secs = (track.last().tMonoNs - track.first().tMonoNs) / 1e9
        return d to (if (secs > 0) d / secs else null)
    }

    private fun haversine(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6_371_008.8
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2) * sin(dLat / 2) + cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2) * sin(dLon / 2)
        return 2 * r * atan2(sqrt(a), sqrt(1 - a))
    }
}
