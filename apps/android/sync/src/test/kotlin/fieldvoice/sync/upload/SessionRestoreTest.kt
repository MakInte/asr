package fieldvoice.sync.upload

import fieldvoice.core.model.SessionId
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.core.model.session.SessionStatus
import fieldvoice.storage.SessionFileStore.Withdrawal
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Red team: a Session this phone already asked the server to cancel or discard can be taken out of the
 * trash, but only to keep it here: it never uploads again, and the server's "abandoned" 409 is final.
 */
@RunWith(RobolectricTestRunner::class)
class SessionRestoreTest {
    private val phone = Phone()
    private val api = FakeApi()
    private val trash = SessionTrash(phone.repo, phone.store, cancel = {}, discard = {})

    @After fun tearDown() {
        api.close()
        phone.close()
    }

    private fun sync(sid: String) = runBlocking { phone.uploader(api.client()).syncOnce(sid, LeaseOwners.WORKER) }

    @Test fun `a discarded Session restored from the trash is kept on the phone and never uploaded`() {
        val sid = phone.record(chunks = 1)
        phone.seal(sid)
        assertTrue(runBlocking { trash.trash(sid) })
        val discarder = SessionDiscarder(phone.repo, phone.store, { api.client() }, { fieldvoice.sync.trust.TestTrust.phone() }, nowUtcMs = phone.clock)

        val r = runBlocking { trash.restore(sid) }
        assertEquals(RestoreOutcome.KeptOnPhone(SessionTrash.KEPT_ON_PHONE), r)
        assertEquals(SessionStatus.FAILED, phone.row(sid).status)
        assertEquals(SessionTrash.KEPT_ON_PHONE, phone.row(sid).lastError)

        // The discard still goes: the restore is local only.
        assertEquals(CancelRun.Done("discarded"), runBlocking { discarder.discardOnce(sid) })
        // A support retry (FAILED → SEALED) doesn't send it either.
        runBlocking { check(phone.repo.transition(sid, setOf(SessionStatus.FAILED), SessionStatus.SEALED)) }
        assertIs<SyncOutcome.Failed>(sync(sid))
        assertEquals(SessionStatus.FAILED, phone.row(sid).status)
        assertEquals(listOf("POST /sessions/$sid/discard"), api.log)
    }

    @Test fun `a cancelled Session restored from the trash is still cancelled on the server`() {
        val sid = phone.record(chunks = 1)
        assertEquals(SyncOutcome.MoreLater, sync(sid))
        phone.seal(sid)
        val d = phone.store.dir(SessionId(sid))
        d.manifest.writeText(FieldVoiceJson.encodeToString(SessionManifest.serializer(), phone.store.readManifest(SessionId(sid))!!.copy(seal = null)) + "\n")
        assertTrue(runBlocking { trash.trash(sid) })
        assertEquals(Withdrawal.CANCEL, phone.store.withdrawn(SessionId(sid)))

        assertIs<RestoreOutcome.KeptOnPhone>(runBlocking { trash.restore(sid) })
        val canceller = SessionCanceller(phone.repo, { api.client() }, nowUtcMs = phone.clock, withdrawn = { phone.store.withdrawn(SessionId(it)) != null })
        assertEquals(CancelRun.Done("cancelled"), runBlocking { canceller.cancelOnce(sid) })
        assertTrue(sid in api.cancelled)
    }

    @Test fun `a Session the server never heard of goes back to the queue and uploads`() {
        val sid = phone.record(chunks = 1)
        phone.seal(sid)
        // As an older build sealed it, and nothing of it reached the server: no request is owed.
        val d = phone.store.dir(SessionId(sid))
        d.manifest.writeText(FieldVoiceJson.encodeToString(SessionManifest.serializer(), phone.store.readManifest(SessionId(sid))!!.copy(seal = null)) + "\n")
        assertTrue(runBlocking { trash.trash(sid) })
        assertEquals(null, phone.store.withdrawn(SessionId(sid)))

        assertEquals(RestoreOutcome.Restored, runBlocking { trash.restore(sid) })
        assertEquals(SessionStatus.SEALED, phone.row(sid).status)
        assertEquals(SyncOutcome.Done, sync(sid))
        assertEquals(SessionStatus.UPLOADED, phone.row(sid).status)
    }

    @Test fun `restore refuses what isn't in the trash or has nothing sealed`() {
        val sid = phone.record(chunks = 1)
        assertIs<RestoreOutcome.Refused>(runBlocking { trash.restore(sid) })
        runBlocking { check(phone.repo.transition(sid, setOf(SessionStatus.RECORDING), SessionStatus.TRASHED)) } // cancel recording
        assertIs<RestoreOutcome.Refused>(runBlocking { trash.restore(sid) })
        assertEquals(SessionStatus.TRASHED, phone.row(sid).status)
    }

    @Test fun `the server's abandoned 409 is final - kept on the phone, no retry loop`() {
        val sid = phone.record(chunks = 2)
        assertEquals(SyncOutcome.MoreLater, sync(sid))
        api.cancelled += sid // cancelled on the server (by this phone before a restore, say)
        phone.addChunk(sid)
        phone.seal(sid)

        val out = sync(sid)
        assertEquals(SyncOutcome.Failed(SessionTrash.KEPT_ON_PHONE), out)
        assertEquals(SessionStatus.FAILED, phone.row(sid).status)
        assertEquals(SessionTrash.KEPT_ON_PHONE, phone.row(sid).lastError, "not a bug alarm")
        assertEquals(Withdrawal.CANCEL, phone.store.withdrawn(SessionId(sid)))
        val sent = api.log.size

        runBlocking { check(phone.repo.transition(sid, setOf(SessionStatus.FAILED), SessionStatus.SEALED)) }
        assertIs<SyncOutcome.Failed>(sync(sid))
        assertEquals(sent, api.log.size, "nothing more is sent")
    }

    @Test fun `an abandoned 409 on finalize is final too`() {
        val sid = phone.record(chunks = 1)
        phone.seal(sid)
        api.fault({ it.url.encodedPath.endsWith("/finalize") }) {
            FakeApi.json(409, FakeApi.problem(409, "invalid_transition", "session is abandoned: the worker cancelled it"))
        }
        assertEquals(SyncOutcome.Failed(SessionTrash.KEPT_ON_PHONE), sync(sid))
        assertEquals(1, api.log.count { it.endsWith("/finalize") })
    }
}
