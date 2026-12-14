package fieldvoice.core.model.review

import fieldvoice.core.model.ReportId
import fieldvoice.core.model.RevisionId
import fieldvoice.core.model.SessionId

/**
 * A change the user made to a report (08 §6.4), produced by the voice dialog ([ReviewDialog]) and,
 * from T4.6, the review screen. Neither calls the network: T4.5's outbox sends them in order as
 * `POST /v1/reports/{id}/revisions` (08 §6.5), [id] doubling as the Idempotency-Key.
 *
 * Only the kinds the voice dialog makes are here; the screen's `FieldEdit`, `PinMove` and `WordFix`
 * come with T4.6.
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

    enum class Via { VOICE, SCREEN, NOTIFICATION }
}
