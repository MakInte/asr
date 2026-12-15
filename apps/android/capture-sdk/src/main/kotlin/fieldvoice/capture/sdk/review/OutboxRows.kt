package fieldvoice.capture.sdk.review

import fieldvoice.core.model.review.Revision
import fieldvoice.core.model.review.Severity
import fieldvoice.core.model.review.GeoPoint
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.storage.db.RevisionOutboxEntity
import fieldvoice.sync.api.ConfirmationAction
import fieldvoice.sync.api.ConfirmationChannel
import fieldvoice.sync.api.ConfirmationRequest
import fieldvoice.sync.api.RevisionOp
import fieldvoice.sync.api.RevisionRequest
import fieldvoice.sync.review.OutboxKind
import kotlinx.serialization.json.JsonPrimitive

/** What each [Revision] becomes in the outbox (`RevisionSender` sends the rows). */
object OutboxRows {
    /**
     * The row for [r]:
     * - confirm / discard: a 08 §6.5 confirmation; "confirm and alert dispatch" is its own kind
     *   ([OutboxKind.ESCALATE]), sent as a confirm, expedited;
     * - the screen's edits (T4.6): a `RevisionRequest` with one op, kind `severity`, `type`, `field`,
     *   `pin` or `words` (what `RebaseRule` compares);
     * - a slot answer: null, it has no endpoint yet (slot answers are off in the service).
     *
     * Null too for an edit the API can't carry (a severity that isn't one).
     */
    fun of(r: Revision, nowUtcMs: Long): RevisionOutboxEntity? {
        val (kind, json) = when (r) {
            is Revision.Confirm -> (if (r.escalate) OutboxKind.ESCALATE else OutboxKind.CONFIRM) to
                confirmation(ConfirmationRequest(ConfirmationAction.CONFIRM, if (r.implicit) ConfirmationChannel.AUTO else r.via.channel()))
            is Revision.Discard -> OutboxKind.DISCARD to confirmation(ConfirmationRequest(ConfirmationAction.CANCEL, r.via.channel()))
            is Revision.SlotAudio -> return null
            is Revision.FieldEdit -> when (r.path) {
                Revision.SEVERITY -> {
                    val sev = (r.value as? JsonPrimitive)?.takeIf { it.isString }
                        ?.let { v -> runCatching { FieldVoiceJson.decodeFromJsonElement(Severity.serializer(), v) }.getOrNull() }
                        ?: return null
                    OutboxKind.SEVERITY to ops(RevisionOp.SetSeverity(sev))
                }
                Revision.TYPE -> {
                    val type = (r.value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
                    OutboxKind.TYPE to ops(RevisionOp.ChangeType(type))
                }
                else -> OutboxKind.FIELD to ops(RevisionOp.SetField(r.path, r.value))
            }
            is Revision.PinMove -> OutboxKind.PIN to ops(RevisionOp.MovePin(GeoPoint("Point", listOf(r.lon, r.lat))))
            is Revision.WordFix -> OutboxKind.WORDS to ops(RevisionOp.FixWords(r.transcriptId, r.segment, r.fromWord, r.toWord, r.text))
        }
        return RevisionOutboxEntity(
            id = r.id.value, reportId = r.reportId.value, baseVersion = r.baseVersion, kind = kind,
            payloadJson = json, createdUtcMs = nowUtcMs,
        )
    }

    private fun confirmation(c: ConfirmationRequest) = FieldVoiceJson.encodeToString(ConfirmationRequest.serializer(), c)

    private fun ops(vararg op: RevisionOp) = FieldVoiceJson.encodeToString(RevisionRequest.serializer(), RevisionRequest(op.toList()))

    private fun Revision.Via.channel() = when (this) {
        Revision.Via.VOICE -> ConfirmationChannel.VOICE
        Revision.Via.SCREEN, Revision.Via.NOTIFICATION -> ConfirmationChannel.SCREEN
    }
}
