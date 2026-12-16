package fieldvoice.storage.db

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import fieldvoice.core.model.session.SessionLifecycle
import fieldvoice.core.model.session.SessionStatus
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 08 §3.4 migration harness: every path from version 1 to [FieldVoiceDatabase.VERSION], with a row
 * in every [SessionStatus] seeded at the start version, validated against the exported schema, then
 * checked that the CAS rules still hold on the migrated rows. Version 2 (T4.5) adds
 * `revision_outbox.conflictJson` by auto-migration; each new version adds itself here automatically.
 * The same harness over SQLCipher runs as an instrumented test (`androidTest/.../SqlCipherRoomTest`).
 */
@RunWith(AndroidJUnit4::class)
class MigrationTest {
    private val dbName = "migration-test.db"

    @get:Rule val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        FieldVoiceDatabase::class.java,
        emptyList(),
        FrameworkSQLiteOpenHelperFactory(),
    )

    @Test fun `every exported schema version from 1 to latest is committed`() {
        val dir = File(System.getProperty("user.dir"), "schemas/${FieldVoiceDatabase::class.qualifiedName}")
        val versions = dir.listFiles().orEmpty().map { it.nameWithoutExtension.toInt() }.sorted()
        assertEquals((1..FieldVoiceDatabase.VERSION).toList(), versions, "exported schemas in $dir")
    }

    @Test fun `every path from v1 to latest keeps the queue and the CAS rules`() {
        for (start in 1..FieldVoiceDatabase.VERSION) {
            val name = "from-$start-$dbName"
            helper.createDatabase(name, start).use { seed(it) }
            helper.runMigrationsAndValidate(name, FieldVoiceDatabase.VERSION, true, *FieldVoiceDatabase.MIGRATIONS).close()
            checkRows(InstrumentationRegistry.getInstrumentation().targetContext.getDatabasePath(name))
        }
    }

    private fun checkRows(file: File) = runBlocking {
        val db = DbTestSupport.open(file)
        try {
            val illegal = mutableListOf<String>()
            val repo = SessionRepository(db, TestWallClock()) { illegal += it }
            SessionStatus.entries.forEach { st ->
                val id = idFor(st)
                assertEquals(st, repo.get(id)!!.status, "seeded $st survives")
                // An illegal target is still refused, and the row is untouched.
                val bad = SessionStatus.entries.first { it != st && !SessionLifecycle.isLegal(st, it) }
                assertFalse(repo.transition(id, setOf(st), bad))
                // A wrong expectation loses the compare-and-set.
                val other = SessionStatus.entries.first { it != st && SessionLifecycle.next(it).isNotEmpty() }
                assertFalse(repo.transition(id, setOf(other), SessionLifecycle.next(other).first()))
                // A legal one succeeds exactly once.
                SessionLifecycle.next(st).firstOrNull()?.let { to ->
                    assertTrue(repo.transition(id, setOf(st), to), "$st -> $to")
                    assertFalse(repo.transition(id, setOf(st), to))
                }
            }
            assertEquals(SessionStatus.entries.size, illegal.size)
            assertEquals(2, db.chunks().all(idFor(SessionStatus.UPLOADING)).size)
            // The content columns come through as they were written (trail_point.sealed is new and null).
            assertEquals("{}", db.revisions().get(REVISION)!!.payloadJson)
            assertEquals(PAYLOAD, db.reports().get(REPORT)!!.payloadJson)
            assertEquals("gas leak", db.drafts().get(idFor(SessionStatus.DONE))!!.text)
            db.trail().slice(3, 0, Long.MAX_VALUE).single().let { assertEquals(41.88, it.lat); assertNull(it.sealed) }
        } finally {
            db.close()
        }
    }

    private fun idFor(st: SessionStatus) = "01J0000000000000000000%04d".format(st.ordinal)

    /** Raw SQL at the **start** version's schema: written against v1 columns, so it must not change. */
    private fun seed(db: SupportSQLiteDatabase) {
        val shift = "01J00000000000000000000SH1"
        db.execSQL(
            """INSERT INTO shift (id, toolId, userId, deviceId, startedUtcMs, startedMonoNs, bootCount, tz, status,
                 endedUtcMs, endReason, lastHeartbeatUtcMs, lastHeartbeatMonoNs)
               VALUES (?, 'fieldcrew', 'u', 'd', 1, 1, 3, 'America/Chicago', 'ACTIVE', NULL, NULL, 1, 1)""",
            arrayOf(shift),
        )
        SessionStatus.entries.forEach { st ->
            db.execSQL(
                """INSERT INTO session (id, shiftId, toolId, purpose, parentReportId, slot, trigger, status, statusChangedUtcMs,
                     createdUtcMs, createdMonoNs, bootCount, epochStart, startFrame, endFrame, durationMs, endReason,
                     closingReason, urgentHint, urgentServer, micRoute, sampleRate, codec, dirPath, bytesTotal, chunkCount,
                     manifestSha256, serverAcked, committedUtcMs, reportId, attempts, lastError, nextAttemptUtcMs,
                     leaseOwner, leaseUntilUtcMs, trashedUtcMs, purgeAfterUtcMs)
                   VALUES (?, ?, 'fieldcrew', 'REPORT', NULL, NULL, 'WAKE_WORD', ?, 1, ?, 1, 3, 1, 8000, NULL, NULL,
                     'END_PHRASE', NULL, 1, 0, 'builtin', 16000, 'flac', ?, 0, 0, NULL, 0, NULL, NULL, 0, NULL, NULL,
                     NULL, NULL, NULL, NULL)""",
                arrayOf<Any>(idFor(st), shift, st.name, st.ordinal.toLong(), "sessions/${idFor(st)}"),
            )
        }
        listOf(1, 2).forEach { seq ->
            db.execSQL(
                """INSERT INTO audio_chunk (sessionId, seq, epoch, startFrame, frames, status, partPath, flacPath, bytes,
                     sha256, uploadedUtcMs, attempts) VALUES (?, ?, 1, 0, 480000, 'ENCODED', NULL, 'audio/0001.flac', 10, ?, NULL, 0)""",
                arrayOf<Any>(idFor(SessionStatus.UPLOADING), seq, "0".repeat(64)),
            )
        }
        db.execSQL(
            """INSERT INTO revision_outbox (id, reportId, baseVersion, kind, payloadJson, createdUtcMs, status, attempts,
                 lastError, resultVersion) VALUES ('01J00000000000000000000RV1', 'rpt_1', 1, 'confirm', '{}', 1, 'PENDING', 0, NULL, NULL)""",
        )
        db.execSQL(
            """INSERT INTO report (reportId, sessionId, version, reportType, status, severity, urgent, reviewPolicy,
                 payloadJson, fetchedUtcMs, reviewState, reviewAttempts, reviewDeadlineUtcMs)
               VALUES (?, ?, 1, 'hazard', 'NEEDS_REVIEW', 'HIGH', 1, 'always', ?, 1, 'NONE', 0, NULL)""",
            arrayOf<Any>(REPORT, idFor(SessionStatus.RESULT_READY), PAYLOAD),
        )
        db.execSQL(
            """INSERT INTO draft_transcript (sessionId, engine, modelId, text, wordsJson, createdUtcMs)
               VALUES (?, 'sherpa', 'm1', 'gas leak', '[{"w":"gas"}]', 1)""",
            arrayOf<Any>(idFor(SessionStatus.DONE)),
        )
        db.execSQL(
            """INSERT INTO trail_point (shiftId, tMonoNs, bootCount, utcMs, lat, lon, accM, altM, vAccM, speedMps, bearingDeg,
                 bearingAccDeg, provider, approximate, mock, cumDistM, tier)
               VALUES (?, 5, 3, 1, 41.88, -87.63, 5.0, NULL, NULL, 1.5, NULL, NULL, 'fused', 0, 0, 12.5, 0)""",
            arrayOf<Any>(shift),
        )
    }

    private companion object {
        const val REPORT = "rpt_1"
        const val REVISION = "01J00000000000000000000RV1"
        const val PAYLOAD = """{"report":{"title":"Gas smell at 12 Elm St"}}"""
    }
}
