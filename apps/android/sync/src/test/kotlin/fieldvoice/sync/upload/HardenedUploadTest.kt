package fieldvoice.sync.upload

import fieldvoice.core.model.session.SessionManifest
import fieldvoice.core.model.session.SessionStatus
import fieldvoice.core.security.AppendSink
import fieldvoice.core.security.FileCipher
import fieldvoice.core.security.KeyLockedException
import fieldvoice.core.security.PlaintextFileCipher
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.InputStream
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * T5.8: a hardened Session's chunks go up as stored, FVE1 ciphertext, so they need no key; the server's
 * test decrypt (services/api `test_hardened_upload.py`) replaces the phone's plaintext digest check.
 */
@RunWith(RobolectricTestRunner::class)
class HardenedUploadTest {
    /** The Session key behind K_read (T5.7): audio can't be read while [locked]; JSON files stand in as readable. */
    private class LockableCipher : FileCipher by PlaintextFileCipher {
        @Volatile var locked = false

        override fun openRead(f: File, aad: ByteArray): InputStream {
            if (locked && f.name.endsWith(".flac")) throw KeyLockedException("device locked")
            return PlaintextFileCipher.openRead(f, aad)
        }

        override fun openAppend(f: File, aad: ByteArray): AppendSink = PlaintextFileCipher.openAppend(f, aad)
    }

    private val cipher = LockableCipher()
    private val enc = SessionManifest.Enc.of(kid = "K_1AGV5AdWSYdD-6bQWQqQzBdTr78zz0oELQC4VJ91c", wrappedDek = "BAAA")
    private val hardened = Phone(cipher = cipher, encFor = { enc })
    private val api = FakeApi()

    @After fun tearDown() {
        api.close()
        hardened.close()
    }

    private fun sync(u: SessionUploader, sid: String) = runBlocking { u.syncOnce(sid, LeaseOwners.WORKER) }

    @Test fun `hardened chunks upload as FVE1 while the device is locked`() {
        val sid = hardened.record(chunks = 2)
        val m = hardened.seal(sid)
        assertNotNull(m.enc)
        cipher.locked = true
        val u = hardened.uploader(api.client())

        assertEquals(SyncOutcome.Done, sync(u, sid))
        assertEquals<Set<Int>?>(setOf(1, 2), api.encryptedChunks[sid])
        val chunkPuts = api.requests.filter { "/chunks/" in it.url.encodedPath }
        assertTrue(chunkPuts.all { it.headers["Content-Type"]!!.startsWith(FVE1_TYPE) })
        // The bytes as stored on disk, not read through the cipher.
        val onDisk = File(hardened.store.dir(fieldvoice.core.model.SessionId(sid)).audio, "0001.flac").readBytes()
        assertEquals(sha256Hex(onDisk), api.chunks[sid]!![1])
        assertEquals(SessionStatus.UPLOADED, hardened.row(sid).status)
    }

    @Test fun `a baseline Session waits for its key instead`() {
        val baseline = Phone(cipher = cipher)
        try {
            val sid = baseline.record(chunks = 1)
            cipher.locked = true
            val r = runBlocking { baseline.uploader(api.client()).syncOnce(sid, LeaseOwners.WORKER) }
            assertIs<SyncOutcome.Retry>(r)
            assertTrue(api.requests.none { "/chunks/" in it.url.encodedPath })
        } finally {
            baseline.close()
        }
    }
}
