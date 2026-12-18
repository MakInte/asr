package fieldvoice.storage.db

import androidx.test.ext.junit.runners.AndroidJUnit4
import fieldvoice.core.model.review.Severity
import fieldvoice.core.model.session.EndReason
import fieldvoice.core.model.session.SessionStatus.CLOSING
import fieldvoice.core.model.session.SessionStatus.DONE
import fieldvoice.core.model.session.SessionStatus.PURGED
import fieldvoice.core.model.session.SessionStatus.RECORDING
import fieldvoice.core.model.session.SessionStatus.RESULT_READY
import fieldvoice.core.model.session.SessionStatus.SEALED
import fieldvoice.core.model.session.SessionStatus.TRASHED
import fieldvoice.core.model.session.SessionStatus.UPLOADED
import fieldvoice.core.model.session.SessionStatus.UPLOADING
import fieldvoice.core.security.FieldCipher
import fieldvoice.core.security.PlaintextFieldCipher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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

@RunWith(AndroidJUnit4::class)
open class SessionRepositoryTest {
    /** Baseline mode here; [HardenedSessionRepositoryTest] runs every test again with the columns sealed. */
    protected open fun fields(): FieldCipher = PlaintextFieldCipher

    @get:Rule val tmp = TemporaryFolder()

    private lateinit var db: FieldVoiceDatabase
    private lateinit var repo: SessionRepository
    private val clock = TestWallClock()
    private val illegal = mutableListOf<String>()
    private val shift = DbTestSupport.shift()

    @Before fun setUp() = runBlocking {
        db = DbTestSupport.open(tmp.newFile("fv.db").also { it.delete() })
        repo = SessionRepository(db, clock, fields()) { illegal += it }
        db.shifts().upsert(shift)
    }

    @After fun tearDown() = db.close()

    private suspend fun recording(urgent: Boolean = false, created: Long = clock()) =
        DbTestSupport.session(shift.id, urgent = urgent, createdUtcMs = created).also { assertTrue(repo.createRecording(it)) }

    private suspend fun sealed(): SessionEntity {
        val s = recording()
        assertTrue(repo.transition(s.id, setOf(RECORDING), CLOSING))
        assertTrue(repo.seal(s.id, "a".repeat(64)))
        return s
    }

    @Test fun `a late urgent hint un-acknowledges the open once, and an in-flight plain ack can't hide it`(): Unit = runBlocking {
        val s = recording()
        assertTrue(repo.markServerAcked(s.id, urgentSent = false))
        assertTrue(repo.markUrgent(s.id))
        repo.get(s.id)!!.let { assertTrue(it.urgentHint); assertFalse(it.serverAcked, "the server must hear the hint") }
        // a PUT sent before the hint finishes now: it must not count as telling the server
        assertFalse(repo.markServerAcked(s.id, urgentSent = false))
        assertFalse(repo.get(s.id)!!.serverAcked)
        assertTrue(repo.markServerAcked(s.id, urgentSent = true))
        // marking again changes nothing: still acknowledged
        assertTrue(repo.markUrgent(s.id))
        assertTrue(repo.get(s.id)!!.serverAcked)
        // urgent from the start: acknowledged by its first open
        val u = recording(urgent = true)
        assertTrue(repo.markServerAcked(u.id, urgentSent = true))
        assertTrue(repo.markUrgent(u.id))
        assertTrue(repo.get(u.id)!!.serverAcked)
    }

    @Test fun `queue counts cover what has not reached the server, and nothing else`(): Unit = runBlocking {
        assertEquals(QueueCounts(0, 0, 0, 0, null), repo.queueCounts())
        val first = recording(created = clock() - 60_000)
        recording()
        val done = recording()
        assertTrue(repo.transition(done.id, setOf(RECORDING), TRASHED, SessionPatch()))
        for ((seq, st) in listOf(ChunkStatus.ENCODED, ChunkStatus.PART_CLOSED, ChunkStatus.UPLOADED).withIndex()) {
            db.chunks().upsert(AudioChunkEntity(first.id, seq + 1, 1, seq * 16_000L, 16_000, st))
        }
        val counts = repo.queueCounts()
        assertEquals(QueueCounts(2, 2, 0, 0, first.createdUtcMs), counts)
    }

