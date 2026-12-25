package fieldvoice.sync.check

import fieldvoice.core.model.review.Segment
import fieldvoice.core.model.review.SessionTranscript
import fieldvoice.core.model.review.SubmitRequest
import fieldvoice.core.model.review.Transcript
import fieldvoice.core.model.review.TranscriptCheck
import fieldvoice.core.model.review.TranscriptKind
import fieldvoice.core.model.review.VerifyStatus
import fieldvoice.core.model.review.Word
import fieldvoice.core.model.review.TranscriptCheck.WordKey
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.storage.db.CheckState
import fieldvoice.storage.db.PhotoEntity
import fieldvoice.sync.review.OutboxRun
import fieldvoice.sync.upload.Phone
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.SocketEffect
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The transcript-check outbox against `POST /sessions/{sid}/submit` (Rscribe T7.5/T7.6). */
@RunWith(RobolectricTestRunner::class)
class SubmissionSenderTest {
    private val phone = Phone()
    private val server = FakeChecks()
    private val logs = mutableListOf<String>()
    private var token: String? = "read-token"
    private val sender = SubmissionSender(phone.repo, { token?.let { t -> server.client { t } } }, log = { logs += it })
    private val fetcher = CheckFetcher(phone.repo, { server.client() })

    @After fun close() {
        server.close()
        phone.close()
    }

    private val heard = Transcript(
        "tr_1", TranscriptKind.FINAL, "parakeet",
        listOf(
            Segment(0, 0, 2_000, "broken  cross arm on pole", listOf(Word("broken", 0, conf = 0.9), Word("cross", 400, conf = 0.4), Word("arm", 800, conf = 0.9), Word("on", 1_200), Word("pole", 1_500))),
            Segment(1, 2_000, 4_000, "four seven one two", null),
        ),
    )

    /** The server waits for [sid]; the phone fetched it; the scouter replaced word 1 of segment 0. */
    private fun checked(sid: String, photos: List<String> = emptyList(), key: String = "key-$sid", fix: Map<WordKey, String> = mapOf(WordKey(0, 1) to "crossarm")): TranscriptCheck = runBlocking {
        server.waiting(sid, heard)
        assertEquals(CheckFetch.NEW, fetcher.fetch(sid))
        var c = TranscriptCheck.of(server.sessions.getValue(sid))
        fix.forEach { (k, v) -> c = c.replace(k, v) }
        val r = c.request(photos)
        assertTrue(phone.repo.submitCheck(sid, r.verifiedText, FieldVoiceJson.encodeToString(SubmissionSender.EDITS, r.wordEdits), FieldVoiceJson.encodeToString(SubmissionSender.IDS, r.photoIds), key))
        c
    }

    private fun photo(id: String, state: String) = runBlocking {
        phone.repo.photos().insert(PhotoEntity(id, null, "s", "photo", "image/jpeg", "0".repeat(64), 10, 1, 41.0, -87.0, null, 1, state = state))
    }

    private fun send() = runBlocking { sender.sendAll() }
    private fun row(sid: String) = runBlocking { phone.repo.check(sid) }!!
    private fun sent(sid: String) = FieldVoiceJson.decodeFromString(SubmitRequest.serializer(), server.submits(sid).last().body!!.utf8())

    @Test fun `a check goes once with its key and the server agrees on the text`() {
        checked("s1")
        val run = send()
        assertEquals(OutboxRun.Outcome.Drained, run.outcome)
        assertEquals(1, run.acked)
        assertEquals(CheckState.ACKED, row("s1").state)
        val req = server.submits("s1").single()
        assertEquals("key-s1", req.headers["Idempotency-Key"])
        assertEquals("broken crossarm arm on pole four seven one two", sent("s1").verifiedText)
        assertEquals(VerifyStatus.VERIFIED, server.sessions.getValue("s1").verification.status)
        assertEquals("scouter", server.sessions.getValue("s1").verification.mode)
        assertEquals(OutboxRun.Outcome.Drained, send().outcome)
        assertEquals(1, server.submits("s1").size)
    }

    @Test fun `a clean check sends no edits and the words as heard`() {
        checked("s1", fix = emptyMap())
        send()
        assertEquals(CheckState.ACKED, row("s1").state)
        assertEquals("broken cross arm on pole four seven one two", sent("s1").verifiedText)
        assertTrue(sent("s1").wordEdits.isEmpty())
    }

    @Test fun `a lost answer is replayed under the same key, not taken twice`() {
        checked("s1")
        server.loseNextAnswer = true
        assertTrue(send().outcome is OutboxRun.Outcome.Retry)
        assertEquals(CheckState.PENDING, row("s1").state)
        assertEquals(1, row("s1").attempts)
        assertEquals(1, send().acked)
        assertEquals(CheckState.ACKED, row("s1").state)
        val keys = server.submits("s1").map { it.headers["Idempotency-Key"] }
        assertEquals(listOf("key-s1", "key-s1"), keys)
    }

