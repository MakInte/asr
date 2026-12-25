package fieldvoice.storage.db

import android.content.Context
import androidx.room.testing.MigrationTestHelper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import fieldvoice.core.model.session.SessionPurpose
import fieldvoice.core.model.session.SessionStatus
import fieldvoice.core.model.session.Trigger
import fieldvoice.security.KeystoreWrappingKey
import fieldvoice.security.SqlCipherDatabaseKeyProvider
import fieldvoice.security.TinkKeyProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CyclicBarrier
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * T2.3 on a device: Room over SQLCipher with the Keystore-wrapped key (security-impl), the 08 §9.3
 * concurrent CAS/lease race on the real connection pool, reopen with a fresh key provider, and the
 * v1 → latest migration harness through the SQLCipher factory. Uses its own key alias and files.
 */
@RunWith(AndroidJUnit4::class)
class SqlCipherRoomTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val user = "t23_instrumented"
    private lateinit var root: File
    private lateinit var dbFile: File

    @Before fun setUp() {
        root = File(ctx.noBackupFilesDir, "t23-test").apply { deleteRecursively(); mkdirs() }
        dbFile = File(root, FieldVoiceDatabase.NAME)
        KeystoreWrappingKey(ctx, user).delete()
    }

    @After fun tearDown() {
        TinkKeyProvider(File(root, "keys"), KeystoreWrappingKey(ctx, user), user).wipe()
        root.deleteRecursively()
        ctx.deleteDatabase(MIGRATION_DB)
    }

    private fun factory() =
        SqlCipherDatabaseKeyProvider(TinkKeyProvider(File(root, "keys"), KeystoreWrappingKey(ctx, user), user)).supportFactory()

    private fun session(shiftId: String, id: String) = SessionEntity(
        id = id, shiftId = shiftId, toolId = "fieldcrew", purpose = SessionPurpose.REPORT, trigger = Trigger.APP_BUTTON,
        status = SessionStatus.RECORDING, statusChangedUtcMs = 1, createdUtcMs = 1, createdMonoNs = 1, bootCount = 1,
        epochStart = 1, startFrame = 0, urgentHint = false, micRoute = "builtin", dirPath = "sessions/$id",
    )

    @Test fun casAndLeaseRaceOverSqlCipherAndSurviveReopen() = runBlocking {
        val shiftId = "01JF00000000000000000SHIFT"
        val ids = (0 until 20).map { "01JF0000000000000000%06d".format(it) }
        FieldVoiceDatabase.open(ctx, factory(), dbFile).let { db ->
            val repo = SessionRepository(db)
            db.shifts().upsert(
                ShiftEntity(shiftId, "fieldcrew", "u", "d", 1, 1, 1, "America/New_York", ShiftStatus.ACTIVE, null, null, 1, 1),
            )
            ids.forEach { id ->
                repo.createRecording(session(shiftId, id))
                assertTrue(repo.transition(id, setOf(SessionStatus.RECORDING), SessionStatus.CLOSING))
                assertTrue(repo.seal(id, "a".repeat(64)))
                val barrier = CyclicBarrier(4)
                val wins = (0 until 4).map { i ->
                    async(Dispatchers.IO) {
                        barrier.await()
                        val owner = "uploader-$i"
                        repo.acquireLease(id, owner) &&
                            repo.transition(id, setOf(SessionStatus.SEALED), SessionStatus.UPLOADING, leaseOwner = owner)
                    }
                }.awaitAll()
                assertEquals(1, wins.count { it }, id)
            }
            db.close()
        }
        // Fresh key provider objects: the key comes back from the Keystore-wrapped file.
        FieldVoiceDatabase.open(ctx, factory(), dbFile).let { db ->
            ids.forEach { assertEquals(SessionStatus.UPLOADING, db.sessions().get(it)!!.status) }
            db.close()
        }
        // The file is not plain SQLite.
        assertFalse(String(dbFile.readBytes().copyOf(16), Charsets.US_ASCII).startsWith("SQLite format 3"))
    }

    /** T5.5 (10 §4.10 step 4) on SQLCipher: `secure_delete` is on at open, and the WAL checkpoint truncates. */
    @Test fun secureDeleteAndWalCheckpointOverSqlCipher() = runBlocking {
        val db = FieldVoiceDatabase.open(ctx, factory(), dbFile)
        try {
            val sql = db.openHelper.writableDatabase
            assertEquals(1, sql.query("PRAGMA secure_delete").use { it.moveToFirst(); it.getInt(0) })
            val repo = SessionRepository(db)
            db.drafts().upsert(DraftTranscriptEntity("01JF0000000000000000000000", "e", "m", "words", "[]", 1))
            assertEquals(1, repo.deleteDraft("01JF0000000000000000000000"))
            assertTrue(repo.checkpoint())
            val wal = File(dbFile.path + "-wal")
            assertTrue(!wal.exists() || wal.length() == 0L, "WAL ${wal.length()} bytes")
        } finally {
            db.close()
        }
    }

    @Test fun migrationHarnessOverSqlCipher() {
        val helper = MigrationTestHelper(
            InstrumentationRegistry.getInstrumentation(), FieldVoiceDatabase::class.java, emptyList(), factory(),
        )
        helper.createDatabase(MIGRATION_DB, 1).use { db ->
            db.execSQL(
                """INSERT INTO shift (id, toolId, userId, deviceId, startedUtcMs, startedMonoNs, bootCount, tz, status,
                     lastHeartbeatUtcMs, lastHeartbeatMonoNs) VALUES ('s', 't', 'u', 'd', 1, 1, 1, 'UTC', 'ACTIVE', 1, 1)""",
            )
            SessionStatus.entries.forEach { st ->
                db.execSQL(
                    """INSERT INTO session (id, shiftId, toolId, purpose, trigger, status, statusChangedUtcMs, createdUtcMs,
                         createdMonoNs, bootCount, epochStart, startFrame, urgentHint, urgentServer, micRoute, sampleRate, codec,
                         dirPath, bytesTotal, chunkCount, serverAcked, attempts)
                       VALUES (?, 's', 't', 'REPORT', 'APP_BUTTON', ?, 1, 1, 1, 1, 1, 0, 0, 0, 'builtin', 16000, 'flac', 'x', 0, 0, 0, 0)""",
                    arrayOf<Any>(st.name, st.name),
                )
            }
        }
        helper.runMigrationsAndValidate(MIGRATION_DB, FieldVoiceDatabase.VERSION, true, *FieldVoiceDatabase.MIGRATIONS).use { db ->
            db.query("SELECT COUNT(*) FROM session").use { c ->
                c.moveToFirst()
                assertEquals(SessionStatus.entries.size, c.getInt(0))
            }
        }
    }

    private companion object {
        const val MIGRATION_DB = "t23-migration.db"
    }
}
