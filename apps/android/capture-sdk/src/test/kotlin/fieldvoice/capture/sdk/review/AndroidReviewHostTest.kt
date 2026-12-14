package fieldvoice.capture.sdk.review

import fieldvoice.core.model.ReportId
import fieldvoice.core.model.RevisionId
import fieldvoice.core.model.review.Revision
import fieldvoice.core.model.review.ReviewBundle
import fieldvoice.core.model.review.ReviewItem
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.storage.db.ReportEntity
import fieldvoice.storage.db.ReportStatus
import fieldvoice.sync.api.ConfirmationAction
import fieldvoice.sync.api.ConfirmationChannel
import fieldvoice.sync.api.ConfirmationRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

/** The service host's pure parts: the outbox row each dialog outcome becomes, and Room rows as candidates. */
class AndroidReviewHostTest {
    private val rid = ReportId("rep_1")
    private val id = RevisionId("01JF3Z8Q4K7M2N5P8R1S3T6V9W")

    private fun request(json: String) = FieldVoiceJson.decodeFromString(ConfirmationRequest.serializer(), json)

    @Test
    fun `a spoken confirm is a voice confirmation at the version the worker heard`() {
        val row = AndroidReviewHost.outboxRow(Revision.Confirm(id, rid, 3, implicit = false, escalate = false, via = Revision.Via.VOICE), 42)!!
        assertEquals("confirm", row.kind)
        assertEquals(id.value, row.id)
        assertEquals(3, row.baseVersion)
        assertEquals(42, row.createdUtcMs)
        assertEquals(ConfirmationRequest(ConfirmationAction.CONFIRM, ConfirmationChannel.VOICE), request(row.payloadJson))
    }

    @Test
    fun `an undo window that ran out is an auto confirmation`() {
        val row = AndroidReviewHost.outboxRow(Revision.Confirm(id, rid, 1, implicit = true, escalate = false, via = Revision.Via.VOICE), 0)!!
        assertEquals(ConfirmationChannel.AUTO, request(row.payloadJson).channel)
    }

    @Test
    fun `confirm and alert dispatch is its own kind until the API has a field for it`() {
        val row = AndroidReviewHost.outboxRow(Revision.Confirm(id, rid, 1, implicit = false, escalate = true, via = Revision.Via.VOICE), 0)!!
        assertEquals("escalate", row.kind)
        assertEquals(ConfirmationAction.CONFIRM, request(row.payloadJson).action)
    }

    @Test
    fun `cancel recording is a discard sent as cancel`() {
        val row = AndroidReviewHost.outboxRow(Revision.Discard(id, rid, 2, Revision.Via.VOICE), 0)!!
        assertEquals("discard", row.kind)
        assertEquals(ConfirmationRequest(ConfirmationAction.CANCEL, ConfirmationChannel.VOICE), request(row.payloadJson))
    }

    @Test
    fun `a stored report decodes to a candidate with its attempts, and a broken row to null`() {
        val dir = File(System.getProperty("fieldvoice.schemasDir"), "fixtures/review-bundle")
        val b = FieldVoiceJson.decodeFromString(ReviewBundle.serializer(), File(dir, "hazard-pin.json").readText())
        val report = b.reports.single()
        val json = FieldVoiceJson.encodeToString(ReviewItem.serializer(), ReviewItem(report, b.transcript, b.answer))
        val row = ReportEntity(
            reportId = report.id, sessionId = "s", version = report.version, reportType = report.type,
            status = ReportStatus.NEEDS_REVIEW, severity = report.severity, urgent = true, reviewPolicy = "",
            payloadJson = json, fetchedUtcMs = 7, reviewAttempts = 2,
        )
        val c = checkNotNull(AndroidReviewHost.candidate(row))
        assertEquals(report.id, c.subject.id.value)
        assertEquals(report.version, c.subject.version)
        assertEquals(true, c.urgent)
        assertEquals(7, c.receivedUtcMs)
        assertEquals(2, c.attempts)
        assertNull(AndroidReviewHost.candidate(row.copy(payloadJson = "{")))
    }
}