    @Test fun `a dropped connection retries later`() {
        checked("s1")
        server.fault({ it.url.encodedPath.endsWith("/submit") }) { MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build() }
        assertTrue(send().outcome is OutboxRun.Outcome.Retry)
        assertEquals(CheckState.PENDING, row("s1").state)
        assertEquals(1, send().acked)
    }

    @Test fun `a 429 retries after the server's wait`() {
        checked("s1")
        server.fault({ true }) { MockResponse.Builder().code(429).addHeader("Retry-After", "7").build() }
        assertEquals(OutboxRun.Outcome.Retry(7_000, "http 429"), send().outcome)
    }

    @Test fun `when the server stopped waiting the check expires and the report comes from the words as heard`() {
        checked("s1")
        server.timeOut("s1")
        val run = send()
        assertEquals(1, run.expired)
        assertEquals(OutboxRun.Outcome.Drained, run.outcome)
        assertEquals(CheckState.EXPIRED, row("s1").state)
        assertEquals("http 409 verify_timed_out", row("s1").lastError)
    }

    @Test fun `no credential waits for sign-in and keeps the check`() {
        checked("s1")
        token = null
        assertEquals(OutboxRun.Outcome.WaitForSignIn, send().outcome)
        token = "expired"
        assertEquals(OutboxRun.Outcome.WaitForSignIn, send().outcome)
        assertEquals(CheckState.PENDING, row("s1").state)
        token = "read-token"
        assertEquals(1, send().acked)
    }

    @Test fun `a kept photo still uploading holds its check back`() {
        photo("ph_1", PhotoEntity.STATE_PENDING)
        checked("s1", photos = listOf("ph_1"))
        checked("s2")
        val run = send()
        assertEquals(OutboxRun.Outcome.Retry(SubmissionSender.PHOTO_WAIT_MS, "photos still uploading"), run.outcome)
        assertEquals(1, run.acked)
        assertTrue(server.submits("s1").isEmpty())
        assertEquals(CheckState.PENDING, row("s1").state)
        runBlocking { phone.db.openHelper.writableDatabase.execSQL("UPDATE photo SET state = 'sent' WHERE id = 'ph_1'") }
        server.photos += "ph_1"
        assertEquals(OutboxRun.Outcome.Drained, send().outcome)
        assertEquals(listOf("ph_1"), sent("s1").photoIds)
        assertEquals(listOf("ph_1"), server.sessions.getValue("s1").verification.photoIds)
    }

    @Test fun `a refused photo is left out`() {
        photo("ph_1", PhotoEntity.STATE_REFUSED)
        photo("ph_2", PhotoEntity.STATE_SENT)
        server.photos += "ph_2"
        checked("s1", photos = listOf("ph_1", "ph_2"))
        assertEquals(1, send().acked)
        assertEquals(listOf("ph_2"), sent("s1").photoIds)
    }

    @Test fun `photos the server doesn't know go again without them`() {
        photo("ph_1", PhotoEntity.STATE_SENT)
        checked("s1", photos = listOf("ph_1"))
        assertEquals(1, send().acked)
        val bodies = server.submits("s1").map { FieldVoiceJson.decodeFromString(SubmitRequest.serializer(), it.body!!.utf8()).photoIds }
        assertEquals(listOf(listOf("ph_1"), emptyList()), bodies)
        assertEquals("photos left out: unknown_photo", row("s1").lastError)
        assertEquals(VerifyStatus.VERIFIED, server.sessions.getValue("s1").verification.status)
    }

    @Test fun `text that doesn't add up fails for good`() {
        checked("s1")
        runBlocking { phone.db.openHelper.writableDatabase.execSQL("UPDATE submission_outbox SET verifiedText = 'something else' WHERE sessionId = 's1'") }
        val run = send()
        assertEquals(1, run.failed)
        assertEquals(CheckState.FAILED, row("s1").state)
        assertEquals("http 422 verified_text_mismatch", row("s1").lastError)
        assertEquals(OutboxRun.Outcome.Drained, send().outcome)
        assertEquals(1, server.submits("s1").size)
    }

    @Test fun `nothing pending sends nothing`() {
        assertEquals(CheckRun(OutboxRun.Outcome.Drained), send())
        assertTrue(server.requests.isEmpty())
    }

    @Test fun `an urgent session's check after the report is taken as urgent_after`() = runBlocking {
        server.waiting("s1", heard, urgent = true)
        assertEquals(CheckFetch.NEW, fetcher.fetch("s1"))
        assertNull(row("s1").dueUtcMs)
        val c = TranscriptCheck.of(server.sessions.getValue("s1")).replace(WordKey(1, 0), "4")
        val r = c.request(emptyList())
        phone.repo.submitCheck("s1", r.verifiedText, FieldVoiceJson.encodeToString(SubmissionSender.EDITS, r.wordEdits), "[]", "k")
        assertEquals(1, send().acked)
        assertEquals("urgent_after", server.sessions.getValue("s1").verification.mode)
    }
}
