package fieldvoice.sync.review

import fieldvoice.core.model.review.GeoVerdict
import fieldvoice.core.model.review.Report
import fieldvoice.core.model.review.ReportLocation
import fieldvoice.core.model.review.ReviewItem
import fieldvoice.core.model.review.Segment
import fieldvoice.core.model.review.Transcript
import fieldvoice.core.model.review.TranscriptTokens
import fieldvoice.core.model.review.Word
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.storage.db.OutboxStatus
import fieldvoice.storage.db.RevisionOutboxEntity
import fieldvoice.sync.api.RevisionOp
import fieldvoice.sync.api.RevisionRequest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * The phone's copy of a report with the worker's screen edits on top (T4.6). Edits are not written into
 * the stored report: `RebaseRule` compares the stored copy with the server's, so it must stay the
 * server's. They are applied for display from the outbox instead, until a fetched version replaces them.
 *
 * [edited]: the JSON pointers the worker changed (`/fields/<key>`, `/severity`, `/type`, `/location`,
 * `/transcript`), so the screen can mark them; `/location` also means the pin is user-set (04 §3.3 rule 6).
 */
data class EditedItem(val item: ReviewItem, val edited: Set<String>)

object LocalEdits {
    const val SET_BY_YOU = "Set by you on the map."

    /**
     * [rows] (one report's outbox) that the stored copy at [storedVersion] doesn't have yet: edits still
     * to send or held by a conflict, and edits the server accepted at a version newer than the stored one.
     * Failed edits are not shown: the server refused them.
     */
    fun pending(rows: List<RevisionOutboxEntity>, storedVersion: Int): List<RevisionOutboxEntity> = rows.filter { r ->
        r.kind in OutboxKind.REVISE && when (r.status) {
            OutboxStatus.PENDING, OutboxStatus.SENDING, OutboxStatus.CONFLICT -> true
            OutboxStatus.ACKED -> (r.resultVersion ?: Int.MAX_VALUE) > storedVersion
            OutboxStatus.FAILED -> false
        }
    }

    /** [item] with [rows]' edits applied in order (call with [pending]'s result). An unreadable row is skipped. */
    fun apply(item: ReviewItem, rows: List<RevisionOutboxEntity>): EditedItem {
        var report = item.report
        var transcript = item.transcript
        val edited = LinkedHashSet<String>()
        for (row in rows.sortedWith(compareBy({ it.createdUtcMs }, { it.id }))) {
            val ops = runCatching { FieldVoiceJson.decodeFromString(RevisionRequest.serializer(), row.payloadJson).ops }.getOrNull() ?: continue
            for (op in ops) {
                when (op) {
                    is RevisionOp.SetSeverity -> report = report.copy(severity = op.severity).also { edited += "/severity" }
                    is RevisionOp.ChangeType -> report = report.copy(type = op.reportType).also { edited += "/type" }
                    is RevisionOp.SetField -> setField(report, op.path, op.value)?.let { report = it; edited += op.path }
                    is RevisionOp.MovePin -> {
                        // As the server sets it (reports.py move_pin).
                        report = report.copy(location = ReportLocation(GeoVerdict.PIN, point = op.point, radius68M = 0.0, explanation = SET_BY_YOU))
                        edited += "/location"
                    }
                    is RevisionOp.FixWords -> transcript?.takeIf { it.id == op.transcriptId }?.let { t ->
                        fixWords(t, op)?.let { transcript = it; edited += "/transcript" }
                    }
                }
            }
        }
        return EditedItem(item.copy(report = report, transcript = transcript), edited)
    }

    /** [path] `/fields/<key>` set to [value]; null for any other path (the phone has nothing else to show it in). */
    private fun setField(r: Report, path: String, value: JsonElement): Report? {
        val parts = path.removePrefix("/").split('/')
        if (parts.size != 2 || parts[0] != "fields") return null
        val key = parts[1].replace("~1", "/").replace("~0", "~")
        return r.copy(fields = JsonObject(r.fields + (key to value)))
    }

    /**
     * The fix as the server applies it: the segment text split on whitespace, words `fromWord` until
     * `toWord` replaced. Timed words of the replaced range go; the new words are timed from the first
     * replaced one, confidence 1 (the worker said so). Null if out of range.
     */
    private fun fixWords(t: Transcript, op: RevisionOp.FixWords): Transcript? {
        val seg = t.segments.firstOrNull { it.idx == op.segment } ?: return null
        val tokens = TranscriptTokens.of(seg)
        if (op.fromWord < 0 || op.fromWord >= op.toWord || op.toWord > tokens.size) return null
        val replacement = TranscriptTokens.split(op.text)
        val texts = tokens.map { it.text }
        val text = (texts.subList(0, op.fromWord) + replacement + texts.subList(op.toWord, texts.size)).joinToString(" ")
        val start = tokens[op.fromWord].startMs
        val end = tokens[op.toWord - 1].endMs
        val kept = tokens.filter { it.timed }.map { tok -> tok to Word(tok.text, tok.startMs, tok.endMs, tok.conf) }
        val words = kept.filter { it.first.index < op.fromWord }.map { it.second } +
            replacement.map { Word(it, start, end, conf = 1.0) } +
            kept.filter { it.first.index >= op.toWord }.map { it.second }
        val newSeg: Segment = seg.copy(text = text, words = words)
        return t.copy(segments = t.segments.map { if (it.idx == seg.idx) newSeg else it })
    }
}