    @Test fun `create is idempotent and must start RECORDING`(): Unit = runBlocking {
        val s = recording()
        assertFalse(repo.createRecording(s.copy(micRoute = "bt_sco")))
        assertEquals("builtin", repo.get(s.id)!!.micRoute)
        assertFailsWith<IllegalArgumentException> { repo.createRecording(DbTestSupport.session(shift.id, status = SEALED)) }
    }

    @Test fun `transition is a compare-and-set with the patch in the same statement`() = runBlocking {
        val s = recording()
        clock.advance(5_000)
        val patch = SessionPatch(endFrame = 96_000, durationMs = 5_500, endReason = EndReason.BUTTON)
        assertTrue(repo.transition(s.id, setOf(RECORDING), CLOSING, patch))
        // Second caller with the same expectation loses: the row is no longer RECORDING.
        assertFalse(repo.transition(s.id, setOf(RECORDING), CLOSING, SessionPatch(endFrame = 1)))
        val row = repo.get(s.id)!!
        assertEquals(CLOSING, row.status)
        assertEquals(clock(), row.statusChangedUtcMs)
        assertEquals(96_000, row.endFrame)
        assertEquals(EndReason.BUTTON, row.endReason)
        // Null patch fields leave values alone.
        assertTrue(repo.seal(s.id, "b".repeat(64)))
        assertEquals(96_000, repo.get(s.id)!!.endFrame)
        assertTrue(illegal.isEmpty())
    }

    @Test fun `illegal transitions are refused without touching the row and reported`() = runBlocking {
        val s = recording()
        assertFalse(repo.transition(s.id, setOf(RECORDING), SEALED))
        assertFalse(repo.transition(s.id, setOf(RECORDING, CLOSING), UPLOADED))
        assertFalse(repo.transition(s.id, emptySet(), CLOSING))
        assertEquals(3, illegal.size)
        assertEquals(RECORDING, repo.get(s.id)!!.status)
    }

    @Test fun `unknown session never transitions`() = runBlocking {
        assertFalse(repo.transition(DbTestSupport.ulid(), setOf(RECORDING), CLOSING))
    }

    @Test fun `seal is idempotent for the same digest`() = runBlocking {
        val s = sealed()
        assertTrue(repo.seal(s.id, "a".repeat(64)))
        assertFalse(repo.seal(s.id, "c".repeat(64)))
        assertEquals(SEALED, repo.get(s.id)!!.status)
    }

    @Test fun `trash stamps the purge time, restore clears it, purge clears it`() = runBlocking {
        val s = sealed()
        assertTrue(repo.transition(s.id, setOf(SEALED), TRASHED))
        var row = repo.get(s.id)!!
        assertEquals(clock(), row.trashedUtcMs)
        assertEquals(clock() + SessionRepository.TRASH_RETENTION_MS, row.purgeAfterUtcMs)
        assertTrue(db.sessions().purgeDue(clock() + SessionRepository.TRASH_RETENTION_MS + 1).any { it.id == s.id })

        assertTrue(repo.transition(s.id, setOf(TRASHED), SEALED))
        row = repo.get(s.id)!!
        assertNull(row.trashedUtcMs)
        assertNull(row.purgeAfterUtcMs)

        assertTrue(repo.transition(s.id, setOf(SEALED), TRASHED))
        assertTrue(repo.transition(s.id, setOf(TRASHED), PURGED))
        assertNull(repo.get(s.id)!!.purgeAfterUtcMs)
        assertFalse(repo.transition(s.id, setOf(PURGED), SEALED))
    }

