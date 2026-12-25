package fieldvoice.capture.sdk.review

import fieldvoice.core.model.ReportId
import fieldvoice.core.model.RevisionId
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.review.Revision
import fieldvoice.sync.review.OutboxKind
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The outbox rows the review screen's edits become (T4.6): the `RevisionRequest` the API takes. */
class OutboxRowsTest {
    private val id = RevisionId("01JREV00000000000000000001")
    private val rid = ReportId("rpt_1")

    private fun row(r: Revision) = OutboxRows.of(r, 42)!!.let { it.kind to it.payloadJson }

    @Test fun `each edit is one op of its kind`() {
        assertEquals(
            OutboxKind.SEVERITY to """{"ops":[{"op":"set_severity","severity":"critical"}]}""",
            row(Revision.FieldEdit(id, rid, 3, Revision.SEVERITY, JsonPrimitive("critical"))),
        )
        assertEquals(
            OutboxKind.TYPE to """{"ops":[{"op":"change_type","report_type":"utility.hazard@1.0.0"}]}""",
            row(Revision.FieldEdit(id, rid, 3, Revision.TYPE, JsonPrimitive("utility.hazard@1.0.0"))),
        )
        assertEquals(
            OutboxKind.FIELD to """{"ops":[{"op":"set_field","path":"/fields/asset_id","value":"P-4471"}]}""",
            row(Revision.FieldEdit(id, rid, 3, Revision.fieldPath("asset_id"), JsonPrimitive("P-4471"))),
        )
        assertEquals(
            OutboxKind.PIN to """{"ops":[{"op":"move_pin","point":{"type":"Point","coordinates":[-87.6,41.8]}}]}""",
            row(Revision.PinMove(id, rid, 3, lat = 41.8, lon = -87.6)),
        )
        assertEquals(
            OutboxKind.WORDS to """{"ops":[{"op":"fix_words","transcript_id":"tr_1","segment":0,"from_word":2,"to_word":4,"text":"seal is"}]}""",
            row(Revision.WordFix(id, rid, 3, "tr_1", 0, 2, 4, "seal is")),
        )
        OutboxRows.of(Revision.PinMove(id, rid, 3, 1.0, 2.0), 42)!!.let {
            assertEquals(3, it.baseVersion)
            assertEquals(42, it.createdUtcMs)
            assertEquals(id.value, it.id)
        }
    }

    @Test fun `a severity that isn't one, and a slot answer, make no row`() {
        assertNull(OutboxRows.of(Revision.FieldEdit(id, rid, 1, Revision.SEVERITY, JsonPrimitive("huge")), 0))
        assertNull(OutboxRows.of(Revision.FieldEdit(id, rid, 1, Revision.SEVERITY, JsonArray(emptyList())), 0))
        assertNull(OutboxRows.of(Revision.SlotAudio(id, rid, 1, "asset_id", SessionId("01JSES00000000000000000001")), 0))
    }

    @Test fun `a field key with a slash is escaped`() {
        assertEquals("/fields/a~1b~0c", Revision.fieldPath("a/b~c"))
    }
}
