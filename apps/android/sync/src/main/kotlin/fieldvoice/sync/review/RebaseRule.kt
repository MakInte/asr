package fieldvoice.sync.review

import fieldvoice.core.model.review.Report
import fieldvoice.core.model.review.ReviewState
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.sync.api.RevisionOp
import fieldvoice.sync.api.RevisionRequest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** The outbox's `kind` values (08 §3.2 `revision_outbox.kind`) and what each one sends. */
object OutboxKind {
    /** `POST /reports/{rid}/confirmations` with a `ConfirmationRequest` payload. */
    const val CONFIRM = "confirm"

    /**
     * "Confirm and alert dispatch" (08 §6.2 Escalation). The API has no separate field: confirming an
     * urgent report is what puts it in front of dispatch (09 §2.3 R4), so it is sent as a confirm,
     * expedited. Its own kind keeps the worker's intent on the phone.
     */
    const val ESCALATE = "escalate"
    const val DISCARD = "discard"

    // `POST /reports/{rid}/revisions` with a `RevisionRequest` payload: the review screen's edits (T4.6).
    const val FIELD = "field"
    const val PIN = "pin"
    const val WORDS = "words"
    const val TYPE = "type"
    const val SEVERITY = "severity"
    val REVISE: Set<String> = setOf(FIELD, PIN, WORDS, TYPE, SEVERITY)

    val CONFIRMATIONS: Set<String> = setOf(CONFIRM, ESCALATE, DISCARD)

    /** 08 §3.5: expedited for a confirm or escalation of an urgent report (it is what reaches dispatch). */
    fun expedited(kind: String, urgentReport: Boolean): Boolean = urgentReport && (kind == CONFIRM || kind == ESCALATE)
}

/**
 * What to do with a revision the server refused with 412 `version_conflict` (08 §6.5): someone else
 * changed the report since the revision's base. **Rebase** when that change touches none of the keys
 * the revision is about; otherwise it is a **conflict** the user settles. A revision whose effect the
 * report already has is **already applied** (nothing to send).
 *
 * Keys are JSON pointers into the report as the API sends it:
 * - a confirm is about what the worker heard and agreed to: type, severity, title, fields, location;
 *   a report someone else withdrew is a conflict;
 * - a discard (withdraw) is about the review state only: a report confirmed meanwhile is a conflict;
 * - an edit is about its ops' targets (`set_field` path, pin → location, type, severity); a word fix is
 *   about the transcript, which a report doesn't carry, so it always rebases.
 *
 * Without the base the phone reviewed ([base] null) nothing can be compared: a conflict.
 */
object RebaseRule {
    sealed interface Decision {
        data object Rebase : Decision
        data object AlreadyApplied : Decision
        /** [keys]: the pointers the server changed (or the review state) that the revision is about. */
        data class Conflict(val keys: List<String>) : Decision
    }

    /** What a confirm stands behind. */
    val CONFIRMED_CONTENT: List<String> = listOf("/type", "/severity", "/title", "/fields", "/location")
    const val REVIEW_STATE = "/review_state"
    const val UNKNOWN = "?"

    fun decide(kind: String, payloadJson: String, base: Report?, current: Report): Decision {
        val accepted = current.reviewState == ReviewState.CONFIRMED || current.reviewState == ReviewState.AUTO_ACCEPTED
        val withdrawn = current.reviewState == ReviewState.WITHDRAWN
        return when (kind) {
            OutboxKind.CONFIRM, OutboxKind.ESCALATE -> when {
                withdrawn -> conflict(REVIEW_STATE)
                accepted -> Decision.AlreadyApplied
                else -> compare(CONFIRMED_CONTENT, base, current)
            }
            OutboxKind.DISCARD -> when {
                withdrawn -> Decision.AlreadyApplied
                accepted -> conflict(REVIEW_STATE)
                else -> Decision.Rebase
            }
            in OutboxKind.REVISE -> {
                if (withdrawn) return conflict(REVIEW_STATE)
                val ops = runCatching { FieldVoiceJson.decodeFromString(RevisionRequest.serializer(), payloadJson).ops }
                    .getOrElse { return conflict(UNKNOWN) }
                compare(ops.mapNotNull(::target).distinct(), base, current)
            }
            else -> conflict(UNKNOWN)
        }
    }

    private fun target(op: RevisionOp): String? = when (op) {
        is RevisionOp.SetField -> op.path
        is RevisionOp.MovePin -> "/location"
        is RevisionOp.ChangeType -> "/type"
        is RevisionOp.SetSeverity -> "/severity"
        is RevisionOp.FixWords -> null
    }

    private fun compare(keys: List<String>, base: Report?, current: Report): Decision {
        if (keys.isEmpty()) return Decision.Rebase
        if (base == null) return Decision.Conflict(keys)
        val before = json(base)
        val now = json(current)
        val changed = keys.filter { at(before, it) != at(now, it) }
        return if (changed.isEmpty()) Decision.Rebase else Decision.Conflict(changed)
    }

    private fun conflict(key: String) = Decision.Conflict(listOf(key))

    private fun json(r: Report): JsonObject = FieldVoiceJson.encodeToJsonElement(Report.serializer(), r) as JsonObject

    /** RFC 6901 pointer lookup; a missing member is null (absent and null compare equal). */
    internal fun at(root: JsonElement, pointer: String): JsonElement? {
        if (pointer.isEmpty()) return root
        var node: JsonElement? = root
        for (raw in pointer.removePrefix("/").split('/')) {
            val key = raw.replace("~1", "/").replace("~0", "~")
            node = when (val n = node) {
                is JsonObject -> n[key]
                is JsonArray -> key.toIntOrNull()?.let { n.getOrNull(it) }
                else -> null
            }
            if (node == null) return null
        }
        return node.takeUnless { it is kotlinx.serialization.json.JsonNull }
    }
}