    @Test fun `lease is exclusive, re-entrant, expires, and renews only while held`() = runBlocking {
        val s = sealed()
        assertTrue(repo.acquireLease(s.id, "service", ttlMs = 60_000))
        assertFalse(repo.acquireLease(s.id, "worker", ttlMs = 60_000))
        assertTrue(repo.acquireLease(s.id, "service", ttlMs = 60_000))           // re-entrant
        assertFalse(repo.releaseLease(s.id, "worker"))                            // not the owner
        assertTrue(repo.uploadable().none { it.id == s.id })

        clock.advance(60_000)
        assertFalse(repo.acquireLease(s.id, "worker"))                            // still held at the boundary
        clock.advance(1)
        assertTrue(repo.uploadable().any { it.id == s.id })
        assertTrue(repo.acquireLease(s.id, "worker"))                             // expired → taken over
        assertFalse(repo.renewLease(s.id, "service"))                             // the old owner can't extend it
        assertTrue(repo.renewLease(s.id, "worker"))
        assertTrue(repo.releaseLease(s.id, "worker"))
        assertNull(repo.get(s.id)!!.leaseOwner)
        assertTrue(repo.acquireLease(s.id, "service"))
    }

    @Test fun `a transition under lease needs the unexpired lease`() = runBlocking {
        val s = sealed()
        assertFalse(repo.transition(s.id, setOf(SEALED), UPLOADING, leaseOwner = "service"))   // no lease yet
        assertTrue(repo.acquireLease(s.id, "service", ttlMs = 10_000))
        assertFalse(repo.transition(s.id, setOf(SEALED), UPLOADING, leaseOwner = "worker"))
        assertTrue(repo.transition(s.id, setOf(SEALED), UPLOADING, leaseOwner = "service"))
        clock.advance(10_001)
        assertTrue(repo.acquireLease(s.id, "worker"))
        // The stale uploader finishes late: it must not move the row.
        assertFalse(repo.transition(s.id, setOf(UPLOADING), UPLOADED, leaseOwner = "service"))
        assertTrue(repo.transition(s.id, setOf(UPLOADING), UPLOADED, SessionPatch(committedUtcMs = clock()), leaseOwner = "worker"))
        assertEquals(UPLOADED, repo.get(s.id)!!.status)
        assertFalse(repo.acquireLease(s.id, "worker"))                            // UPLOADED is not leasable
    }

    @Test fun `uploadable lists urgent first, then oldest, and includes RECORDING`() = runBlocking {
        val old = recording(created = 1_000)
        val urgent = recording(urgent = true, created = 3_000)
        val sealedRow = sealed()
        val closing = recording(created = 500).also { repo.transition(it.id, setOf(RECORDING), CLOSING) }
        val ids = repo.uploadable().map { it.id }
        assertEquals(listOf(urgent.id, old.id, sealedRow.id), ids)
        assertFalse(closing.id in ids)
    }

    @Test fun `recordChunk upserts and refreshes the totals`(): Unit = runBlocking {
        val s = recording()
        fun chunk(seq: Int, bytes: Long) = RecordedChunk(seq, 1, seq * 480_000L, 480_000, "audio/%04d.flac".format(seq), bytes, "%064d".format(seq))
        repo.recordChunk(s.id, chunk(1, 100))
        repo.recordChunk(s.id, chunk(2, 200))
        repo.recordChunk(s.id, chunk(2, 200))                                       // retried after a crash
        var row = repo.get(s.id)!!
        assertEquals(2, row.chunkCount)
        assertEquals(300, row.bytesTotal)
        assertEquals(1, db.chunks().markUploaded(s.id, 1, clock()))
        repo.recordChunk(s.id, chunk(1, 100))                                       // stays UPLOADED
        assertEquals(ChunkStatus.UPLOADED, db.chunks().get(s.id, 1)!!.status)
        assertEquals(listOf(2), db.chunks().pendingUpload(s.id).map { it.seq })
        row = repo.get(s.id)!!
        assertEquals(2, row.chunkCount)
        assertFailsWith<IllegalStateException> { repo.recordChunk(s.id, chunk(1, 100).copy(sha256 = "f".repeat(64))) }
    }

    @Test fun `chunks are deleted with their session`() = runBlocking {
        val s = recording()
        repo.recordChunk(s.id, RecordedChunk(1, 1, 0, 480_000, "audio/0001.flac", 10, "0".repeat(64)))
        db.openHelper.writableDatabase.execSQL("DELETE FROM session WHERE id = ?", arrayOf(s.id))
        assertTrue(db.chunks().all(s.id).isEmpty())
    }

    @Test fun `a session needs its shift`() = runBlocking {
        assertFailsWith<android.database.sqlite.SQLiteConstraintException> {
            repo.createRecording(DbTestSupport.session(shiftId = DbTestSupport.ulid()))
        }
        Unit
    }

