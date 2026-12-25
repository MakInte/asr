package fieldvoice.capture.sdk.review

import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import fieldvoice.capture.sdk.feedback.AndroidFeedback
import fieldvoice.core.model.RevisionId
import fieldvoice.core.model.review.Revision
import fieldvoice.core.model.review.ReviewSubject
import fieldvoice.core.telemetry.Telemetry
import fieldvoice.storage.db.FieldVoiceDatabase
import fieldvoice.storage.db.SessionRepository
import fieldvoice.storage.db.VoiceReviewState
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The voice review's outcomes for a transcript check (`check:<sid>`, Rscribe T7.6) go to the check outbox, not the report's. */
@RunWith(RobolectricTestRunner::class)
class AndroidReviewHostCheckTest {
    @get:Rule val tmp = TemporaryFolder()

    private val db by lazy { FieldVoiceDatabase.open(ApplicationProvider.getApplicationContext(), FrameworkSQLiteOpenHelperFactory(), File(tmp.root, "fv.db")) }
    private val repo by lazy { SessionRepository(db) }
    private val io = Executors.newSingleThreadExecutor()
    private val confirmed = CopyOnWriteArrayList<String>()
    private val notifiedChecks = CopyOnWriteArrayList<String>()
    private val notifiedReports = CopyOnWriteArrayList<Int>()
    private val revisionKicks = CopyOnWriteArrayList<Boolean>()

    private val host by lazy {
        AndroidReviewHost(
            feedback = AndroidFeedback(ApplicationProvider.getApplicationContext(), { true }, { false }) { _, _ -> },
            repo = { repo }, io = io, notifier = { notifiedReports += it }, post = {}, echoCanceler = { false }, shiftLog = {},
            telemetryOut = Telemetry.NONE, sendRevisions = { revisionKicks += it },
            confirmCheck = { confirmed += it; true },
            checkNotifier = { notifiedChecks += it },
        )
    }

    @After fun tearDown() {
        io.shutdownNow()
        db.close()
    }

    private fun drain() {
        val done = CountDownLatch(1)
        io.execute { done.countDown() }
        done.await(5, TimeUnit.SECONDS)
    }

    private val check = ReviewSubject.check("s1", "pole leaning north")

    private fun stored() = runBlocking { repo.storeCheck("s1", "{}", 1_000) }

    @Test fun `a confirm confirms the check, never a report revision`() {
        host.submit(Revision.Confirm(RevisionId("01JF3Z8Q4K7M2N5P8R1S3T0001"), check.id, 0, implicit = false, escalate = false, via = Revision.Via.VOICE))
        host.submit(Revision.Discard(RevisionId("01JF3Z8Q4K7M2N5P8R1S3T0002"), check.id, 0, Revision.Via.VOICE))
        drain()
        assertEquals(listOf("s1"), confirmed)
        assertTrue(revisionKicks.isEmpty())
        assertTrue(runBlocking { repo.pendingRevisions() }.isEmpty())
    }

    @Test fun `announced, deferred and notify go to the check`() {
        stored()
        host.announced(check.id)
        drain()
        runBlocking { repo.check("s1") }!!.let {
            assertEquals(VoiceReviewState.ANNOUNCED, it.voiceState)
            assertEquals(1, it.voiceAttempts)
        }
        host.deferred(check.id, voiceAgain = true)
        drain()
        assertEquals(VoiceReviewState.QUEUED_VOICE, runBlocking { repo.check("s1") }!!.voiceState)
        host.deferred(check.id, voiceAgain = false)
        drain()
        assertEquals(VoiceReviewState.DEFERRED, runBlocking { repo.check("s1") }!!.voiceState)
        host.notifyReview(check.id)
        assertEquals(listOf("s1"), notifiedChecks)
        assertTrue(notifiedReports.isEmpty())
    }
}
