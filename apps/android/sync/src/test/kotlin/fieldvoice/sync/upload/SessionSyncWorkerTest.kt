package fieldvoice.sync.upload

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ExistingWorkPolicy
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import fieldvoice.core.model.session.SessionStatus
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.LooperMode
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * WorkManager `work-testing` + MockWebServer (08 §9.3): the fallback worker, its unique-work policies,
 * the expedited quota fallback, and Android 16's job quota while the FGS runs (F4).
 */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
class SessionSyncWorkerTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val phone = Phone()
    private val api = FakeApi()
    private val executor = Executors.newFixedThreadPool(4)
    private lateinit var wm: WorkManager
    private lateinit var scheduler: WorkUploadScheduler

    @Before fun setUp() {
        val config = Configuration.Builder().setExecutor(executor).build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, config, WorkManagerTestInitHelper.ExecutorsMode.PRESERVE_EXECUTORS)
        wm = WorkManager.getInstance(context)
        scheduler = WorkUploadScheduler({ wm }, phone.repo)
        SyncWorkers.graph = { SyncWorkers.Graph(phone.uploader(api.client()), scheduler) }
    }

    @After fun tearDown() {
        SyncWorkers.graph = null
        WorkManagerTestInitHelper.closeWorkDatabase()
        executor.shutdownNow()
        api.close()
        phone.close()
    }

    private val driver get() = WorkManagerTestInitHelper.getTestDriver(context)!!

    private fun infos(sid: String): List<WorkInfo> = wm.getWorkInfosForUniqueWork(WorkUploadScheduler.uniqueName(sid)).get()

    private fun awaitState(id: UUID, vararg states: WorkInfo.State, timeoutMs: Long = 10_000): WorkInfo {
        val end = System.currentTimeMillis() + timeoutMs
        while (true) {
            val info = wm.getWorkInfoById(id).get()
            if (info != null && info.state in states) return info
            check(System.currentTimeMillis() < end) { "work $id is ${info?.state}, wanted ${states.toList()}" }
            pump()
        }
    }

    /** WorkManager posts some completions to the main looper, which Robolectric runs only when idled. */
    private fun pump() {
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        Thread.sleep(20)
    }

    private fun awaitTrue(what: String, timeoutMs: Long = 10_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!cond()) {
            check(System.currentTimeMillis() < end) { "timed out waiting for $what; work: ${wm.getWorkInfosByTag(WorkUploadScheduler.TAG).get().map { "${it.state}/${it.runAttemptCount}/${it.nextScheduleTimeMillis - System.currentTimeMillis()}" }}" }
            pump()
        }
    }

    @Test fun `the worker uploads a sealed Session once the network constraint is met`() {
        val sid = phone.record(chunks = 2)
        phone.seal(sid)
        scheduler.kick(sid, urgent = false)
        val work = infos(sid).single()
        assertEquals(WorkInfo.State.ENQUEUED, work.state)
        assertEquals(emptyList(), api.log, "nothing runs before the constraint is met")

        driver.setAllConstraintsMet(work.id)

        assertEquals(WorkInfo.State.SUCCEEDED, awaitState(work.id, WorkInfo.State.SUCCEEDED, WorkInfo.State.FAILED).state)
        assertEquals(SessionStatus.UPLOADED, phone.row(sid).status)
        assertEquals(listOf(1, 2), api.chunks[sid]!!.keys.sorted())
    }

    @Test fun `Retry-After appends a delayed run instead of a backoff retry`() {
        val sid = phone.record(chunks = 1)
        phone.seal(sid)
        api.failNext("/chunks/1", 429, "rate_limited", retryAfter = 90)
        scheduler.kick(sid, urgent = false)
        val first = infos(sid).single()
        driver.setAllConstraintsMet(first.id)
        awaitState(first.id, WorkInfo.State.SUCCEEDED)

        val next = infos(sid).single { it.id != first.id }
        assertEquals(90_000, next.initialDelayMillis)
        assertEquals(SessionStatus.UPLOADING, phone.row(sid).status)
        driver.setAllConstraintsMet(next.id)
        driver.setInitialDelayMet(next.id)
        awaitState(next.id, WorkInfo.State.SUCCEEDED)
        assertEquals(SessionStatus.UPLOADED, phone.row(sid).status)
    }

    @Test fun `a throttled run counts as an attempt - Retry-After 1 still backs off and a year is cut to 15 minutes`() {
        val sid = phone.record(chunks = 1)
        phone.seal(sid)
        repeat(3) { api.failNext("/chunks/1", 429, "rate_limited", retryAfter = 1) }
        api.failNext("/chunks/1", 503, "unavailable", retryAfter = 31_536_000)
        scheduler.kick(sid, urgent = false)
        val delays = mutableListOf<Long>()
        repeat(5) { i ->
            awaitTrue("run $i enqueued") { infos(sid).any { it.state == WorkInfo.State.ENQUEUED } }
            val next = infos(sid).single { it.state == WorkInfo.State.ENQUEUED }
            delays += next.initialDelayMillis
            driver.setAllConstraintsMet(next.id)
            driver.setInitialDelayMet(next.id)
            awaitState(next.id, WorkInfo.State.SUCCEEDED)
            awaitTrue("run $i settled") { infos(sid).none { it.state == WorkInfo.State.BLOCKED } }
        }
        assertEquals(listOf(0L, 30_000, 60_000, 120_000, 900_000), delays)
        assertEquals(SessionStatus.UPLOADED, phone.row(sid).status)
    }

    @Test fun `a transient error retries with backoff and a missing credential keeps the work queued`() {
        val sid = phone.record(chunks = 1)
        phone.seal(sid)
        api.failNext("/sessions/$sid", 503, "unavailable")
        scheduler.kick(sid, urgent = false)
        val w = infos(sid).single()
        driver.setAllConstraintsMet(w.id)
        awaitTrue("retried") { wm.getWorkInfoById(w.id).get()!!.let { it.runAttemptCount == 1 && it.state == WorkInfo.State.ENQUEUED } }
        assertEquals(SessionStatus.SEALED, phone.row(sid).status, "the open failed before UPLOADING")


        // No credential: the work stays queued (retry), nothing is sent.
        SyncWorkers.graph = { SyncWorkers.Graph(phone.uploader(null), scheduler) }
        val sid2 = phone.record(chunks = 1)
        api.log.clear()
        scheduler.kick(sid2, urgent = false)
        val w2 = infos(sid2).single()
        driver.setAllConstraintsMet(w2.id)
        awaitTrue("retried for sign-in") { wm.getWorkInfoById(w2.id).get()!!.let { it.runAttemptCount == 1 && it.state == WorkInfo.State.ENQUEUED } }
        assertEquals(emptyList(), api.log)
    }

    @Test fun `signing in replaces work held in no-credential backoff so it runs now`() {
        SyncWorkers.graph = { SyncWorkers.Graph(phone.uploader(null), scheduler) }
        val sid = phone.record(chunks = 1)
        phone.seal(sid)
        scheduler.kick(sid, urgent = false)
        val held = infos(sid).single()
        driver.setAllConstraintsMet(held.id)
        awaitTrue("held for sign-in") { wm.getWorkInfoById(held.id).get()!!.let { it.runAttemptCount == 1 && it.state == WorkInfo.State.ENQUEUED } }

        SyncWorkers.graph = { SyncWorkers.Graph(phone.uploader(api.client()), scheduler) }
        scheduler.onCredentialsChanged()
        awaitTrue("replaced") { infos(sid).any { it.id != held.id && it.state == WorkInfo.State.ENQUEUED } }
        val fresh = infos(sid).single { it.id != held.id }
        assertEquals(0, fresh.runAttemptCount, "a fresh run, not the backed-off one")
        assertEquals(0, fresh.initialDelayMillis)

        driver.setAllConstraintsMet(fresh.id)
        awaitState(fresh.id, WorkInfo.State.SUCCEEDED)
        assertEquals(SessionStatus.UPLOADED, phone.row(sid).status)
    }

    @Test fun `APPEND_OR_REPLACE - a chunk encoded while the worker runs gets its own run after it`() {
        val sid = phone.record(chunks = 1)
        val inFlight = CountDownLatch(1)
        val release = CountDownLatch(1)
        api.onRequest = { req ->
            if (req.url.encodedPath.endsWith("/chunks/1")) {
                inFlight.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
        }
        scheduler.kick(sid, urgent = false)
        val first = infos(sid).single()
        driver.setAllConstraintsMet(first.id)
        awaitTrue("worker is uploading chunk 1") { inFlight.count == 0L }

        // Chunk 2 is encoded while the worker is busy with chunk 1.
        phone.addChunk(sid)
        scheduler.kick(sid, urgent = false)
        val appended = infos(sid).single { it.id != first.id }
        assertEquals(WorkInfo.State.BLOCKED, appended.state, "chained after the running work")

        release.countDown()
        awaitState(first.id, WorkInfo.State.SUCCEEDED)
        driver.setAllConstraintsMet(appended.id)
        awaitState(appended.id, WorkInfo.State.SUCCEEDED)
        assertEquals(listOf(1, 2), api.chunks[sid]!!.keys.sorted())
        assertEquals(SessionStatus.RECORDING, phone.row(sid).status)
    }

    @Test fun `urgent work is expedited and falls back to normal work when out of quota`() {
        val urgent = WorkUploadScheduler.request("01JF3Z8Q4K7M2N5P8R1S3T6V9W", urgent = true)
        assertTrue(urgent.workSpec.expedited)
        assertEquals(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST, urgent.workSpec.outOfQuotaPolicy)
        assertEquals(10_000, urgent.workSpec.backoffDelayDuration)
        val normal = WorkUploadScheduler.request("01JF3Z8Q4K7M2N5P8R1S3T6V9W", urgent = false)
        assertFalse(normal.workSpec.expedited)
        assertEquals(30_000, normal.workSpec.backoffDelayDuration)
        // A Retry-After delay can't be expedited (expedited work never waits).
        val delayed = WorkUploadScheduler.request("01JF3Z8Q4K7M2N5P8R1S3T6V9W", urgent = true, delayMs = 5_000)
        assertFalse(delayed.workSpec.expedited)
        // Wi-Fi-only never holds back an urgent Session.
        assertEquals(androidx.work.NetworkType.CONNECTED, WorkUploadScheduler.request("x", urgent = true, wifiOnly = true).workSpec.constraints.requiredNetworkType)
        assertEquals(androidx.work.NetworkType.UNMETERED, WorkUploadScheduler.request("x", urgent = false, wifiOnly = true).workSpec.constraints.requiredNetworkType)

        // An urgent Session's expedited work runs end to end.
        val sid = phone.record(chunks = 1, urgent = true)
        phone.seal(sid)
        scheduler.kick(sid, urgent = true)
        val w = infos(sid).single()
        driver.setAllConstraintsMet(w.id)
        awaitState(w.id, WorkInfo.State.SUCCEEDED)
        assertEquals(SessionStatus.UPLOADED, phone.row(sid).status)
    }

    /**
     * Android 16 (F4): a job that runs while our FGS runs counts against the job runtime quota. The
     * system then stops it (`STOP_REASON_QUOTA`). The stopped worker must give the lease back at once, and
     * the in-service uploader, which needs no job, finishes the Session.
     */
    @Test fun `Android 16 quota - a worker stopped for quota releases the lease and the in-service uploader finishes`() {
        val sid = phone.record(chunks = 2)
        phone.seal(sid)
        val inFlight = CountDownLatch(1)
        val block = CountDownLatch(1)
        api.onRequest = { req ->
            if (req.url.encodedPath.endsWith("/chunks/2") && block.count > 0) {
                inFlight.countDown()
                block.await(10, TimeUnit.SECONDS)
            }
        }
        scheduler.kick(sid, urgent = false)
        val w = infos(sid).single()
        driver.setAllConstraintsMet(w.id)
        awaitTrue("worker is uploading chunk 2") { inFlight.count == 0L }
        assertEquals(LeaseOwners.WORKER, phone.row(sid).leaseOwner)

        driver.stopRunningWorkWithReason(w.id, WorkInfo.STOP_REASON_QUOTA)
        block.countDown()
        awaitTrue("lease released") { phone.row(sid).leaseOwner == null }
        assertEquals(SessionStatus.UPLOADING, phone.row(sid).status)
        val stopped = wm.getWorkInfoById(w.id).get()!!
        // WorkManager reschedules a stopped worker (it is not failed or cancelled).
        assertTrue(stopped.state in setOf(WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING, WorkInfo.State.SUCCEEDED), "${stopped.state}")
        if (stopped.state == WorkInfo.State.ENQUEUED) assertEquals(WorkInfo.STOP_REASON_QUOTA, stopped.stopReason)

        // The shift's uploader is not a job: it completes regardless of quota.
        val service = InServiceUploader(phone.uploader(api.client()), phone.repo, scheduler)
        service.kick(sid, urgent = false)
        awaitTrue("in-service upload") { phone.row(sid).status == SessionStatus.UPLOADED }
        runBlocking { service.close() }
        assertEquals(1, api.finalized[sid])
    }

    @Test fun `Android 16 quota - during a shift uploads never wait for a job, and shift end hands off to WorkManager`() {
        // No constraint is ever met: as far as WorkManager is concerned, every job is out of quota.
        val uploader = phone.uploader(api.client())
        val service = InServiceUploader(uploader, phone.repo, scheduler, initialBackoffMs = 60_000)
        val a = phone.record(chunks = 2)
        val b = phone.record(chunks = 1, urgent = true)
        service.kick(a, urgent = false)
        service.kick(b, urgent = true)
        awaitTrue("chunks streamed") { api.chunks[a]?.size == 2 && api.chunks[b]?.size == 1 }
        phone.seal(a)
        service.kick(a, urgent = false)
        awaitTrue("a finalized") { phone.row(a).status == SessionStatus.UPLOADED }
        assertEquals(emptyList(), infos(a) + infos(b), "no job was needed while the FGS runs")

        // b's finalize fails transiently; the shift ends before the retry timer fires.
        phone.seal(b)
        api.failNext("/sessions/$b/finalize", 503, "unavailable")
        service.kick(b, urgent = true)
        awaitTrue("b retry parked") { api.log.contains("POST /sessions/$b/finalize") && b in service.pending() && service.running == null }
        runBlocking { service.close() }

        val handed = infos(b).single()
        assertEquals(WorkInfo.State.ENQUEUED, handed.state)
        assertNull(phone.row(b).leaseOwner)
        assertEquals(emptyList(), infos(a), "an uploaded Session isn't handed off")
        driver.setAllConstraintsMet(handed.id)
        awaitState(handed.id, WorkInfo.State.SUCCEEDED)
        assertEquals(SessionStatus.UPLOADED, phone.row(b).status)
    }

    @Test fun `Wi-Fi-only on a metered network hands plain Sessions to WorkManager and uploads urgent ones now`() = runBlocking {
        val handed = java.util.Collections.synchronizedList(mutableListOf<Pair<String, Boolean>>())
        val fallback = object : UploadScheduler {
            override fun kick(id: String, urgent: Boolean) { handed += id to urgent }
            override fun kickAll() {}
        }
        val plain = phone.record(chunks = 1)
        val urgent = phone.record(chunks = 1, urgent = true)
        val late = phone.record(chunks = 1)
        phone.repo.markUrgent(late) // the hint came after a plain kick: Room decides
        val service = InServiceUploader(phone.uploader(api.client()), phone.repo, fallback, holdForWifi = { true })
        service.kick(plain, urgent = false)
        service.kick(urgent, urgent = true)
        service.kick(late, urgent = false)
        awaitTrue("urgent ones streamed") { api.chunks[urgent]?.size == 1 && api.chunks[late]?.size == 1 }
        awaitTrue("plain one handed off") { (plain to false) in handed }
        assertNull(api.chunks[plain], "nothing sent on the metered network")
        handed.clear()
        service.close()
        // the shift-end hand-off keeps each Session's urgency
        assertEquals(setOf(plain to false, urgent to true, late to true), handed.toSet())
    }

    @Test fun `the in-service uploader takes urgent Sessions first and holds sign-in waits until credentials change`() = runBlocking {
        val client = java.util.concurrent.atomic.AtomicReference<fieldvoice.sync.api.UploadClient?>(null)
        val order = java.util.Collections.synchronizedList(mutableListOf<String>())
        val uploader = fieldvoice.sync.upload.SessionUploader(phone.repo, phone.store, { client.get() }, { UploadIdentity(USER, DEVICE) }, { fieldvoice.sync.trust.TestTrust.phone() })
        val n1 = phone.record(chunks = 1)
        val n2 = phone.record(chunks = 1)
        val u = phone.record(chunks = 1, urgent = true)
        val service = InServiceUploader(uploader, phone.repo, scheduler)
        listOf(n1, n2, u).forEach { service.kick(it, urgent = it == u) }
        awaitTrue("all parked for sign-in") { service.pending() == setOf(n1, n2, u) && service.running == null }
        assertEquals(emptyList(), api.log)

        client.set(api.client())
        api.onRequest = { if (it.method == "PUT" && it.url.pathSegments.size == 4) order += it.url.pathSegments[3] }
        service.onCredentialsChanged()
        awaitTrue("all streamed") { listOf(n1, n2, u).all { api.chunks[it]?.size == 1 } }
        assertEquals(u, order.first(), "urgent first")
        service.close()
    }
}