    @Test fun `storeReport keeps the newest version and the local review state`() = runBlocking {
        val s = recording()
        fun report(v: Int) = ReportEntity(
            reportId = "rpt_1", sessionId = s.id, version = v, reportType = "generic.hazard@1.0.0",
            status = ReportStatus.NEEDS_REVIEW, severity = Severity.HIGH, urgent = true, reviewPolicy = "explicit",
            payloadJson = "{\"v\":$v}", fetchedUtcMs = clock(),
        )
        assertTrue(repo.storeReport(report(2)))
        db.reports().setReview("rpt_1", VoiceReviewState.ANNOUNCED)
        assertFalse(repo.storeReport(report(1)))
        assertFalse(repo.storeReport(report(2)), "the same version again is not an update")
        assertTrue(repo.storeReport(report(3)))
        val r = db.reports().get("rpt_1")!!
        assertEquals(3, r.version)
        assertEquals(VoiceReviewState.ANNOUNCED, r.reviewState)
        assertEquals(1, r.reviewAttempts)
    }

    @Test fun `queue hides purged rows, newest first`() = runBlocking {
        val a = recording(created = 1_000)
        val b = sealed()
        assertTrue(repo.transition(b.id, setOf(SEALED), TRASHED))
        assertTrue(repo.transition(b.id, setOf(TRASHED), PURGED))
        val c = recording(created = 9_000)
        assertEquals(listOf(c.id, a.id), repo.observeQueue().first().map { it.id })
    }

    private suspend fun uploaded(): SessionEntity {
        val s = sealed()
        assertTrue(repo.transition(s.id, setOf(SEALED), UPLOADING))
        assertTrue(repo.transition(s.id, setOf(UPLOADING), UPLOADED))
        return s
    }

    private fun fetched(sid: String, v: Int = 1, id: String = "rpt_$sid") = ReportEntity(
        reportId = id, sessionId = sid, version = v, reportType = "generic.hazard@1.0.0",
        status = ReportStatus.NEEDS_REVIEW, severity = Severity.HIGH, urgent = true, reviewPolicy = "explicit",
        payloadJson = "{}", fetchedUtcMs = clock(),
    )

    @Test fun `the voice queue (T4_4) holds reports needing review until deferred to the screen or resolved`() = runBlocking {
        val a = uploaded(); val b = uploaded(); val c = uploaded()
        listOf(a, b, c).forEach { repo.storeResult(it.id, listOf(fetched(it.id)), urgentServer = false) }
        suspend fun queue() = repo.observeVoiceQueue().first().map { it.sessionId }.toSet()
        assertEquals(setOf(a.id, b.id, c.id), queue())

        assertTrue(repo.voiceAnnounced("rpt_${a.id}"))
        assertEquals(setOf(a.id, b.id, c.id), queue(), "announced: still voiced again after a crash")
        assertTrue(repo.voiceDeferred("rpt_${a.id}", voiceAgain = true))
        assertEquals(1, repo.report("rpt_${a.id}")!!.reviewAttempts, "a deferral is not another voicing")
        assertTrue(repo.voiceDeferred("rpt_${b.id}", voiceAgain = false))
        assertEquals(setOf(a.id, c.id), queue())

        val rev = RevisionOutboxEntity("01J0000000000000000000REV1", "rpt_${c.id}", 1, "confirm", "{\"action\":\"confirm\",\"channel\":\"voice\"}", clock())
        assertTrue(repo.submitRevision(rev, ReportStatus.CONFIRMED))
        assertFalse(repo.submitRevision(rev, ReportStatus.DISCARDED), "the same Idempotency-Key once")
        repo.report("rpt_${c.id}")!!.let {
            assertEquals(ReportStatus.CONFIRMED, it.status)
            assertEquals(VoiceReviewState.DONE, it.reviewState)
        }
        assertEquals(listOf(rev), repo.pendingRevisions())
        assertEquals(setOf(a.id), queue())
    }

