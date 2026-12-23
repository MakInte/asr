package fieldvoice.capture.sdk.review

import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import fieldvoice.core.model.review.Segment
import fieldvoice.core.model.review.SessionTranscript
import fieldvoice.core.model.review.Transcript
import fieldvoice.core.model.review.TranscriptCheck.WordKey
import fieldvoice.core.model.review.TranscriptKind
import fieldvoice.core.model.review.TranscriptVerification
import fieldvoice.core.model.review.VerifyStatus
import fieldvoice.core.model.review.Word
import fieldvoice.core.model.review.WordEdit
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.storage.db.CheckState
import fieldvoice.storage.db.DraftTranscriptEntity
import fieldvoice.storage.db.FieldVoiceDatabase
import fieldvoice.storage.db.PhotoEntity
import fieldvoice.storage.db.SessionRepository
import fieldvoice.storage.db.VoiceReviewState
import fieldvoice.sync.check.SubmissionSender
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The "Check transcript" screen's data and writes (Rscribe T7.6). */
@RunWith(RobolectricTestRunner::class)
class ScreenCheckTest {
    @get:Rule val tmp = TemporaryFolder()

    private val db by lazy { FieldVoiceDatabase.open(ApplicationProvider.getApplicationContext(), FrameworkSQLiteOpenHelperFactory(), File(tmp.root, "fv.db")) }
    private val repo by lazy { SessionRepository(db) }
    private var kicks = 0
    private var keys = 0
    private val screen by lazy { ScreenCheck({ repo }, { kicks++ }, newKey = { "key-${++keys}" }) }

    @After fun tearDown() = db.close()

    private fun transcript(sid: String, due: String? = "2026-12-23T11:00:00Z", text: String = "broken cross arm on pole") = SessionTranscript(
        sid, "processing", "verify",
        Transcript("tr", TranscriptKind.FINAL, "parakeet", listOf(Segment(0, 0, 1_000, text, text.split(" ").mapIndexed { i, w -> Word(w, i * 200L, conf = if (w == "cross") 0.3 else 0.95) }))),
        null, TranscriptVerification(if (due == null) VerifyStatus.PENDING_AFTER else VerifyStatus.AWAITING, due), 0.6,
    )

    private fun waiting(sid: String, due: String? = "2026-12-23T11:00:00Z", dueMs: Long? = 1_000, text: String = "broken cross arm on pole") = runBlocking {
        repo.storeCheck(sid, FieldVoiceJson.encodeToString(SessionTranscript.serializer(), transcript(sid, due, text)), dueMs)
    }

    private fun photo(id: String, sid: String, state: String = PhotoEntity.STATE_SENT, layer: String = PhotoEntity.LAYER_PHOTO) = runBlocking {
        repo.photos().insert(PhotoEntity(id, null, sid, "before", "image/jpeg", "0".repeat(64), 10, 5, 41.0, -87.0, null, 5, state = state, layer = layer))
    }

    private fun view(sid: String) = runBlocking { screen.observe(sid).first() }!!

    @Test fun `before the server's transcript the phone's draft shows, marked waiting`() {
        runBlocking { repo.saveDraft(DraftTranscriptEntity("s1", "sherpa-onnx-asr", "nemo", "broken cross arm", "[]", 1)) }
        val v = view("s1")
        assertEquals(CheckPhase.WAITING, v.phase)
        assertNull(v.check)
        assertEquals("broken cross arm", v.draft!!.text)
    }

    @Test fun `a waiting transcript shows its low-confidence words, due time and photos without drawings`() {
        waiting("s1")
        photo("ph_1", "s1")
        photo("ph_2", "s1", state = PhotoEntity.STATE_REFUSED)
        photo("dr_1", "s1", layer = PhotoEntity.LAYER_DRAWING)
        photo("ph_x", "other")
        val v = view("s1")
        assertEquals(CheckPhase.TO_CHECK, v.phase)
        assertEquals(1, v.check!!.lowCount)
        assertEquals(1_000, v.dueUtcMs)
        assertFalse(v.afterReport)
        assertEquals(listOf("ph_1" to false, "ph_2" to true), v.photos.map { it.id to it.refused })
    }

    @Test fun `a submitted check goes to the outbox with a fresh key and starts its run`() {
        waiting("s1")
        photo("ph_1", "s1")
        val c = view("s1").check!!.replace(WordKey(0, 1), "crossarm")
        assertTrue(runBlocking { screen.submit("s1", c, listOf("ph_1", "ph_1")) })
        assertEquals(1, kicks)
        val row = runBlocking { repo.check("s1") }!!
        assertEquals(CheckState.PENDING, row.state)
        assertEquals(VoiceReviewState.DONE, row.voiceState)
        assertEquals("key-1", row.idempotencyKey)
        assertEquals("broken crossarm arm on pole", row.verifiedText)
        assertEquals(listOf(WordEdit(0, 1, 2, "crossarm")), FieldVoiceJson.decodeFromString(SubmissionSender.EDITS, row.editsJson!!))
        assertEquals(listOf("ph_1"), FieldVoiceJson.decodeFromString(SubmissionSender.IDS, row.photoIdsJson!!))
        assertEquals(CheckPhase.SENDING, view("s1").phase)

        assertFalse(runBlocking { screen.submit("s1", c, emptyList()) }, "submitted already")
        assertEquals(1, kicks)
    }

    @Test fun `confirm by voice sends the words as heard with every photo not refused`() {
        waiting("s1")
        photo("ph_1", "s1")
        photo("ph_2", "s1", state = PhotoEntity.STATE_PENDING)
        photo("ph_3", "s1", state = PhotoEntity.STATE_REFUSED)
        assertTrue(runBlocking { screen.confirmAsHeard("s1") })
        val row = runBlocking { repo.check("s1") }!!
        assertEquals("broken cross arm on pole", row.verifiedText)
        assertEquals("[]", row.editsJson)
        assertEquals(listOf("ph_1", "ph_2"), FieldVoiceJson.decodeFromString(SubmissionSender.IDS, row.photoIdsJson!!))
        assertFalse(runBlocking { screen.confirmAsHeard("nope") })
    }

    @Test fun `the open list holds waiting checks only, soonest due first and after-report ones last`() {
        waiting("late", dueMs = 9_000)
        waiting("after", due = null, dueMs = null)
        waiting("soon", dueMs = 2_000, text = "x".repeat(200))
        waiting("done", dueMs = 1_000)
        runBlocking { screen.confirmAsHeard("done") }
        val open = runBlocking { screen.open().first() }
        assertEquals(listOf("soon", "late", "after"), open.map { it.sessionId })
        assertTrue(open.last().afterReport)
        assertEquals(ScreenCheck.PREVIEW_CHARS, open.first().preview.length)
        assertTrue(open.first().preview.endsWith("…"))
    }

    @Test fun `an expired check shows why`() {
        waiting("s1")
        runBlocking { repo.checkExpired("s1", "server: timed_out") }
        val v = view("s1")
        assertEquals(CheckPhase.EXPIRED, v.phase)
        assertEquals("server: timed_out", v.lastError)
    }

    @Test fun `the voice path reads a waiting check as its words`() {
        waiting("s1")
        val c = AndroidReviewHost.candidate(runBlocking { repo.check("s1") }!!)!!
        assertEquals("check:s1", c.subject.id.value)
        assertEquals("broken cross arm on pole", c.subject.summary)
        assertTrue(c.subject.transcriptCheck)
    }

}
