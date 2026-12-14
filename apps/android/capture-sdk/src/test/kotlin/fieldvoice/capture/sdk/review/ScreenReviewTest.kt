package fieldvoice.capture.sdk.review

import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import fieldvoice.core.model.ReportId
import fieldvoice.core.model.RevisionId
import fieldvoice.core.model.review.ReviewBundle
import fieldvoice.core.model.review.ReviewItem
import fieldvoice.core.model.review.Revision
import fieldvoice.core.model.review.Severity
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.core.model.session.SessionPurpose
import fieldvoice.core.model.session.SessionStatus
import fieldvoice.core.model.session.Trigger
import fieldvoice.storage.SessionFileStore
import fieldvoice.storage.db.FieldVoiceDatabase
import fieldvoice.storage.db.OutboxStatus
import fieldvoice.storage.db.ReportEntity
import fieldvoice.storage.db.ReportStatus
import fieldvoice.storage.db.RevisionOutboxEntity
import fieldvoice.storage.db.SessionEntity
import fieldvoice.storage.db.SessionRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The review and queue screens' data (T4.6): stages, edits shown over the stored copy, outbox writes. */
@RunWith(RobolectricTestRunner::class)
class ScreenReviewTest {
    @get:Rule val tmp = TemporaryFolder()

    private val db by lazy { FieldVoiceDatabase.open(ApplicationProvider.getApplicationContext(), FrameworkSQLiteOpenHelperFactory(), File(tmp.root, "fv.db")) }
    private val repo by lazy { SessionRepository(db) }
    private val kicks = mutableListOf<Boolean>()
    private val screen by lazy { ScreenReview({ repo }, { error("no store in this test") as SessionFileStore }, { kicks += it }, nowUtcMs = { 1000 }) }
    private var seq = 0

    @After fun tearDown() = db.close()

    private fun rev() = RevisionId("01JF3Z8Q4K7M2N5P8R1S3T%04d".format(++seq))

    private fun stored(fixture: String = "screen-only", urgent: Boolean = false): ReportEntity = runBlocking {
        val dir = File(System.getProperty("fieldvoice.schemasDir"), "fixtures/review-bundle")
        val b = FieldVoiceJson.decodeFromString(ReviewBundle.serializer(), File(dir, "$fixture.json").readText())
        val r = b.reports.single()
        ReportEntity(
            reportId = r.id, sessionId = b.session.id, version = r.version, reportType = r.type, status = ReportStatus.NEEDS_REVIEW,
            severity = r.severity, urgent = urgent, reviewPolicy = "", fetchedUtcMs = 0,
            payloadJson = FieldVoiceJson.encodeToString(ReviewItem.serializer(), ReviewItem(r, b.transcript)),
        ).also { repo.storeReport(it) }
    }

    @Test fun `an edit shows at once over the stored copy and decides nothing`() = runBlocking {
        val r = stored()
        assertTrue(screen.submit(Revision.FieldEdit(rev(), ReportId(r.reportId), r.version, Revision.fieldPath("meter_id"), JsonPrimitive("M-7"))))
        val v = screen.observe(r.reportId).first()!!
        assertEquals(JsonPrimitive("M-7"), v.item.report.fields["meter_id"])
        assertEquals(setOf("/fields/meter_id"), v.edited)
        assertEquals(ReportPhase.NEEDS_REVIEW, v.phase)
        assertEquals(1, v.unsent)
        assertEquals(listOf(false), kicks)
        assertEquals(1, repo.report(r.reportId)!!.version, "the stored copy stays the server's")
        assertTrue("M-7" !in repo.report(r.reportId)!!.payloadJson)
    }

    @Test fun `a confirm decides the report and an urgent one is expedited`() = runBlocking {
        val r = stored("hazard-urgent", urgent = true)
        assertTrue(screen.submit(Revision.Confirm(rev(), ReportId(r.reportId), r.version, implicit = false, escalate = false, via = Revision.Via.SCREEN)))
        assertEquals(ReportPhase.CONFIRMED, screen.observe(r.reportId).first()!!.phase)
        assertEquals(listOf(true), kicks)
        val row = repo.revisionsFor(r.reportId).single()
        assertEquals("""{"action":"confirm","channel":"screen"}""", row.payloadJson)
    }

    @Test fun `a slot answer is refused`() = runBlocking {
        val r = stored()
        assertFalse(screen.submit(Revision.SlotAudio(rev(), ReportId(r.reportId), 1, "x", fieldvoice.core.model.SessionId("01JF3Z8Q4K7M2N5P8R1S3T9999"))))
        assertTrue(kicks.isEmpty())
    }

    @Test fun `stages follow the Session and its report`() {
        fun s(st: SessionStatus) = SessionEntity(
            id = "s", shiftId = "sh", toolId = "t", purpose = SessionPurpose.REPORT, trigger = Trigger.APP_BUTTON, status = st,
            statusChangedUtcMs = 0, createdUtcMs = 5, createdMonoNs = 0, bootCount = 0, epochStart = 0, startFrame = 0,
            urgentHint = false, micRoute = "builtin", dirPath = "/x",
        )
        val r = ReportEntity("r", "s", 1, "t", ReportStatus.CONFIRMED, Severity.LOW, false, "", "{}", 0)
        val row = RevisionOutboxEntity("01JF3Z8Q4K7M2N5P8R1S3T0001", "r", 1, "confirm", "{}", 0)
        assertEquals(QueueStage.UPLOADING, ScreenReview.item(s(SessionStatus.UPLOADING), null, emptyList()).stage)
        assertEquals(QueueStage.PROCESSING, ScreenReview.item(s(SessionStatus.UPLOADED), null, emptyList()).stage)
        assertEquals(QueueStage.NO_REPORT, ScreenReview.item(s(SessionStatus.DONE), null, emptyList()).stage)
        assertEquals(QueueStage.SENDING, ScreenReview.item(s(SessionStatus.REVIEWING), r, listOf(row)).stage)
        assertEquals(QueueStage.SENT, ScreenReview.item(s(SessionStatus.DONE), r, listOf(row.copy(status = OutboxStatus.ACKED))).stage)
        assertEquals(QueueStage.NEEDS_REVIEW, ScreenReview.item(s(SessionStatus.RESULT_READY), r.copy(status = ReportStatus.NEEDS_REVIEW), emptyList()).stage)
        ScreenReview.item(s(SessionStatus.REVIEWING), r, listOf(row.copy(status = OutboxStatus.CONFLICT))).let {
            assertEquals(QueueStage.SENDING, it.stage)
            assertTrue(it.report!!.conflict)
        }
    }
}
