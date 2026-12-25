package fieldvoice.sync.review

import fieldvoice.core.model.review.ConflictDiff
import fieldvoice.core.model.review.Report
import fieldvoice.core.model.review.ReviewItem
import fieldvoice.core.model.review.ReviewState
import fieldvoice.core.model.review.Severity
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.core.model.session.SessionStatus
import fieldvoice.storage.db.OutboxStatus
import fieldvoice.storage.db.ReportStatus
import fieldvoice.storage.db.RevisionOutboxEntity
import fieldvoice.storage.db.VoiceReviewState
import fieldvoice.sync.result.Fixtures
import fieldvoice.sync.result.ResultFetcher
import fieldvoice.sync.upload.Phone
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The conflict UI's data (08 §6.5): both values, then keep mine (resent) or take theirs (dropped). */
@RunWith(RobolectricTestRunner::class)
class ConflictResolverTest {
    private val phone = Phone()
    private val server = FakeReports()
    private val sender = RevisionSender(phone.repo, { server.client() }, nowUtcMs = phone.clock)
    private var kicks = 0
    private val resolver = ConflictResolver({ phone.repo }, { kicks++ }, nowUtcMs = phone.clock)

    @After fun tearDown() {
        server.close()
        phone.close()
    }

    /** A confirmed report whose severity and one field a supervisor changed: a CONFLICT row. */
    private fun conflict(kind: String = OutboxKind.CONFIRM): RevisionOutboxEntity = runBlocking {
        val sid = phone.uploaded()
        val rid = "rpt_${sid.lowercase()}"
        val wire = FieldVoiceJson.decodeFromJsonElement(Report.serializer(), server.create(rid))
        phone.repo.storeResult(sid, listOf(ResultFetcher.entity(ReviewItem(wire), sid, phone.clock())), urgentServer = false)
        val action = if (kind == OutboxKind.DISCARD) "cancel" else "confirm"
        val row = RevisionOutboxEntity("01JREV00000000000000000001", rid, 1, kind, """{"action":"$action","channel":"voice"}""", phone.clock())
        phone.repo.submitRevision(row, ReportStatus.CONFIRMED)
        val fields = JsonObject(wire.fields + ("hazard" to JsonPrimitive("downed_line")))
        server.changeOnServer(rid, mapOf("severity" to JsonPrimitive("critical"), "fields" to fields))
        assertEquals(1, sender.sendAll().conflicts)
        row
    }

    @Test fun `a conflict shows the values that differ, mine and theirs`() = runBlocking {
        val row = conflict()
        val c = resolver.observe().first().single()
        assertEquals(row.id, c.revisionId)
        assertEquals(OutboxKind.CONFIRM, c.kind)
        assertEquals("Tree on lines", c.title)
        assertEquals(
            listOf(
                ConflictDiff("/severity", "high", "critical"),
                ConflictDiff("/fields/hazard", "vegetation_contact", "downed_line"),
            ),
            c.diffs,
        )
    }

    @Test fun `keep mine resends it on top of theirs`() = runBlocking {
        val row = conflict()
        assertTrue(resolver.keepMine(row.id))
        assertEquals(1, kicks)
        assertTrue(resolver.observe().first().isEmpty())
        assertEquals(OutboxStatus.PENDING, phone.repo.revision(row.id)!!.status)
        assertEquals(ReportStatus.CONFIRMED, phone.repo.report(row.reportId)!!.status)

        sender.sendAll()
        assertEquals("confirmed", server.reports.getValue(row.reportId)["review_state"]!!.let { (it as JsonPrimitive).content })
        assertEquals("critical", server.reports.getValue(row.reportId)["severity"]!!.let { (it as JsonPrimitive).content }, "their severity stands")
        assertEquals(SessionStatus.DONE, phone.repo.get(phone.repo.report(row.reportId)!!.sessionId)!!.status)
    }

    @Test fun `take theirs drops it and leaves the report for review on the screen`() = runBlocking {
        val row = conflict()
        assertTrue(resolver.takeTheirs(row.id))
        assertEquals(0, kicks)
        assertEquals(OutboxStatus.FAILED, phone.repo.revision(row.id)!!.status)
        phone.repo.report(row.reportId)!!.let {
            assertEquals(2, it.version)
            assertEquals(Severity.CRITICAL, it.severity)
            assertEquals(ReportStatus.NEEDS_REVIEW, it.status)
            assertEquals(VoiceReviewState.DEFERRED, it.reviewState)
        }
        assertTrue(!resolver.takeTheirs(row.id), "only once")
        assertEquals(1, server.requests.size, "nothing more sent")
    }

    @Test fun `diffs show a location as its point and a missing side as empty`() {
        val base = FieldVoiceJson.decodeFromString(fieldvoice.core.model.review.ReviewBundle.serializer(), File(Fixtures.dir, "hazard-pin.json").readText()).reports.single()
        val moved = base.copy(location = base.location!!.copy(point = fieldvoice.core.model.review.GeoPoint("Point", listOf(-87.5, 41.75))), reviewState = ReviewState.WITHDRAWN)
        val d = ConflictResolver.diffs(base, moved)
        assertEquals(listOf("/review_state", "/location"), d.map { it.key })
        assertEquals("41.75000, -87.50000", d.last().theirs)
        assertEquals("withdrawn", d.first().theirs)
        assertTrue(ConflictResolver.diffs(null, base).all { it.mine.isEmpty() })
    }

    @Test fun `an edit's conflict shows the worker's edited value, and keep mine leaves the report for review`() = runBlocking {
        val sid = phone.uploaded()
        val rid = "rpt_${sid.lowercase()}"
        val wire = FieldVoiceJson.decodeFromJsonElement(Report.serializer(), server.create(rid))
        phone.repo.storeResult(sid, listOf(ResultFetcher.entity(ReviewItem(wire), sid, phone.clock())), urgentServer = false)
        val payload = FieldVoiceJson.encodeToString(
            fieldvoice.sync.api.RevisionRequest.serializer(),
            fieldvoice.sync.api.RevisionRequest(listOf(fieldvoice.sync.api.RevisionOp.SetSeverity(Severity.CRITICAL))),
        )
        val row = RevisionOutboxEntity("01JREV00000000000000000002", rid, 1, OutboxKind.SEVERITY, payload, phone.clock())
        assertTrue(phone.repo.submitEdit(row))
        assertEquals(ReportStatus.NEEDS_REVIEW, phone.repo.report(rid)!!.status, "an edit decides nothing")
        server.changeOnServer(rid, mapOf("severity" to JsonPrimitive("medium")))
        assertEquals(1, sender.sendAll().conflicts)

        assertEquals(listOf(ConflictDiff("/severity", "critical", "medium")), resolver.observe().first().single().diffs)
        assertTrue(resolver.keepMine(row.id))
        phone.repo.report(rid)!!.let {
            assertEquals(ReportStatus.NEEDS_REVIEW, it.status)
            assertEquals(2, it.version)
        }
        sender.sendAll()
        assertEquals("critical", (server.reports.getValue(rid)["severity"] as JsonPrimitive).content)
    }
}
