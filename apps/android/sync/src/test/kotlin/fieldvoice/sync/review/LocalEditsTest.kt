package fieldvoice.sync.review

import fieldvoice.core.model.review.GeoPoint
import fieldvoice.core.model.review.GeoVerdict
import fieldvoice.core.model.review.ReviewBundle
import fieldvoice.core.model.review.ReviewItem
import fieldvoice.core.model.review.Severity
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.storage.db.OutboxStatus
import fieldvoice.storage.db.RevisionOutboxEntity
import fieldvoice.sync.api.RevisionOp
import fieldvoice.sync.api.RevisionRequest
import fieldvoice.sync.result.Fixtures
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test
import kotlin.test.assertEquals

/** The screen's edits shown over the stored copy until the server's version has them (T4.6). */
class LocalEditsTest {
    private val bundle = FieldVoiceJson.decodeFromString(ReviewBundle.serializer(), Fixtures.bundle("screen-only", "01JSES00000000000000000001"))
    private val item = ReviewItem(bundle.reports.single(), bundle.transcript)

    private var n = 0
    private fun edit(vararg op: RevisionOp, status: OutboxStatus = OutboxStatus.PENDING, result: Int? = null, kind: String = OutboxKind.FIELD) =
        RevisionOutboxEntity(
            "01JREV0000000000000000000${++n}", item.report.id, 1, kind,
            FieldVoiceJson.encodeToString(RevisionRequest.serializer(), RevisionRequest(op.toList())), createdUtcMs = n.toLong(),
            status = status, resultVersion = result,
        )

    @Test fun `edits apply in order and are marked`() {
        val rows = listOf(
            edit(RevisionOp.SetField("/fields/meter_id", JsonPrimitive("M-1"))),
            edit(RevisionOp.SetSeverity(Severity.HIGH), kind = OutboxKind.SEVERITY),
            edit(RevisionOp.SetField("/fields/meter_id", JsonPrimitive("M-2"))),
            edit(RevisionOp.MovePin(GeoPoint("Point", listOf(-83.0, 40.0))), kind = OutboxKind.PIN),
        )
        val e = LocalEdits.apply(item, rows)
        assertEquals(JsonPrimitive("M-2"), e.item.report.fields["meter_id"])
        assertEquals(Severity.HIGH, e.item.report.severity)
        assertEquals(GeoVerdict.PIN, e.item.report.location!!.verdict)
        assertEquals(listOf(-83.0, 40.0), e.item.report.location!!.point!!.coordinates)
        assertEquals(LocalEdits.SET_BY_YOU, e.item.report.location!!.explanation)
        assertEquals(setOf("/fields/meter_id", "/severity", "/location"), e.edited)
        assertEquals(item.report.fields["issue"], e.item.report.fields["issue"], "other fields stay")
    }

    @Test fun `a word fix replaces the words as the server counts them and keeps the other timed words`() {
        // "meter at the uh the back of the the seal's broken and the glass is": words 9..10 are "seal's broken".
        val tid = item.transcript!!.id
        val e = LocalEdits.apply(item, listOf(edit(RevisionOp.FixWords(tid, 0, 9, 11, "seal is broken"), kind = OutboxKind.WORDS)))
        val seg = e.item.transcript!!.segments.single()
        assertEquals("meter at the uh the back of the the seal is broken and the glass is", seg.text)
        assertEquals(listOf("meter", "seal", "is", "broken", "glass"), seg.words!!.map { it.w })
        assertEquals(listOf(0.71, 1.0, 1.0, 1.0, 0.29), seg.words!!.map { it.conf })
        assertEquals(4200, seg.words!![1].tMs)
        assertEquals(setOf("/transcript"), e.edited)
    }

    @Test fun `only edits the stored copy doesn't have yet are pending`() {
        val rows = listOf(
            edit(RevisionOp.SetSeverity(Severity.HIGH), status = OutboxStatus.ACKED, result = 2, kind = OutboxKind.SEVERITY),
            edit(RevisionOp.SetField("/fields/notes", JsonPrimitive("x")), status = OutboxStatus.ACKED, result = 3),
            edit(RevisionOp.SetField("/fields/notes", JsonPrimitive("y")), status = OutboxStatus.FAILED),
            edit(RevisionOp.SetField("/fields/meter_id", JsonPrimitive("z")), status = OutboxStatus.CONFLICT),
            RevisionOutboxEntity("01JREV0000000000000000000X", item.report.id, 1, OutboxKind.CONFIRM, "{}", 9),
        )
        assertEquals(listOf(1, 3), LocalEdits.pending(rows, storedVersion = 2).map { rows.indexOf(it) })
    }

    @Test fun `an edit out of range or for another transcript is ignored`() {
        val e = LocalEdits.apply(
            item,
            listOf(
                edit(RevisionOp.FixWords("tr_other", 0, 0, 1, "x"), kind = OutboxKind.WORDS),
                edit(RevisionOp.FixWords(item.transcript!!.id, 0, 3, 99, "x"), kind = OutboxKind.WORDS),
                edit(RevisionOp.SetField("/title", JsonPrimitive("x"))),
            ),
        )
        assertEquals(item, e.item)
        assertEquals(emptySet(), e.edited)
    }
}
