package fieldvoice.storage

import androidx.test.ext.junit.runners.AndroidJUnit4
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.ShiftId
import fieldvoice.core.model.session.SessionStatus
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.aead.PredefinedAeadParameters
import fieldvoice.core.security.PlaintextFileCipher
import fieldvoice.security.KeyScope
import fieldvoice.security.StreamingFileCipher
import fieldvoice.security.TinkKeyProvider
import fieldvoice.security.WrappingKey
import fieldvoice.storage.RetentionConfig.Companion.DAY_MS
import fieldvoice.storage.RetentionConfig.Companion.HOUR_MS
import fieldvoice.storage.db.DbTestSupport
import fieldvoice.storage.db.DraftTranscriptEntity
import fieldvoice.storage.db.FieldVoiceDatabase
import fieldvoice.storage.db.SessionRepository
import fieldvoice.storage.db.ShiftStatus
import fieldvoice.storage.db.TestWallClock
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * T2.9 `RetentionWorker` rules (08 §3.5, E5) and T5.5's crypto-shred (10 §4.10): trash 24 h, acked audio until
 * DONE or 24 h after the verified receipt, never un-acked audio, shift logs 12 h, tombstones 30 days.
 */
@RunWith(AndroidJUnit4::class)
class RetentionTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var db: FieldVoiceDatabase
    private lateinit var repo: SessionRepository
    private val clock = TestWallClock()
    private val store by lazy { SessionFileStore(File(tmp.root, "pkg"), PlaintextFileCipher) }
    private val shredded = mutableListOf<String>()
    private val shift = DbTestSupport.shift()

    @Before fun setUp() = runBlocking {
        db = DbTestSupport.open(tmp.newFile("fv.db").also { it.delete() })
        repo = SessionRepository(db, clock) { error(it) }
        db.shifts().upsert(shift)
    }

    @After fun tearDown() = db.close()

    private fun retention(live: String? = null) = Retention(
        repo, store, clock,
        shredSession = { shredded += "session-${it.value}" },
        shredShift = { shredded += "shift-${it.value}" },
        liveShift = { live },
    )

    /** A package on disk, a draft transcript and its row in [status], recorded [ageMs] ago. */
    private fun session(status: SessionStatus, ageMs: Long = 0, ackedAgoMs: Long? = null, jws: String? = RECEIPT): String = runBlocking {
        val row = DbTestSupport.session(shift.id, status = status, createdUtcMs = clock() - ageMs)
            .copy(ackedUtcMs = ackedAgoMs?.let { clock() - it }, receiptJws = ackedAgoMs?.let { jws })
        db.sessions().insert(row)
        File(store.dir(SessionId(row.id)).audio, "0001.flac").apply { parentFile.mkdirs(); writeBytes(ByteArray(8)) }
        db.drafts().upsert(DraftTranscriptEntity(row.id, "sherpa", "m", "gas leak by the north gate", "[]", clock()))
        row.id
    }

    private fun draft(id: String) = runBlocking { db.drafts().get(id) }

    private companion object {
        const val RECEIPT = "eyJhbGciOiJFUzI1NiJ9.e30.c2ln"
    }

    private fun exists(id: String) = store.dir(SessionId(id)).root.exists()
    private fun status(id: String) = runBlocking { repo.get(id)?.status }

    @Test fun `trash is purged after its 24 h undo window, then the tombstone after 30 days`() = runBlocking {
        val id = session(SessionStatus.RECORDING)
        assertTrue(repo.transition(id, setOf(SessionStatus.RECORDING), SessionStatus.TRASHED))
        clock.advance(23 * HOUR_MS)
        assertTrue(retention().run().trashPurged.isEmpty(), "still restorable")
        assertTrue(exists(id))

        clock.advance(2 * HOUR_MS)
        assertEquals(listOf(id), retention().run().trashPurged)
        assertFalse(exists(id))
        assertEquals(SessionStatus.PURGED, status(id))
        assertEquals(listOf("session-$id"), shredded, "the data key is shredded too")
        assertTrue(retention().run().trashPurged.isEmpty(), "idempotent")

        clock.advance(31 * DAY_MS)
        assertEquals(1, retention().run().tombstonesDeleted)
        assertNull(status(id))
    }

    @Test fun `nothing is deleted without a verified receipt, however old`() = runBlocking {
        val ids = listOf(
            SessionStatus.SEALED, SessionStatus.UPLOADING, SessionStatus.UPLOADED, SessionStatus.RESULT_READY,
            SessionStatus.REVIEWING, SessionStatus.DONE, SessionStatus.FAILED,
        ).map { session(it, ageMs = 60 * DAY_MS) }
        // acked but with no receipt kept: not something the uploader writes, and still not enough.
        val noJws = session(SessionStatus.DONE, ageMs = 60 * DAY_MS, ackedAgoMs = 59 * DAY_MS, jws = null)

        clock.advance(365 * DAY_MS)
        val r = retention().run()
        assertTrue(r.ackedShredded.isEmpty())
        assertTrue(shredded.isEmpty(), "no key deleted")
        for (id in ids + noJws) {
            assertTrue(exists(id), "$id kept")
            assertNotNull(draft(id))
        }
        assertEquals(SessionStatus.DONE, status(noJws))
    }

    @Test fun `an acked Session goes as soon as its report is settled`() = runBlocking {
        val id = session(SessionStatus.RESULT_READY, ackedAgoMs = HOUR_MS)
        assertTrue(retention().run().ackedShredded.isEmpty(), "review still open, receipt 1 h old")
        assertTrue(exists(id))

        assertTrue(repo.transition(id, setOf(SessionStatus.RESULT_READY), SessionStatus.DONE))
        assertEquals(listOf(id), retention().run().ackedShredded)
        assertEquals(listOf("session-$id"), shredded)
        assertFalse(exists(id))
        assertNull(draft(id), "the on-device transcript goes too")
        assertEquals(SessionStatus.PURGED, status(id))
        assertTrue(retention().run().ackedShredded.isEmpty(), "idempotent")
    }

    @Test fun `an acked Session still in review goes 24 h after the receipt and is purged once DONE`() = runBlocking {
        val id = session(SessionStatus.UPLOADED, ackedAgoMs = 0)
        clock.advance(23 * HOUR_MS)
        assertTrue(retention().run().ackedShredded.isEmpty())

        clock.advance(2 * HOUR_MS)
        assertEquals(listOf(id), retention().run().ackedShredded)
        assertFalse(exists(id))
        val row = repo.get(id)!!
        assertEquals(SessionStatus.UPLOADED, row.status, "the review goes on, from the server's copy")
        assertEquals(clock(), row.shreddedUtcMs)
        assertTrue(retention().run().ackedShredded.isEmpty(), "shredded once")

        assertTrue(repo.transition(id, setOf(SessionStatus.UPLOADED), SessionStatus.RESULT_READY))
        assertTrue(repo.transition(id, setOf(SessionStatus.RESULT_READY), SessionStatus.DONE))
        assertEquals(listOf(id), retention().run().ackedShredded)
        assertEquals(SessionStatus.PURGED, status(id))
    }

    @Test fun `the data key is deleted before the files`() = runBlocking {
        val id = session(SessionStatus.DONE, ackedAgoMs = 0)
        var packageAtShred: Boolean? = null
        Retention(repo, store, clock, shredSession = { packageAtShred = exists(it.value) }).run()
        assertEquals(true, packageAtShred, "the key went while the files were still there")
        assertFalse(exists(id))
    }

    @Test fun `a failed shred leaves the row for the next run`() = runBlocking {
        val id = session(SessionStatus.DONE, ackedAgoMs = 0)
        val failing = Retention(repo, store, clock, shredSession = { throw java.io.IOException("disk") })
        assertTrue(failing.run().ackedShredded.isEmpty())
        assertTrue(exists(id), "files are only deleted after the key")
        assertEquals(SessionStatus.DONE, status(id))
        assertEquals(listOf(id), retention().run().ackedShredded)
    }

    @Test fun `the retention after ack is capped at 7 days`() {
        RetentionConfig(afterAckMs = 7 * DAY_MS)
        assertFailsWith<IllegalArgumentException> { RetentionConfig(afterAckMs = 7 * DAY_MS + 1) }
    }

    @Test fun `a copy of the package left behind on flash is unreadable once the data key is gone`() = runBlocking {
        val wrap = object : WrappingKey {
            private val aead: Aead by lazy {
                AeadConfig.register()
                KeysetHandle.generateNew(PredefinedAeadParameters.AES256_GCM, RegistryConfiguration.get())
                    .getPrimitive(RegistryConfiguration.get(), Aead::class.java)
            }
            override fun aead(create: Boolean) = aead
            override fun delete() = Unit
        }
        val keys = TinkKeyProvider(File(tmp.root, "keys"), wrap)
        val sealed = SessionFileStore(File(tmp.root, "enc"), StreamingFileCipher(keys))
        sealed.create(sampleOpen())
        db.sessions().insert(DbTestSupport.session(shift.id, id = SID, status = SessionStatus.DONE).copy(ackedUtcMs = clock(), receiptJws = RECEIPT))
        // What overwriting can't remove on flash: an old copy of the ciphertext.
        val remnant = File(tmp.root, "remnant").also { sealed.dir(SessionId(SID)).root.copyRecursively(it) }

        val r = Retention(repo, sealed, clock, shredSession = { keys.deleteKey(KeyScope.session(it.value)) }).run()
        assertEquals(listOf(SID), r.ackedShredded)
        assertFalse(sealed.dir(SessionId(SID)).root.exists())

        remnant.copyRecursively(sealed.dir(SessionId(SID)).root)
        val fresh = SessionFileStore(File(tmp.root, "enc"), StreamingFileCipher(TinkKeyProvider(File(tmp.root, "keys"), wrap)))
        assertFailsWith<java.io.IOException> { fresh.readOpen(SessionId(SID)) }
        Unit
    }

    @Test fun `secure_delete is on and the WAL is checkpointed`() = runBlocking {
        val sql = db.openHelper.writableDatabase
        assertEquals(1, sql.query("PRAGMA secure_delete").use { it.moveToFirst(); it.getInt(0) })
        session(SessionStatus.DONE, ackedAgoMs = 0)
        retention().run()
        val wal = File(sql.path + "-wal")
        assertTrue(!wal.exists() || wal.length() == 0L, "WAL truncated, was ${wal.length()} bytes")
    }

    @Test fun `shift logs (the location trail) go 12 h after the shift ended, never while it runs`() = runBlocking {
        fun log(id: String) = File(store.shiftsDir, "$id.jsonl").apply { parentFile.mkdirs(); writeText("{}\n") }
        val ended = DbTestSupport.shift().copy(status = ShiftStatus.ACTIVE)
        val recent = DbTestSupport.shift().copy(status = ShiftStatus.ACTIVE)
        db.shifts().upsert(ended)
        db.shifts().upsert(recent)
        val endedLog = log(ended.id)
        val recentLog = log(recent.id)
        val activeLog = log(shift.id)
        val orphanOld = log(DbTestSupport.ulid()).also { it.setLastModified(clock() - 13 * HOUR_MS) }
        val liveNoRow = log(DbTestSupport.ulid()).also { it.setLastModified(clock() - 13 * HOUR_MS) }
        assertTrue(repo.endShift(ended.id, ShiftStatus.INTERRUPTED))
        clock.advance(11 * HOUR_MS)
        assertTrue(repo.endShift(recent.id))
        clock.advance(2 * HOUR_MS)

        val r = retention(live = liveNoRow.nameWithoutExtension).run()
        assertEquals(setOf(ended.id, orphanOld.nameWithoutExtension), r.shiftLogsDeleted.toSet())
        assertFalse(endedLog.exists())
        assertFalse(orphanOld.exists())
        assertTrue(recentLog.exists(), "ended 2 h ago")
        assertTrue(activeLog.exists(), "the shift is ACTIVE")
        assertTrue(liveNoRow.exists(), "the live shift")
        assertTrue("shift-${ended.id}" in shredded)
        assertEquals(setOf(ShiftId(recent.id), ShiftId(shift.id), ShiftId(liveNoRow.nameWithoutExtension)), store.shiftLogs().keys)
    }
}