    private suspend fun reviewed(kind: String = "confirm", status: ReportStatus = ReportStatus.CONFIRMED, id: String = "01J0000000000000000000REV1"): Pair<SessionEntity, RevisionOutboxEntity> {
        val s = uploaded()
        repo.storeResult(s.id, listOf(fetched(s.id)), urgentServer = false)
        val rev = RevisionOutboxEntity(id, "rpt_${s.id}", 1, kind, "{}", clock())
        assertTrue(repo.submitRevision(rev, status))
        return s to rev
    }

    @Test fun `an ack (T4_5) stores the server's copy and finishes the Session once nothing is unsent`() = runBlocking {
        val (s, rev) = reviewed()
        val later = RevisionOutboxEntity("01J0000000000000000000REV2", rev.reportId, 1, "pin", "{}", clock() + 1)
        assertTrue(repo.submitRevision(later, ReportStatus.CONFIRMED))

        assertTrue(repo.revisionSending(rev.id))
        assertEquals(OutboxStatus.SENDING, repo.revision(rev.id)!!.status)
        assertTrue(repo.revisionAcked(rev.id, 2, fetched(s.id, v = 2).copy(status = ReportStatus.NEEDS_REVIEW, payloadJson = "{\"v\":2}")))
        repo.report(rev.reportId)!!.let {
            assertEquals(2, it.version)
            assertEquals("{\"v\":2}", it.payloadJson)
            assertEquals(ReportStatus.CONFIRMED, it.status, "another revision is unsent: the phone's outcome stays")
            assertEquals(VoiceReviewState.DONE, it.reviewState)
        }
        assertEquals(RESULT_READY, repo.get(s.id)!!.status)

        assertTrue(repo.revisionAcked(later.id, 3, fetched(s.id, v = 3).copy(status = ReportStatus.CONFIRMED)))
        assertEquals(DONE, repo.get(s.id)!!.status)
        assertEquals(listOf(2, 3), repo.revisionsFor(rev.reportId).map { it.resultVersion })
        assertTrue(repo.pendingRevisions().isEmpty())
        assertTrue(illegal.isEmpty(), "$illegal")
    }

    @Test fun `a fetch doesn't overwrite a report whose revisions are unsent`() = runBlocking {
        val (s, rev) = reviewed()
        repo.storeResult(s.id, listOf(fetched(s.id, v = 2)), urgentServer = false)
        repo.report(rev.reportId)!!.let {
            assertEquals(1, it.version)
            assertEquals(ReportStatus.CONFIRMED, it.status)
        }
        assertTrue(repo.revisionSending(rev.id))
        assertTrue(repo.revisionRetryLater(rev.id, "network"))
        assertEquals(OutboxStatus.PENDING, repo.revision(rev.id)!!.status)
        assertEquals(1, repo.revision(rev.id)!!.attempts)
        assertTrue(repo.revisionFailed(rev.id, "http 404"))
        assertTrue(repo.storeReport(fetched(s.id, v = 2)), "nothing unsent any more")
    }

    @Test fun `a rebase moves the unsent revisions on to the server's version and keeps the outcome`() = runBlocking {
        val (s, rev) = reviewed(kind = "discard", status = ReportStatus.DISCARDED)
        assertEquals(1, repo.revisionRebased(rev.reportId, 1, fetched(s.id, v = 4)))
        assertEquals(4, repo.revision(rev.id)!!.baseVersion)
        repo.report(rev.reportId)!!.let {
            assertEquals(4, it.version)
            assertEquals(ReportStatus.DISCARDED, it.status)
        }
    }

