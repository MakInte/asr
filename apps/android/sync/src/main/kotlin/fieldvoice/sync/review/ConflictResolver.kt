package fieldvoice.sync.review

import fieldvoice.core.model.review.ConflictDiff
import fieldvoice.core.model.review.Report
import fieldvoice.core.model.review.ReviewItem
import fieldvoice.core.model.review.RevisionConflict
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.storage.db.ReportStatus
import fieldvoice.storage.db.RevisionOutboxEntity
import fieldvoice.storage.db.SessionRepository
import fieldvoice.sync.result.ResultFetcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive

/**
 * The conflict UI's side (08 §6.5): "Your manager or the system updated this report"; the user sees both
 * values and picks one. [keepMine] sends the revision again on top of the server's version (the outbox
 * is kicked); [takeTheirs] drops it, and the report's other unsent revisions, for the server's copy.
 */
class ConflictResolver(
    private val repo: () -> SessionRepository,
    private val sendRevisions: () -> Unit,
    private val nowUtcMs: () -> Long = System::currentTimeMillis,
) {
    fun observe(): Flow<List<RevisionConflict>> = repo().observeRevisionConflicts().map { rows -> rows.mapNotNull { view(it) } }

    suspend fun keepMine(revisionId: String): Boolean {
        val (row, theirs) = load(revisionId) ?: return false
        // An edit changes no outcome: the phone's status stays as it is.
        val mine = when (row.kind) {
            OutboxKind.DISCARD -> ReportStatus.DISCARDED
            in OutboxKind.CONFIRMATIONS -> ReportStatus.CONFIRMED
            else -> null
        }
        return repo().keepMine(row.id, theirs, mine).also { if (it) sendRevisions() }
    }

    suspend fun takeTheirs(revisionId: String): Boolean {
        val (row, theirs) = load(revisionId) ?: return false
        return repo().takeTheirs(row.id, theirs)
    }

    private suspend fun load(id: String) = repo().revision(id)?.let { row ->
        val theirs = row.conflictJson?.let { decodeReport(it) } ?: return@let null
        val stored = repo().report(row.reportId) ?: return@let null
        val item = decodeItem(stored.payloadJson)
        row to ResultFetcher.entity(ReviewItem(theirs, item?.transcript, item?.answer), stored.sessionId, nowUtcMs())
    }

    private suspend fun view(row: RevisionOutboxEntity): RevisionConflict? {
        val theirs = row.conflictJson?.let { decodeReport(it) } ?: return null
        // "Yours" is the phone's copy with the worker's edits on it (they aren't in the stored copy).
        val stored = repo().report(row.reportId)
        val mine = stored?.let { s ->
            decodeItem(s.payloadJson)?.let { LocalEdits.apply(it, LocalEdits.pending(repo().revisionsFor(s.reportId), s.version)).item.report }
        }
        return RevisionConflict(row.id, row.reportId, row.kind, mine?.title ?: theirs.title, diffs(mine, theirs))
    }

    companion object {
        /** The values a worker can compare, in display order: review state, type, severity, title, each field, location. */
        fun diffs(mine: Report?, theirs: Report): List<ConflictDiff> {
            val a = mine?.let { FieldVoiceJson.encodeToJsonElement(Report.serializer(), it) as JsonObject }
            val b = FieldVoiceJson.encodeToJsonElement(Report.serializer(), theirs) as JsonObject
            val fieldKeys = ((mine?.fields?.keys ?: emptySet()) + theirs.fields.keys).sorted().map { "/fields/" + it.replace("~", "~0").replace("/", "~1") }
            val keys = listOf(RebaseRule.REVIEW_STATE, "/type", "/severity", "/title") + fieldKeys + "/location"
            return keys.mapNotNull { k ->
                val x = a?.let { show(k, RebaseRule.at(it, k)) }.orEmpty()
                val y = show(k, RebaseRule.at(b, k))
                if (x == y) null else ConflictDiff(k, x, y)
            }
        }

        /** A value as the worker reads it: text as is, a location as its point (or its verdict), the rest as JSON. */
        private fun show(key: String, v: JsonElement?): String = when {
            v == null -> ""
            key == "/location" && v is JsonObject -> point(v) ?: v["verdict"]?.jsonPrimitive?.content.orEmpty()
            v is JsonPrimitive -> v.content
            else -> v.toString()
        }

        private fun point(location: JsonObject): String? {
            val c = (location["point"] as? JsonObject)?.get("coordinates")?.jsonArray ?: return null
            val lon = c.getOrNull(0)?.jsonPrimitive?.doubleOrNull ?: return null
            val lat = c.getOrNull(1)?.jsonPrimitive?.doubleOrNull ?: return null
            return "%.5f, %.5f".format(java.util.Locale.US, lat, lon)
        }

        private fun decodeReport(json: String): Report? = runCatching { FieldVoiceJson.decodeFromString(Report.serializer(), json) }.getOrNull()
        private fun decodeItem(json: String): ReviewItem? = runCatching { FieldVoiceJson.decodeFromString(ReviewItem.serializer(), json) }.getOrNull()
    }
}
