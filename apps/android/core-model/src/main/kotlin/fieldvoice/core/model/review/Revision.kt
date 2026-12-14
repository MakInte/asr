package fieldvoice.core.model.review

import fieldvoice.core.model.ReportId
import fieldvoice.core.model.RevisionId
import fieldvoice.core.model.SessionId
import kotlinx.serialization.json.JsonElement

/**
 * A change the user made to a report (08 §6.4), produced by the voice dialog ([ReviewDialog]) and the
 * review screen (T4.6). Neither calls the network: T4.5's outbox sends them in order, [id] doubling as
 * the Idempotency-Key. A confirm or discard goes to `/confirmations`; an edit ([FieldEdit], [PinMove],
 * [WordFix]) to `/revisions`.
 */
sealed interface Revision {
    val id: RevisionId
    val reportId: ReportId
    /** The report version the user saw; a 409 rebases or conflicts on it (08 §6.5). */
    val baseVersion: Int

    /** [implicit]: the undo window ran out without a "cancel". [escalate]: "confirm and alert dispatch". */
    data class Confirm(
        override val id: RevisionId, override val reportId: ReportId, override val baseVersion: Int,
        val implicit: Boolean, val escalate: Boolean, val via: Via,
    ) : Revision

    /** Soft on the server; restorable for 24 h. */
    data class Discard(
        override val id: RevisionId, override val reportId: ReportId, override val baseVersion: Int, val via: Via,
    ) : Revision

    /** The answer to a slot question, recorded as its own mini-session; the server re-extracts [slot]. */
    data class SlotAudio(
        override val id: RevisionId, override val reportId: ReportId, override val baseVersion: Int,
        val slot: String, val session: SessionId,
    ) : Revision

    /**
     * A new value for the report member at [path], a JSON pointer: `/severity`, `/type` (a report type
     * id such as `utility.hazard@1.0.0`) or `/fields/<key>`. The API has its own op for severity and type,
     * and only a supervisor may lower a severity (a worker's lower one is refused, 403).
     */
    data class FieldEdit(
        override val id: RevisionId, override val reportId: ReportId, override val baseVersion: Int,
        val path: String, val value: JsonElement,
    ) : Revision

    /** The worker moved the pin (or picked a candidate): the location becomes this point, user-set (04 §3.3 rule 6). */
    data class PinMove(
        override val id: RevisionId, override val reportId: ReportId, override val baseVersion: Int,
        val lat: Double, val lon: Double,
    ) : Revision

    /**
     * Words [fromWord] until [toWord] (exclusive) of transcript [transcriptId]'s segment [segment] are
     * really [text]. Words are the segment text split on whitespace, as the server counts them.
     */
    data class WordFix(
        override val id: RevisionId, override val reportId: ReportId, override val baseVersion: Int,
        val transcriptId: String, val segment: Int, val fromWord: Int, val toWord: Int, val text: String,
    ) : Revision

    enum class Via { VOICE, SCREEN, NOTIFICATION }

    companion object {
        const val SEVERITY = "/severity"
        const val TYPE = "/type"
        fun fieldPath(key: String) = "/fields/" + key.replace("~", "~0").replace("/", "~1")
    }
}