    @Test fun `a conflict waits for the user, who keeps theirs or takes the server's`() = runBlocking {
        val (s, rev) = reviewed()
        assertTrue(repo.revisionConflict(rev.id, "{\"theirs\":5}"))
        assertEquals(listOf(rev.id), repo.observeRevisionConflicts().first().map { it.id })
        repo.revision(rev.id)!!.let {
            assertEquals(OutboxStatus.CONFLICT, it.status)
            assertEquals("{\"theirs\":5}", it.conflictJson)
        }
        repo.report(rev.reportId)!!.let {
            assertEquals(ReportStatus.NEEDS_REVIEW, it.status)
            assertEquals(VoiceReviewState.DEFERRED, it.reviewState, "on the screen, never read out again")
        }
        assertTrue(repo.observeVoiceQueue().first().isEmpty())
        assertTrue(repo.pendingRevisions().isEmpty(), "a conflict isn't sent")

        assertTrue(repo.keepMine(rev.id, fetched(s.id, v = 5), ReportStatus.CONFIRMED))
        repo.revision(rev.id)!!.let {
            assertEquals(OutboxStatus.PENDING, it.status)
            assertEquals(5, it.baseVersion)
            assertNull(it.conflictJson)
        }
        assertEquals(ReportStatus.CONFIRMED, repo.report(rev.reportId)!!.status)
        assertFalse(repo.keepMine(rev.id, fetched(s.id, v = 5), ReportStatus.CONFIRMED), "only a conflict")

        val later = RevisionOutboxEntity("01J0000000000000000000REV3", rev.reportId, 5, "pin", "{}", clock() + 1)
        assertTrue(repo.submitRevision(later, ReportStatus.CONFIRMED))
        assertTrue(repo.revisionConflict(rev.id, "{}"))
        assertTrue(repo.takeTheirs(rev.id, fetched(s.id, v = 6).copy(status = ReportStatus.CONFIRMED)))
        assertEquals(listOf(OutboxStatus.FAILED, OutboxStatus.FAILED), repo.revisionsFor(rev.reportId).map { it.status })
        repo.report(rev.reportId)!!.let {
            assertEquals(6, it.version)
            assertEquals(ReportStatus.CONFIRMED, it.status)
            assertEquals(VoiceReviewState.DONE, it.reviewState)
        }
        assertEquals(DONE, repo.get(s.id)!!.status)
        assertTrue(illegal.isEmpty(), "$illegal")
    }

    @Test fun `storeResult stores the report and moves the Session to RESULT_READY once`() = runBlocking {
        val s = uploaded()
        val first = repo.storeResult(s.id, listOf(fetched(s.id)), urgentServer = true)
        assertEquals(StoredResult(listOf("rpt_${s.id}"), emptyList(), resultReady = true, done = false), first)
        repo.get(s.id)!!.let {
            assertEquals(RESULT_READY, it.status)
            assertEquals("rpt_${s.id}", it.reportId)
            assertTrue(it.urgentServer)
        }
        val again = repo.storeResult(s.id, listOf(fetched(s.id, v = 2)), urgentServer = false)
        assertEquals(StoredResult(emptyList(), listOf("rpt_${s.id}"), resultReady = false, done = false), again)
        assertEquals(listOf(s.id), repo.fetchable().map { it.id })
        assertTrue(illegal.isEmpty(), "$illegal")
    }

    @Test fun `storeResult without a report finishes the Session, and it refuses foreign or several reports`() = runBlocking {
        val s = uploaded()
        val other = uploaded()
        assertFailsWith<IllegalArgumentException> { repo.storeResult(s.id, listOf(fetched(other.id)), urgentServer = false) }
        assertFailsWith<IllegalArgumentException> {
            repo.storeResult(s.id, listOf(fetched(s.id), fetched(s.id, id = "rpt_2")), urgentServer = false)
        }
        assertNull(repo.report("rpt_${other.id}"), "a refused result stores nothing")
        assertEquals(UPLOADED, repo.get(s.id)!!.status)
        assertTrue(repo.storeResult(s.id, emptyList(), urgentServer = false).done)
        assertEquals(DONE, repo.get(s.id)!!.status)
        assertEquals(listOf(other.id), repo.fetchable().map { it.id })
    }

    @Test fun `a push token is stored unacknowledged until the server has it`() = runBlocking {
        assertNull(repo.pushToken())
        assertTrue(repo.savePushToken("t1"))
        assertFalse(repo.pushToken()!!.serverAck)
        assertTrue(repo.markPushTokenAcked("t1"))
        assertTrue(repo.pushToken()!!.serverAck)
        assertFalse(repo.savePushToken("t1"), "the same token stays acknowledged")
        assertTrue(repo.pushToken()!!.serverAck)
        assertTrue(repo.savePushToken("t2"))
        assertFalse(repo.markPushTokenAcked("t1"), "an ack for a replaced token is stale")
        assertFalse(repo.pushToken()!!.serverAck)
    }
}
