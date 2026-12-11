package fieldvoice.storage

import androidx.test.ext.junit.runners.AndroidJUnit4
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.ShiftId
import fieldvoice.core.model.session.SessionStatus
import fieldvoice.core.security.PlaintextFileCipher
import fieldvoice.storage.RetentionConfig.Companion.DAY_MS
import fieldvoice.storage.RetentionConfig.Companion.HOUR_MS
import fieldvoice.storage.db.DbTestSupport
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
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** T2.9 `RetentionWorker` rules (08 §3.5, E5): trash 24 h, DONE audio 7 days, shift logs 12 h, tombstones 30 days. */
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

    /** A package on disk and its row in [status], recorded [ageMs] ago. */
    private fun session(status: SessionStatus, ageMs: Long = 0): String = runBlocking {
        val row = DbTestSupport.session(shift.id, status = status, createdUtcMs = clock() - ageMs)
        db.sessions().insert(row)
        File(store.dir(SessionId(row.id)).audio, "0001.flac").apply { parentFile.mkdirs(); writeBytes(ByteArray(8)) }
        row.id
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

    @Test fun `local audio is kept 7 days, and only for DONE Sessions`() = runBlocking {
        val doneOld = session(SessionStatus.DONE, ageMs = 8 * DAY_MS)
        val doneNew = session(SessionStatus.DONE, ageMs = 6 * DAY_MS)
        // The receipt is unsigned (ADR-0002): an uploaded Session keeps its audio until review settles it.
        val uploadedOld = session(SessionStatus.UPLOADED, ageMs = 30 * DAY_MS)
        val sealedOld = session(SessionStatus.SEALED, ageMs = 30 * DAY_MS)

        val r = retention().run()
        assertEquals(listOf(doneOld), r.audioPurged)
        assertFalse(exists(doneOld))
        assertEquals(SessionStatus.PURGED, status(doneOld))
        for (id in listOf(doneNew, uploadedOld, sealedOld)) assertTrue(exists(id), "$id kept")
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
