package fieldvoice.storage.db

import androidx.test.ext.junit.runners.AndroidJUnit4
import fieldvoice.core.model.review.Severity
import fieldvoice.core.model.session.SessionStatus
import fieldvoice.core.security.FieldCipher
import fieldvoice.core.security.KeyLockedException
import fieldvoice.core.security.PlaintextFieldCipher
import fieldvoice.core.security.SealedFieldException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Red team: in hardened mode the report text, the outbox, the draft transcript and trail fixes are
 * sealed to K_read in the database, so the SQLCipher key alone (a phone seized while locked) doesn't
 * reveal them; capture and fetch keep writing while locked; baseline mode stores them as before.
 */
@RunWith(AndroidJUnit4::class)
class SealedContentTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var db: FieldVoiceDatabase
    private val clock = TestWallClock()
    private val keys = TestFieldKeys()
    private val shift = DbTestSupport.shift()

    @Before fun setUp() = runBlocking {
        db = DbTestSupport.open(tmp.newFile("fv.db").also { it.delete() })
        db.shifts().upsert(shift)
    }

    @After fun tearDown() = db.close()

    /** One process's repository; a second call is a restart (a new field key, nothing opened yet). */
    private fun repo(fields: FieldCipher = keys.cipher()) = SessionRepository(db, clock, fields, lockedRetryMs = 50)

    private suspend fun uploaded(repo: SessionRepository): SessionEntity {
        val s = DbTestSupport.session(shift.id, createdUtcMs = clock())
        assertTrue(repo.createRecording(s))
        for ((from, to) in listOf(
            SessionStatus.RECORDING to SessionStatus.CLOSING, SessionStatus.CLOSING to SessionStatus.SEALED,
            SessionStatus.SEALED to SessionStatus.UPLOADING, SessionStatus.UPLOADING to SessionStatus.UPLOADED,
        )) {
            assertTrue(repo.transition(s.id, setOf(from), to))
        }
        return s
    }

    private fun report(sid: String) = ReportEntity(
        reportId = "rpt_$sid", sessionId = sid, version = 1, reportType = "generic.hazard@1.0.0",
        status = ReportStatus.NEEDS_REVIEW, severity = Severity.HIGH, urgent = true, reviewPolicy = "explicit",
        payloadJson = PAYLOAD, fetchedUtcMs = clock(),
    )

    private fun fix(t: Long) = TrailPointEntity(
        shiftId = shift.id, tMonoNs = t, bootCount = 3, utcMs = clock(), lat = 41.881_234, lon = -87.623_456, accM = 4.5f,
        altM = 181.0, vAccM = null, speedMps = 1.2f, bearingDeg = 90f, bearingAccDeg = null, provider = "fused",
        approximate = false, mock = false, cumDistM = 812.5, tier = 0,
    )

    /** Every content value as the database stores it (what the SQLCipher key alone reveals). */
    private fun raw(): String = buildString {
        db.openHelper.readableDatabase.query(
            """SELECT payloadJson FROM report UNION ALL SELECT payloadJson || COALESCE(conflictJson, '') FROM revision_outbox
               UNION ALL SELECT text || wordsJson FROM draft_transcript
               UNION ALL SELECT lat || ',' || lon || ',' || cumDistM || ',' || COALESCE(accM, '') || COALESCE(sealed, '') FROM trail_point""",
        ).use { c -> while (c.moveToNext()) append(c.getString(0)).append('\n') }
    }

    private fun assertNoPlaintext() {
        val r = raw()
        // Each has a space, quote or dot: sealed values are base64url, where a bare "gas" turns up by chance.
        for (secret in listOf("12 Elm St", "gas smell", "\"gas\"", "north gate", "41.88", "87.62", "812.5")) assertFalse(secret in r, "'$secret' stored in the clear:\n$r")
    }

    @Test fun `everything stored while locked is sealed, and the same process reads it back`(): Unit = runBlocking {
        keys.locked = true
        val repo = repo()
        val s = uploaded(repo)
        repo.storeResult(s.id, listOf(report(s.id)), urgentServer = false)
        assertEquals(1, repo.observeVoiceQueue().first().size, "the hands-free review reads what this process fetched")
        assertTrue(repo.submitRevision(RevisionOutboxEntity(REV, "rpt_${s.id}", 1, "words", EDIT, clock()), ReportStatus.CONFIRMED))
        repo.saveDraft(DraftTranscriptEntity(s.id, "sherpa", "m1", "gas smell by the north gate", "[{\"w\":\"gas\"}]", clock()))
        repo.addTrailPoint(fix(10))
        assertNoPlaintext()

        assertEquals(PAYLOAD, repo.report("rpt_${s.id}")!!.payloadJson)
        assertEquals(EDIT, repo.pendingRevisions().single().payloadJson)
        assertEquals("gas smell by the north gate", repo.draft(s.id)!!.text)
        assertEquals(fix(10).copy(rowId = 1), repo.trailSlice(3, 0, 100).single())
    }

    @Test fun `after a restart, a locked device opens nothing until it is unlocked`(): Unit = runBlocking {
        val first = repo()
        val s = uploaded(first)
        first.storeResult(s.id, listOf(report(s.id)), urgentServer = false)
        first.submitEdit(RevisionOutboxEntity(REV, "rpt_${s.id}", 1, "words", EDIT, clock()))
        first.saveDraft(DraftTranscriptEntity(s.id, "sherpa", "m1", "gas smell", "[]", clock()))
        first.addTrailPoint(fix(10))

        keys.locked = true
        val repo = repo()
        assertFailsWith<KeyLockedException> { repo.report("rpt_${s.id}") }
        assertFailsWith<KeyLockedException> { repo.pendingRevisions() }
        assertFailsWith<KeyLockedException> { repo.draft(s.id) }
        assertFailsWith<KeyLockedException> { repo.trailSlice(3, 0, 100) }
        // ...but the plain facts the capture service needs still read: is there a draft, is it urgent
        assertTrue(repo.hasDraft(s.id))
        assertEquals(report(s.id).urgent, repo.reportUrgent("rpt_${s.id}"))
        assertEquals(null, repo.reportUrgent("rpt_none"))
        // flows leave the locked rows out instead of failing...
        assertEquals(emptyList(), repo.observeVoiceQueue().first())
        repo.observeQueueWithReports().first().let {
            assertEquals(listOf(s.id), it.sessions.map { r -> r.id }, "the plain Session rows still show")
            assertTrue(it.reports.isEmpty() && it.revisions.isEmpty() && it.drafts.isEmpty())
        }
        // once unlocked, a flow that started locked shows the rows without the table changing
        val seen = mutableListOf<Int>()
        withTimeout(5_000) {
            repo.observeVoiceQueue().first { rows -> seen += rows.size; if (seen.size == 1) keys.locked = false; rows.isNotEmpty() }
        }
        assertEquals(0, seen.first())

        // the write paths need no unlock: a server ack and a newer fetched version store while locked
        keys.locked = true
        val locked = repo()
        assertTrue(locked.revisionAcked(REV, 2, report(s.id).copy(version = 2, payloadJson = "{\"v\":2}")))
        assertNoPlaintext()
        keys.locked = false
        assertEquals("{\"v\":2}", repo.report("rpt_${s.id}")!!.payloadJson)
        assertEquals("gas smell", repo.draft(s.id)!!.text)
        assertEquals(41.881_234, repo.trailSlice(3, 0, 100).single().lat)
    }

    @Test fun `a sealed value moved to another row or changed doesn't open`(): Unit = runBlocking {
        val repo = repo()
        val a = uploaded(repo)
        val b = uploaded(repo)
        repo.storeResult(a.id, listOf(report(a.id)), urgentServer = false)
        repo.storeResult(b.id, listOf(report(b.id).copy(payloadJson = "{\"other\":1}")), urgentServer = false)
        val w = db.openHelper.writableDatabase
        w.execSQL("UPDATE report SET payloadJson = (SELECT payloadJson FROM report WHERE reportId = ?) WHERE reportId = ?", arrayOf("rpt_${a.id}", "rpt_${b.id}"))
        assertFailsWith<SealedFieldException> { repo.report("rpt_${b.id}") }
        w.execSQL("UPDATE report SET payloadJson = substr(payloadJson, 1, length(payloadJson) - 2) || 'AA' WHERE reportId = ?", arrayOf("rpt_${a.id}"))
        assertFailsWith<SealedFieldException> { repo.report("rpt_${a.id}") }
        // a flow shows a damaged row as undecodable (empty), never as another row's content
        assertEquals(listOf("", ""), repo.observeVoiceQueue().first().map { it.payloadJson })

        repo.addTrailPoint(fix(10))
        w.execSQL("UPDATE trail_point SET tMonoNs = 11")
        assertFailsWith<SealedFieldException> { repo.trailSlice(3, 0, 100) }
    }

    @Test fun `baseline mode stores and reads the columns as before`(): Unit = runBlocking {
        val repo = repo(PlaintextFieldCipher)
        val s = uploaded(repo)
        repo.storeResult(s.id, listOf(report(s.id)), urgentServer = false)
        repo.saveDraft(DraftTranscriptEntity(s.id, "sherpa", "m1", "gas smell", "[]", clock()))
        repo.addTrailPoint(fix(10))
        assertEquals(0, repo.sealPlaintext())
        assertTrue(PAYLOAD in raw() && "gas smell" in raw())
        assertEquals(PAYLOAD, db.reports().get("rpt_${s.id}")!!.payloadJson)
        db.trail().slice(3, 0, 100).single().let { assertEquals(41.881_234, it.lat); assertNull(it.sealed) }
        assertEquals(fix(10).copy(rowId = 1), repo.trailSlice(3, 0, 100).single())
    }

    @Test fun `rows stored before hardened mode was on are sealed in place, and still read the same`(): Unit = runBlocking {
        keys.hardened = false
        val before = repo()
        val s = uploaded(before)
        before.storeResult(s.id, listOf(report(s.id)), urgentServer = false)
        before.submitEdit(RevisionOutboxEntity(REV, "rpt_${s.id}", 1, "words", EDIT, clock()))
        before.revisionConflict(REV, "{\"title\":\"Gas smell at 12 Elm St (server)\"}")
        before.saveDraft(DraftTranscriptEntity(s.id, "sherpa", "m1", "gas smell", "[]", clock()))
        before.addTrailPoint(fix(10))
        assertTrue("Elm" in raw())

        keys.hardened = true
        keys.locked = true // sealing needs no unlock
        val repo = repo()
        assertEquals(4, repo.sealPlaintext())
        assertNoPlaintext()
        assertEquals(PAYLOAD, repo.report("rpt_${s.id}")!!.payloadJson)
        assertEquals("{\"title\":\"Gas smell at 12 Elm St (server)\"}", repo.revision(REV)!!.conflictJson)
    }

    private companion object {
        const val REV = "01J0000000000000000000REV1"
        const val PAYLOAD = """{"report":{"title":"Gas smell at 12 Elm St","location":{"type":"Point","coordinates":[-87.6234,41.8812]}}}"""
        const val EDIT = """{"ops":[{"op":"set_field","field":"summary","value":"gas smell by the north gate"}]}"""
    }
}
