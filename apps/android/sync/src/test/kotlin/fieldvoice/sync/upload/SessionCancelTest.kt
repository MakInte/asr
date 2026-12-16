package fieldvoice.sync.upload

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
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
import java.util.concurrent.Executors
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Red team: a Session discarded on the phone ("cancel recording", Trash) after parts of it went up is
 * cancelled on the server (`DELETE /sessions/{sid}`), and nothing more of it is uploaded.
 */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
class SessionCancelTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val phone = Phone()
    private val api = FakeApi()
    private val logs = mutableListOf<String>()
    private val canceller = SessionCanceller(phone.repo, { api.client() }, log = { logs += it }, nowUtcMs = phone.clock)

    @After fun tearDown() {
        api.close()
        phone.close()
    }

    private fun trash(sid: String) = runBlocking {
        check(phone.repo.transition(sid, setOf(SessionStatus.RECORDING, SessionStatus.CLOSING, SessionStatus.SEALED), SessionStatus.TRASHED))
    }

    private fun cancel(sid: String) = runBlocking { canceller.cancelOnce(sid) }

    private fun deletes(sid: String) = api.log.count { it == "DELETE /sessions/$sid" }

    @Test fun `a Session discarded while its chunks were uploading is cancelled on the server`() {
        val sid = phone.record(chunks = 2)
        assertEquals(SyncOutcome.MoreLater, runBlocking { phone.uploader(api.client()).syncOnce(sid, LeaseOwners.SERVICE) })
        assertEquals(2, api.chunks[sid]!!.size)
        trash(sid)

        assertEquals(CancelRun.Done("cancelled"), cancel(sid))
        assertTrue(sid in api.cancelled)
        assertTrue(api.chunks[sid] == null, "the server dropped what it stored")
        assertEquals("upload-token", api.requests.last().headers["Authorization"]!!.removePrefix("Bearer "))
        // A repeat (a retried worker) is answered 200 too.
        assertEquals(CancelRun.Done("cancelled"), cancel(sid))
    }

    @Test fun `the server never saw it - 404 is done`() {
        val sid = phone.record(chunks = 1)
        trash(sid)
        assertEquals(CancelRun.Done("not on the server"), cancel(sid))
        assertEquals(1, deletes(sid))
    }

    @Test fun `already finalized - 409 is done, and the row says it was too late`() {
        val sid = phone.record(chunks = 1)
        phone.seal(sid)
        assertEquals(SyncOutcome.Done, runBlocking { phone.uploader(api.client()).syncOnce(sid, LeaseOwners.WORKER) })
        runBlocking { check(phone.repo.transition(sid, setOf(SessionStatus.UPLOADED), SessionStatus.TRASHED)) }

        assertEquals(CancelRun.Done("too late"), cancel(sid))
        assertTrue(phone.row(sid).lastError!!.startsWith("cancel refused: already processed on the server (invalid_transition)"))
        assertTrue(logs.any { "already processed" in it })
    }

    @Test fun `a Session restored from the trash is not cancelled`() {
        val sid = phone.record(chunks = 1)
        phone.seal(sid)
        runBlocking {
            check(phone.repo.transition(sid, setOf(SessionStatus.SEALED), SessionStatus.TRASHED))
            check(phone.repo.transition(sid, setOf(SessionStatus.TRASHED), SessionStatus.SEALED))
        }
        assertEquals(CancelRun.Done("restored (SEALED)"), cancel(sid))
        assertEquals(0, deletes(sid))
    }

    @Test fun `it waits while an upload run holds the Session, and retries server errors and missing sign-in`() {
        val sid = phone.record(chunks = 1)
        runBlocking { check(phone.repo.acquireLease(sid, LeaseOwners.SERVICE)) }
        trash(sid)
        assertIs<CancelRun.Retry>(cancel(sid))
        assertEquals(0, deletes(sid))
        runBlocking { phone.repo.releaseLease(sid, LeaseOwners.SERVICE) }

        api.failNext("/sessions/$sid", 503, "unavailable")
        assertIs<CancelRun.Retry>(cancel(sid))
        assertIs<CancelRun.WaitForSignIn>(runBlocking { SessionCanceller(phone.repo, { api.client(token = { null }) }).cancelOnce(sid) })
        assertIs<CancelRun.WaitForSignIn>(runBlocking { SessionCanceller(phone.repo, { null }).cancelOnce(sid) })
    }

    @Test fun `an upload run stops at its next request once the Session is discarded`() {
        val sid = phone.record(chunks = 3)
        api.onRequest = { req ->
            if (req.url.encodedPath.endsWith("/chunks/1")) trash(sid)
        }
        assertEquals(SyncOutcome.Done, runBlocking { phone.uploader(api.client()).syncOnce(sid, LeaseOwners.SERVICE) })
        assertEquals(listOf("PUT /sessions/$sid", "PUT /sessions/$sid/chunks/1"), api.log)
        assertEquals(null, phone.row(sid).leaseOwner, "lease released for the cancel")
    }

    @Test fun `the cancel work drops the Session's pending upload work and sends the DELETE`() {
        val executor = Executors.newFixedThreadPool(2)
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context, Configuration.Builder().setExecutor(executor).build(), WorkManagerTestInitHelper.ExecutorsMode.PRESERVE_EXECUTORS,
        )
        val wm = WorkManager.getInstance(context)
        try {
            val sid = phone.record(chunks = 1)
            assertEquals(SyncOutcome.MoreLater, runBlocking { phone.uploader(api.client()).syncOnce(sid, LeaseOwners.SERVICE) })
            val uploads = WorkUploadScheduler({ wm }, phone.repo)
            SyncWorkers.graph = { SyncWorkers.Graph(phone.uploader(api.client()), uploads, canceller) }
            uploads.kick(sid, urgent = false)
            val pendingUpload = wm.getWorkInfosForUniqueWork(WorkUploadScheduler.uniqueName(sid)).get().single()
            assertEquals(WorkInfo.State.ENQUEUED, pendingUpload.state)

            trash(sid)
            CancelScheduler { wm }.enqueue(sid)
            assertEquals(WorkInfo.State.CANCELLED, wm.getWorkInfoById(pendingUpload.id).get()!!.state)
            val work = wm.getWorkInfosForUniqueWork(CancelScheduler.uniqueName(sid)).get().single()
            assertEquals(CancelScheduler.BACKOFF_S * 1000, CancelScheduler.request(sid).workSpec.backoffDelayDuration)
            WorkManagerTestInitHelper.getTestDriver(context)!!.setAllConstraintsMet(work.id)
            val end = System.currentTimeMillis() + 10_000
            while (wm.getWorkInfoById(work.id).get()!!.state != WorkInfo.State.SUCCEEDED) {
                check(System.currentTimeMillis() < end) { "cancel work is ${wm.getWorkInfoById(work.id).get()!!.state}" }
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                Thread.sleep(20)
            }
            assertTrue(sid in api.cancelled)
            assertEquals("DELETE /sessions/$sid", api.log.last(), "nothing was uploaded after the cancel")
        } finally {
            SyncWorkers.graph = null
            WorkManagerTestInitHelper.closeWorkDatabase()
            executor.shutdownNow()
        }
    }
}
