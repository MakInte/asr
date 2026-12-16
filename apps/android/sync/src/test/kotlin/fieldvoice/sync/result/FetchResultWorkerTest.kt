package fieldvoice.sync.result

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import fieldvoice.core.model.session.SessionStatus
import fieldvoice.sync.upload.DEVICE
import fieldvoice.sync.upload.FakeApi
import fieldvoice.sync.upload.Phone
import fieldvoice.sync.upload.SyncOutcome
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.LooperMode
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** `FetchResultWorker`, the push handler and `PushTokenWorker` under WorkManager's test driver + MockWebServer (T4.2). */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
class FetchResultWorkerTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val phone = Phone()
    private val api = FakeApi()
    private val executor = Executors.newFixedThreadPool(4)
    private val notified = CopyOnWriteArrayList<Int>()
    private lateinit var wm: WorkManager
    private lateinit var scheduler: ResultFetchScheduler
    private lateinit var tokens: PushTokenRegistrar
    private lateinit var push: PushHandler

    @Before fun setUp() {
        val config = Configuration.Builder().setExecutor(executor).build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, config, WorkManagerTestInitHelper.ExecutorsMode.PRESERVE_EXECUTORS)
        wm = WorkManager.getInstance(context)
        scheduler = ResultFetchScheduler({ wm }, phone.repo)
        val fetcher = ResultFetcher(phone.repo, { api.readClient() }, nowUtcMs = phone.clock)
        tokens = PushTokenRegistrar(phone.repo, { wm }, { api.readClient() }, { DEVICE })
        push = PushHandler({ scheduler }, { tokens })
        ResultWorkers.graph = { ResultWorkers.Graph(fetcher, scheduler, { notified += it }, tokens) }
    }

    @After fun tearDown() {
        ResultWorkers.graph = null
        WorkManagerTestInitHelper.closeWorkDatabase()
        executor.shutdownNow()
        api.close()
        phone.close()
    }

    private val driver get() = WorkManagerTestInitHelper.getTestDriver(context)!!

    private fun infos(sid: String): List<WorkInfo> = wm.getWorkInfosForUniqueWork(ResultFetchScheduler.uniqueName(sid)).get()

    private fun pump() {
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        Thread.sleep(20)
    }

    private fun awaitTrue(what: String, timeoutMs: Long = 10_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!cond()) {
            check(System.currentTimeMillis() < end) { "timed out waiting for $what; work: ${wm.getWorkInfosByTag(ResultFetchScheduler.TAG).get().map { "${it.state}/${it.runAttemptCount}" }}" }
            pump()
        }
    }

    /** Releases every pending fetch of [sid] (network met, delay over) and waits until none is left to run. */
    private fun runFetches(sid: String) {
        awaitTrue("fetch work for $sid") { infos(sid).isNotEmpty() }
        infos(sid).filter { it.state == WorkInfo.State.ENQUEUED }.forEach {
            driver.setAllConstraintsMet(it.id)
            driver.setInitialDelayMet(it.id)
        }
        awaitTrue("fetch of $sid to settle") { infos(sid).none { it.state == WorkInfo.State.RUNNING } && infos(sid).any { it.state.isFinished } }
    }

    @Test fun `the upload commit schedules a delayed fetch that stores the report and notifies once`() {
        val sid = phone.record(chunks = 1).also { phone.seal(it) }
        val uploader = phone.uploader(api.client(), afterCommit = { scheduler.afterUpload(it) })
        assertEquals(SyncOutcome.Done, runBlocking { uploader.syncOnce(sid, "test") })
        assertEquals(SessionStatus.UPLOADED, phone.row(sid).status)
        val first = infos(sid).single()
        assertEquals(WorkInfo.State.ENQUEUED, first.state)
        assertEquals(ResultFetchScheduler.FIRST_FETCH_DELAY_MS, first.initialDelayMillis)

        api.results[sid] = Fixtures.bundle("hazard-pin", sid)
        runFetches(sid)
        assertEquals(WorkInfo.State.SUCCEEDED, infos(sid).single().state)
        assertEquals(SessionStatus.RESULT_READY, phone.row(sid).status)
        assertEquals(listOf(1), notified)

        // A push for the same result refetches, finds nothing newer and stays quiet.
        assertTrue(push.onMessage(mapOf("t" to "sync", "v" to "1"), highPriority = true))
        awaitTrue("the push's fetch") { infos(sid).any { !it.state.isFinished } }
        driver.setAllConstraintsMet(infos(sid).single { !it.state.isFinished }.id)
        awaitTrue("push refetch") { api.log.count { it == "GET /sessions/$sid/result" } == 2 && infos(sid).all { it.state.isFinished } }
        assertEquals(listOf(1), notified)
    }

    @Test fun `not ready appends the next poll with the server's delay until the result is there`() {
        val sid = phone.uploaded()
        api.pollAfterS = 30
        scheduler.now(sid, expedited = false)
        runFetches(sid)
        awaitTrue("the appended poll") { infos(sid).any { it.state == WorkInfo.State.ENQUEUED } }
        val next = infos(sid).single { it.state == WorkInfo.State.ENQUEUED }
        assertEquals(FetchResultWorker.pollDelayMs(30_000, 0), next.initialDelayMillis)
        assertEquals(SessionStatus.UPLOADED, phone.row(sid).status)

        api.results[sid] = Fixtures.bundle("cloud", sid)
        runFetches(sid)
        awaitTrue("stored") { phone.row(sid).status == SessionStatus.RESULT_READY }
        assertEquals(2, api.log.count { it == "GET /sessions/$sid/result" })
    }

    @Test fun `a transient error backs off and a Retry-After reschedules`() {
        val sid = phone.uploaded()
        api.results[sid] = Fixtures.bundle("cloud", sid)
        api.failNext("/result", 500, "boom")
        scheduler.now(sid, expedited = false)
        val id = infos(sid).single().id
        driver.setAllConstraintsMet(id)
        awaitTrue("a retry") { wm.getWorkInfoById(id).get()!!.let { it.state == WorkInfo.State.ENQUEUED && it.runAttemptCount == 1 } }
        assertEquals(SessionStatus.UPLOADED, phone.row(sid).status)
        // The test driver can't fast-forward a backoff; the next trigger (push, sweep) replaces it.
        scheduler.now(sid, expedited = false)
        driver.setAllConstraintsMet(infos(sid).single().id)
        awaitTrue("stored by the next trigger") { phone.row(sid).status == SessionStatus.RESULT_READY }

        val other = phone.uploaded()
        api.results[other] = Fixtures.bundle("cloud", other)
        api.failNext("/result", 503, "unavailable", retryAfter = 90)
        scheduler.now(other, expedited = false)
        runFetches(other)
        awaitTrue("the Retry-After poll") { infos(other).any { it.state == WorkInfo.State.ENQUEUED } }
        assertEquals(90_000, infos(other).single { it.state == WorkInfo.State.ENQUEUED }.initialDelayMillis)
    }

    @Test fun `a throttled fetch spends an attempt, so Retry-After 1 can't make it poll forever`() {
        val sid = phone.uploaded()
        api.results[sid] = Fixtures.bundle("cloud", sid)
        repeat(FetchResultWorker.MAX_ATTEMPTS + 2) { api.failNext("/result", 429, "rate_limited", retryAfter = 1) }
        scheduler.now(sid, expedited = false)
        val delays = mutableListOf<Long>()
        repeat(FetchResultWorker.MAX_ATTEMPTS + 1) { i ->
            awaitTrue("run $i enqueued") { infos(sid).any { it.state == WorkInfo.State.ENQUEUED } }
            val next = infos(sid).single { it.state == WorkInfo.State.ENQUEUED }
            delays += next.initialDelayMillis
            driver.setAllConstraintsMet(next.id)
            driver.setInitialDelayMet(next.id)
            awaitTrue("run $i done") { wm.getWorkInfoById(next.id).get()!!.state == WorkInfo.State.SUCCEEDED && infos(sid).none { it.state == WorkInfo.State.BLOCKED } }
        }
        assertEquals(FetchResultWorker.MAX_ATTEMPTS, api.log.count { it == "GET /sessions/$sid/result" }, "the ninth run gives up without a request")
        assertTrue(infos(sid).none { it.state == WorkInfo.State.ENQUEUED }, "nothing left queued")
        // The backoff (20 s) doubles per throttled attempt up to 15 min, whatever the server asked for.
        assertEquals(listOf(0L, 20_000, 40_000, 80_000, 160_000, 320_000, 640_000, 900_000, 900_000), delays)
        assertEquals(SessionStatus.UPLOADED, phone.row(sid).status)
    }

    @Test fun `a sync push fetches every Session a result can change, and anything else is ignored`() {
        val waiting = phone.uploaded()
        val reviewing = phone.uploaded()
        api.results[reviewing] = Fixtures.bundle("cloud", reviewing)
        runBlocking { ResultFetcher(phone.repo, { api.readClient() }).fetchOnce(reviewing) }
        val sealed = phone.record(chunks = 1).also { phone.seal(it) }
        api.log.clear()

        assertFalse(push.onMessage(mapOf("t" to "report", "id" to reviewing), highPriority = true))
        assertFalse(push.onMessage(emptyMap(), highPriority = false))
        Thread.sleep(200)
        assertTrue(infos(waiting).isEmpty() && infos(reviewing).isEmpty())

        assertTrue(push.onMessage(mapOf("t" to "sync", "v" to "1"), highPriority = true))
        awaitTrue("one fetch per fetchable Session") { infos(waiting).isNotEmpty() && infos(reviewing).isNotEmpty() }
        assertTrue(infos(sealed).isEmpty(), "a Session not uploaded yet has nothing to fetch")
    }

    @Test fun `a new FCM token is registered once with the read credential`() {
        push.onNewToken("fcm-token-1")
        awaitTrue("token work") { wm.getWorkInfosForUniqueWork(PushTokenRegistrar.UNIQUE).get().isNotEmpty() }
        driver.setAllConstraintsMet(wm.getWorkInfosForUniqueWork(PushTokenRegistrar.UNIQUE).get().single().id)
        awaitTrue("token registered") { api.pushTokens[DEVICE] == "fcm-token-1" && runBlocking { phone.repo.pushToken()!!.serverAck } }
        val puts = api.requests.filter { it.method == "PUT" && "push-token" in it.url.encodedPath }
        assertEquals("Bearer read-token", puts.single().headers["Authorization"])

        push.onNewToken("fcm-token-1")
        Thread.sleep(300)
        assertEquals(1, api.requests.count { "push-token" in it.url.encodedPath }, "the same token is not sent again")
    }

    @Test fun `requests are expedited only without a delay, and polls back off to 15 minutes`() {
        assertTrue(ResultFetchScheduler.request("s", expedited = true).workSpec.expedited)
        assertFalse(ResultFetchScheduler.request("s", delayMs = 1, expedited = true).workSpec.expedited)
        val spec = ResultFetchScheduler.request("s").workSpec
        assertEquals(androidx.work.BackoffPolicy.EXPONENTIAL, spec.backoffPolicy)
        assertEquals(ResultFetchScheduler.BACKOFF_S * 1000, spec.backoffDelayDuration)
        assertEquals(androidx.work.NetworkType.CONNECTED, spec.constraints.requiredNetworkType)
        assertEquals(10_000, FetchResultWorker.pollDelayMs(2_000, 0))
        assertEquals(40_000, FetchResultWorker.pollDelayMs(20_000, 1))
        assertEquals(FetchResultWorker.MAX_POLL_MS, FetchResultWorker.pollDelayMs(20_000, 19))
    }
}
