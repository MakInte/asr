package fieldvoice.sync.upload

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.core.model.session.SessionStatus
import fieldvoice.storage.Retention
import fieldvoice.storage.SessionFileStore.Withdrawal
import fieldvoice.sync.auth.SoftDeviceKey
import fieldvoice.sync.trust.DeviceUploadTrust
import fieldvoice.sync.trust.TestTrust
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.LooperMode
import java.util.concurrent.Executors
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Red team (round-2 contract §3): a sealed Session the worker trashes is discarded on the server with its
 * signed manifest, so its seal seq shows as discarded instead of missing; an older one is cancelled.
 */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
class SessionDiscardTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val phone = Phone()
    private val api = FakeApi()
    private val logs = mutableListOf<String>()
    private val cancels = mutableListOf<String>()
    private val discards = mutableListOf<String>()
    private val trash = SessionTrash(phone.repo, phone.store, cancel = { cancels += it }, discard = { discards += it })
    private val discarder = discarder()

    private fun discarder(api: () -> fieldvoice.sync.api.UploadClient? = { this.api.client() }, trust: () -> fieldvoice.sync.trust.UploadTrust? = { TestTrust.phone() }) =
        SessionDiscarder(phone.repo, phone.store, api, trust, log = { logs += it }, nowUtcMs = phone.clock)

    @After fun tearDown() {
        api.close()
        phone.close()
    }

    private fun discard(sid: String, d: SessionDiscarder = discarder) = runBlocking { d.discardOnce(sid) }

    private fun posts(sid: String) = api.log.count { it == "POST /sessions/$sid/discard" }

    private fun sentJws(sid: String): String {
        val body = api.requests.last { it.url.encodedPath.endsWith("/sessions/$sid/discard") }.body!!.utf8()
        return (FieldVoiceJson.parseToJsonElement(body) as JsonObject)["manifest_jws"]!!.jsonPrimitive.content
    }

    @Test fun `a sealed Session nobody uploaded is discarded with the JWS made at its seal`() {
        val sid = phone.record(chunks = 1)
        val m = phone.seal(sid)
        assertTrue(runBlocking { trash.trash(sid) })
        assertEquals(SessionStatus.TRASHED, phone.row(sid).status)
        assertEquals(Withdrawal.DISCARD, phone.store.withdrawn(SessionId(sid)))
        assertEquals(listOf(sid), discards)
        assertTrue(cancels.isEmpty())

        assertEquals(CancelRun.Done("discarded"), discard(sid))
        assertEquals(1L, api.discarded[sid])
        assertEquals(phone.store.signature(SessionId(sid), m), sentJws(sid))
        assertNull(phone.store.pendingDiscard(SessionId(sid)), "settled: the body is gone")
        assertEquals(CancelRun.Done("nothing to discard"), discard(sid))
        assertEquals(1, posts(sid))
    }

    @Test fun `a sealed Session whose parts went up is discarded, and the server drops them`() {
        val sid = phone.record(chunks = 2)
        assertEquals(SyncOutcome.MoreLater, runBlocking { phone.uploader(api.client()).syncOnce(sid, LeaseOwners.SERVICE) })
        phone.seal(sid)
        assertTrue(runBlocking { trash.trash(sid) })
        assertEquals(CancelRun.Done("discarded"), discard(sid))
        assertTrue(sid in api.cancelled)
        assertNull(api.chunks[sid])
        // Nothing more of it uploads: the row is TRASHED.
        assertEquals(SyncOutcome.Done, runBlocking { phone.uploader(api.client()).syncOnce(sid, LeaseOwners.WORKER) })
        assertEquals("POST /sessions/$sid/discard", api.log.last())
    }

    @Test fun `the discard is still sent after retention purged the package`() {
        val sid = phone.record(chunks = 1)
        phone.seal(sid)
        assertTrue(runBlocking { trash.trash(sid) })
        phone.clock.advance(25 * 60 * 60_000L)
        assertEquals(listOf(sid), runBlocking { Retention(phone.repo, phone.store, phone.clock).run() }.trashPurged)
        assertFalse(phone.store.dir(SessionId(sid)).root.exists())

        assertEquals(CancelRun.Done("discarded"), discard(sid))
        assertEquals(1L, api.discarded[sid])
    }

    @Test fun `already finalized - 409 is final, and the row says it was too late`() {
        val sid = phone.record(chunks = 1)
        phone.seal(sid)
        assertEquals(SyncOutcome.Done, runBlocking { phone.uploader(api.client()).syncOnce(sid, LeaseOwners.WORKER) })
        assertTrue(runBlocking { trash.trash(sid) })
        assertEquals(CancelRun.Done("too late"), discard(sid))
        assertTrue(phone.row(sid).lastError!!.startsWith("discard refused: already processed on the server (invalid_transition)"))
        assertNull(phone.store.pendingDiscard(SessionId(sid)))
    }

    @Test fun `server errors, a held lease and a missing credential are retried, other refusals are final`() {
        val sid = phone.record(chunks = 1)
        phone.seal(sid)
        runBlocking { check(phone.repo.acquireLease(sid, LeaseOwners.SERVICE)) }
        assertTrue(runBlocking { trash.trash(sid) })
        assertIs<CancelRun.Retry>(discard(sid))
        assertEquals(0, posts(sid))
        runBlocking { phone.repo.releaseLease(sid, LeaseOwners.SERVICE) }

        api.failNext("/sessions/$sid/discard", 503, "unavailable")
        assertIs<CancelRun.Retry>(discard(sid))
        assertIs<CancelRun.WaitForSignIn>(discard(sid, discarder(api = { null })))
        assertIs<CancelRun.WaitForSignIn>(discard(sid, discarder(api = { api.client(token = { null }) })))
        assertNotNull(phone.store.pendingDiscard(SessionId(sid)), "still owed")

        api.failNext("/sessions/$sid/discard", 403, "device_revoked")
        assertIs<CancelRun.Done>(discard(sid))
        assertTrue(logs.any { "refused for good" in it })
        assertNull(phone.store.pendingDiscard(SessionId(sid)))
    }

    @Test fun `a JWS from a device key the server no longer holds is signed again once`() {
        val stale = DeviceUploadTrust(SoftDeviceKey(), TestTrust.pinned())
        val old = Phone(signAtSeal = { stale.signManifest(it) })
        try {
            val sid = old.record(chunks = 1)
            old.seal(sid)
            assertTrue(runBlocking { SessionTrash(old.repo, old.store, {}, {}).trash(sid) })
            val d = SessionDiscarder(old.repo, old.store, { api.client() }, { TestTrust.phone() }, nowUtcMs = old.clock)
            assertEquals(CancelRun.Done("discarded"), runBlocking { d.discardOnce(sid) })
            assertEquals(2, posts(sid))
        } finally {
            old.close()
        }
    }

    @Test fun `a Session sealed unsigned is signed when the discard goes, and waits for a device key`() {
        val unsigned = Phone(signAtSeal = { null })
        try {
            val sid = unsigned.record(chunks = 1)
            unsigned.seal(sid)
            assertTrue(runBlocking { SessionTrash(unsigned.repo, unsigned.store, {}, {}).trash(sid) })
            val noKey = SessionDiscarder(unsigned.repo, unsigned.store, { api.client() }, { null }, nowUtcMs = unsigned.clock)
            assertIs<CancelRun.WaitForSignIn>(runBlocking { noKey.discardOnce(sid) })
            val d = SessionDiscarder(unsigned.repo, unsigned.store, { api.client() }, { TestTrust.phone() }, nowUtcMs = unsigned.clock)
            assertEquals(CancelRun.Done("discarded"), runBlocking { d.discardOnce(sid) })
        } finally {
            unsigned.close()
        }
    }

    @Test fun `a Session sealed without a seal block that reached the server is cancelled instead`() {
        val sid = phone.record(chunks = 1)
        assertEquals(SyncOutcome.MoreLater, runBlocking { phone.uploader(api.client()).syncOnce(sid, LeaseOwners.SERVICE) })
        phone.seal(sid)
        // As an older build sealed it: no seal block.
        val d = phone.store.dir(SessionId(sid))
        val m = phone.store.readManifest(SessionId(sid))!!.copy(seal = null)
        d.manifest.writeText(FieldVoiceJson.encodeToString(fieldvoice.core.model.session.SessionManifest.serializer(), m) + "\n")

        assertTrue(runBlocking { trash.trash(sid) })
        assertEquals(listOf(sid), cancels)
        assertTrue(discards.isEmpty())
        assertEquals(Withdrawal.CANCEL, phone.store.withdrawn(SessionId(sid)))
        assertNull(phone.store.pendingDiscard(SessionId(sid)))
    }

    @Test fun `only a Session capture closed can be trashed, once`() {
        val sid = phone.record(chunks = 1)
        assertFalse(runBlocking { trash.trash(sid) }, "RECORDING is capture's")
        phone.seal(sid)
        assertTrue(runBlocking { trash.trash(sid) })
        assertFalse(runBlocking { trash.trash(sid) })
        assertEquals(listOf(sid), discards)
    }

    @Test fun `the discard work drops the Session's pending upload work and posts the discard`() {
        val executor = Executors.newFixedThreadPool(2)
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context, Configuration.Builder().setExecutor(executor).build(), WorkManagerTestInitHelper.ExecutorsMode.PRESERVE_EXECUTORS,
        )
        val wm = WorkManager.getInstance(context)
        try {
            val sid = phone.record(chunks = 1)
            phone.seal(sid)
            val uploads = WorkUploadScheduler({ wm }, phone.repo)
            SyncWorkers.graph = { SyncWorkers.Graph(phone.uploader(api.client()), uploads, discarder = discarder) }
            uploads.kick(sid, urgent = false)
            val pendingUpload = wm.getWorkInfosForUniqueWork(WorkUploadScheduler.uniqueName(sid)).get().single()

            val real = SessionTrash(phone.repo, phone.store, cancel = {}, discard = { DiscardScheduler { wm }.enqueue(it) })
            assertTrue(runBlocking { real.trash(sid) })
            assertEquals(WorkInfo.State.CANCELLED, wm.getWorkInfoById(pendingUpload.id).get()!!.state)
            val work = wm.getWorkInfosForUniqueWork(DiscardScheduler.uniqueName(sid)).get().single()
            assertEquals(DiscardScheduler.BACKOFF_S * 1000, DiscardScheduler.request(sid).workSpec.backoffDelayDuration)
            WorkManagerTestInitHelper.getTestDriver(context)!!.setAllConstraintsMet(work.id)
            val end = System.currentTimeMillis() + 10_000
            while (wm.getWorkInfoById(work.id).get()!!.state != WorkInfo.State.SUCCEEDED) {
                check(System.currentTimeMillis() < end) { "discard work is ${wm.getWorkInfoById(work.id).get()!!.state}" }
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                Thread.sleep(20)
            }
            assertEquals(1L, api.discarded[sid])
            assertEquals(listOf("POST /sessions/$sid/discard"), api.log, "nothing was uploaded")
        } finally {
            SyncWorkers.graph = null
            WorkManagerTestInitHelper.closeWorkDatabase()
            executor.shutdownNow()
        }
    }
}
