package fieldvoice.sync.review

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import fieldvoice.core.model.review.Report
import fieldvoice.core.model.review.ReviewItem
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.storage.db.OutboxStatus
import fieldvoice.storage.db.ReportStatus
import fieldvoice.storage.db.RevisionOutboxEntity
import fieldvoice.sync.result.ResultFetcher
import fieldvoice.sync.upload.Phone
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.LooperMode
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** `RevisionOutboxWorker` under WorkManager's test driver against the fake report endpoints (T4.5). */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
class RevisionOutboxWorkerTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val phone = Phone()
    private val server = FakeReports()
    private val executor = Executors.newFixedThreadPool(4)
    private val notified = CopyOnWriteArrayList<Int>()
    @Volatile private var token: String? = "read-token"
    private lateinit var wm: WorkManager
    private lateinit var scheduler: RevisionOutboxScheduler
    private var seq = 0

    @Before fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context, Configuration.Builder().setExecutor(executor).build(), WorkManagerTestInitHelper.ExecutorsMode.PRESERVE_EXECUTORS,
        )
        wm = WorkManager.getInstance(context)
        scheduler = RevisionOutboxScheduler({ wm }, { phone.repo })
        val sender = RevisionSender(phone.repo, { token?.let { t -> server.client { t } } }, nowUtcMs = phone.clock)
        RevisionWorkers.graph = { RevisionWorkers.Graph(sender, scheduler) { notified += it } }
    }

    @After fun tearDown() {
        RevisionWorkers.graph = null
        WorkManagerTestInitHelper.closeWorkDatabase()
        executor.shutdownNow()
        server.close()
        phone.close()
    }

    private val driver get() = WorkManagerTestInitHelper.getTestDriver(context)!!

    private fun infos(): List<WorkInfo> = wm.getWorkInfosForUniqueWork(RevisionOutboxScheduler.UNIQUE).get()

    private fun awaitTrue(what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!cond()) {
            check(System.currentTimeMillis() < end) { "timed out waiting for $what; work: ${infos().map { "${it.state}/${it.runAttemptCount}" }}" }
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
    }

    private fun release() = infos().filter { it.state == WorkInfo.State.ENQUEUED }.forEach {
        driver.setAllConstraintsMet(it.id)
        driver.setInitialDelayMet(it.id)
    }

    private fun confirmed(): RevisionOutboxEntity = runBlocking {
        val sid = phone.uploaded()
        val rid = "rpt_${sid.lowercase()}"
        val wire = FieldVoiceJson.decodeFromJsonElement(Report.serializer(), server.create(rid))
        phone.repo.storeResult(sid, listOf(ResultFetcher.entity(ReviewItem(wire), sid, phone.clock())), urgentServer = false)
        val row = RevisionOutboxEntity("01JREV0000000000000000%04d".format(++seq), rid, 1, OutboxKind.CONFIRM, """{"action":"confirm","channel":"voice"}""", phone.clock() + seq)
        assertTrue(phone.repo.submitRevision(row, ReportStatus.CONFIRMED))
        row
    }

    private fun status(id: String) = runBlocking { phone.repo.revision(id)!!.status }

    @Test fun `a kick sends once the network is there`() {
        val rev = confirmed()
        scheduler.kick(expedited = true)
        awaitTrue("enqueued") { infos().isNotEmpty() }
        assertEquals(0, server.requests.size, "CONNECTED")
        release()
        awaitTrue("sent") { infos().all { it.state == WorkInfo.State.SUCCEEDED } }
        assertEquals(OutboxStatus.ACKED, status(rev.id))
        assertTrue(notified.isEmpty())
    }

    @Test fun `a conflict is told once, and the sweep's kick does nothing without unsent rows`() {
        val rev = confirmed()
        server.changeOnServer(rev.reportId, mapOf("severity" to JsonPrimitive("critical")))
        scheduler.kick(expedited = false)
        awaitTrue("enqueued") { infos().isNotEmpty() }
        release()
        awaitTrue("ran") { infos().all { it.state == WorkInfo.State.SUCCEEDED } }
        assertEquals(OutboxStatus.CONFLICT, status(rev.id))
        assertEquals(listOf(1), notified)

        val before = infos().size
        scheduler.kickIfPending()
        Thread.sleep(200)
        assertEquals(before, infos().size, "a conflict isn't unsent work")
    }

    @Test fun `without sign-in it retries with backoff, then sends`() {
        val rev = confirmed()
        token = null
        scheduler.kick(expedited = false)
        awaitTrue("enqueued") { infos().isNotEmpty() }
        release()
        awaitTrue("retrying") { infos().any { it.runAttemptCount >= 1 && it.state == WorkInfo.State.ENQUEUED } }
        assertEquals(OutboxStatus.PENDING, status(rev.id))

        // The test driver can't fast-forward a backoff; an urgent kick replaces it (a resend is a replay).
        token = "read-token"
        scheduler.kick(expedited = true)
        awaitTrue("replaced") { infos().any { it.runAttemptCount == 0 && it.state == WorkInfo.State.ENQUEUED } }
        release()
        awaitTrue("sent") { status(rev.id) == OutboxStatus.ACKED }
    }

    @Test fun `the request is CONNECTED with a 10 s exponential backoff, expedited only without a delay`() {
        val urgent = RevisionOutboxScheduler.request(expedited = true).workSpec
        assertEquals(androidx.work.NetworkType.CONNECTED, urgent.constraints.requiredNetworkType)
        assertEquals(androidx.work.BackoffPolicy.EXPONENTIAL, urgent.backoffPolicy)
        assertEquals(RevisionOutboxScheduler.BACKOFF_S * 1000, urgent.backoffDelayDuration)
        assertTrue(urgent.expedited)
        val later = RevisionOutboxScheduler.request(delayMs = 5_000, expedited = true).workSpec
        assertEquals(false, later.expedited)
        assertEquals(5_000, later.initialDelay)
    }

    @Test fun `a Retry-After becomes a delayed run`() {
        val rev = confirmed()
        server.fault({ true }) { server.problem(429, "rate_limited").newBuilder().addHeader("Retry-After", "120").build() }
        scheduler.kick(expedited = false)
        awaitTrue("enqueued") { infos().isNotEmpty() }
        release()
        awaitTrue("a delayed run") { infos().count { it.state == WorkInfo.State.ENQUEUED } == 1 && infos().any { it.state == WorkInfo.State.SUCCEEDED } }
        assertEquals(OutboxStatus.PENDING, status(rev.id))
        release()
        awaitTrue("sent") { infos().all { it.state == WorkInfo.State.SUCCEEDED } }
        assertEquals(OutboxStatus.ACKED, status(rev.id))
    }
}
