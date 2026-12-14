package fieldvoice.capture.sdk.review

import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import fieldvoice.capture.sdk.feedback.AndroidFeedback
import fieldvoice.core.model.ReportId
import fieldvoice.core.model.RevisionId
import fieldvoice.core.model.review.Revision
import fieldvoice.core.model.review.Severity
import fieldvoice.core.telemetry.Telemetry
import fieldvoice.storage.db.FieldVoiceDatabase
import fieldvoice.storage.db.OutboxStatus
import fieldvoice.storage.db.ReportEntity
import fieldvoice.storage.db.ReportStatus
import fieldvoice.storage.db.SessionRepository
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals

/** A voice outcome is written to the outbox and starts its run, expedited when it reaches dispatch (T4.5). */
@RunWith(RobolectricTestRunner::class)
class AndroidReviewHostSubmitTest {
    @get:Rule val tmp = TemporaryFolder()

    private val db by lazy { FieldVoiceDatabase.open(ApplicationProvider.getApplicationContext(), FrameworkSQLiteOpenHelperFactory(), File(tmp.root, "fv.db")) }
    private val repo by lazy { SessionRepository(db) }
    private val io = Executors.newSingleThreadExecutor()
    private val kicks = CopyOnWriteArrayList<Boolean>()
    private var seq = 0

    private val host by lazy {
        AndroidReviewHost(
            feedback = AndroidFeedback(ApplicationProvider.getApplicationContext(), { true }, { false }) { _, _ -> },
            repo = { repo }, io = io, notifier = {}, post = {}, echoCanceler = { false }, shiftLog = {},
            telemetryOut = Telemetry.NONE, sendRevisions = { kicks += it },
        )
    }

    @After fun tearDown() {
        io.shutdownNow()
        db.close()
    }

    private fun report(id: String, urgent: Boolean) = runBlocking {
        repo.storeReport(
            ReportEntity(
                reportId = id, sessionId = "s_$id", version = 1, reportType = "utility.hazard@1.0.0", status = ReportStatus.NEEDS_REVIEW,
                severity = Severity.HIGH, urgent = urgent, reviewPolicy = "", payloadJson = "{}", fetchedUtcMs = 0,
            ),
        )
        ReportId(id)
    }

    private fun drain() {
        val done = java.util.concurrent.CountDownLatch(1)
        io.execute { done.countDown() }
        done.await(5, TimeUnit.SECONDS)
    }

    private fun rev() = RevisionId("01JF3Z8Q4K7M2N5P8R1S3T%04d".format(++seq))

    @Test fun `an escalation of an urgent report is expedited, a discard or a plain report is not`() {
        val urgent = report("rpt_u", urgent = true)
        val plain = report("rpt_p", urgent = false)
        val escalate = Revision.Confirm(rev(), urgent, 1, implicit = false, escalate = true, via = Revision.Via.VOICE)
        host.submit(escalate)
        host.submit(Revision.Confirm(rev(), plain, 1, implicit = false, escalate = false, via = Revision.Via.VOICE))
        host.submit(Revision.Discard(rev(), report("rpt_d", urgent = true), 1, Revision.Via.VOICE))
        drain()
        assertEquals(listOf(true, false, false), kicks)

        host.submit(escalate)
        drain()
        assertEquals(3, kicks.size, "the same revision again: no row, no run")
        val rows = runBlocking { repo.pendingRevisions() }
        assertEquals(setOf("escalate", "confirm", "discard"), rows.map { it.kind }.toSet())
        assertEquals(setOf(OutboxStatus.PENDING), rows.map { it.status }.toSet())
    }
}
