package fieldvoice.sync.review

import fieldvoice.core.model.review.Report
import fieldvoice.core.model.review.ReviewItem
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.core.model.session.SessionStatus
import fieldvoice.storage.db.OutboxStatus
import fieldvoice.storage.db.ReportStatus
import fieldvoice.storage.db.RevisionOutboxEntity
import fieldvoice.storage.db.VoiceReviewState
import fieldvoice.sync.api.ConfirmationAction
import fieldvoice.sync.api.ConfirmationChannel
import fieldvoice.sync.api.ConfirmationRequest
import fieldvoice.sync.api.RevisionOp
import fieldvoice.sync.api.RevisionRequest
import fieldvoice.sync.result.ResultFetcher
import fieldvoice.sync.review.FakeReports.Companion.state
import fieldvoice.sync.review.FakeReports.Companion.version
import fieldvoice.sync.upload.Phone
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.SocketEffect
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The revision outbox against the report endpoints (08 §6.5, T4.5). */
@RunWith(RobolectricTestRunner::class)
class RevisionSenderTest {
    private val phone = Phone()
    private val server = FakeReports()
    private val logs = mutableListOf<String>()
    private var token: String? = "read-token"
    private val sender = RevisionSender(phone.repo, { token?.let { t -> server.client { t } } }, log = { logs += it }, nowUtcMs = phone.clock)
    private var seq = 0

    @After fun tearDown() {
        server.close()
        phone.close()
    }

    /** A report fetched at version 1 for a new Session, the same on the server. */
    private fun fetched(): String = runBlocking {
        val sid = phone.uploaded()
        val rid = "rpt_${sid.lowercase()}"
        val wire = FieldVoiceJson.decodeFromJsonElement(Report.serializer(), server.create(rid))
        phone.repo.storeResult(sid, listOf(ResultFetcher.entity(ReviewItem(wire), sid, phone.clock())), urgentServer = false)
        rid
    }

    private fun confirmation(action: ConfirmationAction) =
        FieldVoiceJson.encodeToString(ConfirmationRequest.serializer(), ConfirmationRequest(action, ConfirmationChannel.VOICE))

    /** Revision [kind] on [rid] made on version [base], as the review writes it. */
    private fun submit(rid: String, kind: String = OutboxKind.CONFIRM, base: Int = 1, payload: String? = null): RevisionOutboxEntity = runBlocking {
        val body = payload ?: confirmation(if (kind == OutboxKind.DISCARD) ConfirmationAction.CANCEL else ConfirmationAction.CONFIRM)
        val row = RevisionOutboxEntity("01JREV0000000000000000%04d".format(++seq), rid, base, kind, body, phone.clock() + seq)
        val status = if (kind == OutboxKind.DISCARD) ReportStatus.DISCARDED else ReportStatus.CONFIRMED
        assertTrue(phone.repo.submitRevision(row, status))
        row
    }

    private fun send() = runBlocking { sender.sendAll() }
    private fun row(id: String) = runBlocking { phone.repo.revision(id)!! }
    private fun local(rid: String) = runBlocking { phone.repo.report(rid)!! }
    private fun session(rid: String) = runBlocking { phone.repo.get(local(rid).sessionId)!! }

    @Test fun `a confirm is sent with If-Match and its id as the Idempotency-Key, and finishes the Session`() {
        val rid = fetched()
        val rev = submit(rid)
        assertEquals(OutboxRun(OutboxRun.Outcome.Drained, acked = 1), send())

        assertEquals(listOf("POST /reports/$rid/confirmations \"1\" ${rev.id}"), server.log)
        assertEquals("""{"action":"confirm","channel":"voice"}""", server.requests.single().body!!.utf8())
        row(rev.id).let {
            assertEquals(OutboxStatus.ACKED, it.status)
            assertEquals(2, it.resultVersion)
        }
        local(rid).let {
            assertEquals(2, it.version)
            assertEquals(ReportStatus.CONFIRMED, it.status)
        }
        assertEquals("confirmed", server.reports.getValue(rid).state)
        assertEquals(SessionStatus.DONE, session(rid).status)
        assertEquals(OutboxRun(OutboxRun.Outcome.Drained), send(), "nothing left")
        assertEquals(1, server.requests.size)
    }

    @Test fun `revisions made together go in order, each on top of the one before`() {
        val rid = fetched()
        val pin = submit(rid, "severity", payload = FieldVoiceJson.encodeToString(RevisionRequest.serializer(), RevisionRequest(listOf(RevisionOp.SetSeverity(fieldvoice.core.model.review.Severity.CRITICAL)))))
        val confirm = submit(rid)
        assertEquals(OutboxRun(OutboxRun.Outcome.Drained, acked = 2), send())
        assertEquals(
            listOf("POST /reports/$rid/revisions \"1\" ${pin.id}", "POST /reports/$rid/confirmations \"2\" ${confirm.id}"),
            server.log,
        )
        assertEquals(3, local(rid).version)
        assertEquals("critical", server.reports.getValue(rid)["severity"]!!.let { (it as JsonPrimitive).content })
    }

    @Test fun `a server change the confirm didn't hear is rebased and resent`() {
        val rid = fetched()
        val rev = submit(rid)
        server.changeOnServer(rid, mapOf("spoken_summary" to JsonPrimitive("Reworded by the re-run.")))
        assertEquals(OutboxRun(OutboxRun.Outcome.Drained, acked = 1, rebased = 1), send())
        assertEquals(listOf("\"1\"", "\"2\""), server.requests.map { it.headers["If-Match"] })
        assertEquals(listOf(rev.id, rev.id), server.requests.map { it.headers["Idempotency-Key"] })
        row(rev.id).let {
            assertEquals(OutboxStatus.ACKED, it.status)
            assertEquals(2, it.baseVersion)
            assertEquals(3, it.resultVersion)
        }
        assertEquals("Reworded by the re-run.", local(rid).let { FieldVoiceJson.decodeFromString(ReviewItem.serializer(), it.payloadJson).report.spokenSummary })
    }

    @Test fun `a change to what the worker confirmed is a conflict that holds the report's queue`() {
        val rid = fetched()
        val other = fetched()
        val rev = submit(rid)
        val later = submit(rid, OutboxKind.DISCARD)
        val elsewhere = submit(other)
        server.changeOnServer(rid, mapOf("severity" to JsonPrimitive("critical")))

        assertEquals(OutboxRun(OutboxRun.Outcome.Drained, acked = 1, conflicts = 1), send())
        row(rev.id).let {
            assertEquals(OutboxStatus.CONFLICT, it.status)
            assertEquals(server.reports.getValue(rid), FieldVoiceJson.parseToJsonElement(assertNotNull(it.conflictJson)))
        }
        assertEquals(OutboxStatus.PENDING, row(later.id).status, "waits behind the conflict")
        assertEquals(OutboxStatus.ACKED, row(elsewhere.id).status, "other reports go on")
        local(rid).let {
            assertEquals(ReportStatus.NEEDS_REVIEW, it.status)
            assertEquals(VoiceReviewState.DEFERRED, it.reviewState)
            assertEquals(1, it.version, "the phone keeps what the worker saw, for the conflict screen")
        }
        assertTrue(logs.any { "conflict on [/severity]" in it }, "$logs")

        assertEquals(2, server.requests.size, "the 412, then the other report's confirm")
        assertEquals(OutboxRun(OutboxRun.Outcome.Drained), send(), "still held")
        assertEquals(2, server.requests.size)
    }

    @Test fun `keeping mine resends it on top of the server's version`() {
        val rid = fetched()
        val rev = submit(rid)
        server.changeOnServer(rid, mapOf("severity" to JsonPrimitive("critical")))
        send()
        val theirs = FieldVoiceJson.decodeFromString(Report.serializer(), row(rev.id).conflictJson!!)
        runBlocking { phone.repo.keepMine(rev.id, ResultFetcher.entity(ReviewItem(theirs), local(rid).sessionId, phone.clock()), ReportStatus.CONFIRMED) }

        assertEquals(OutboxRun(OutboxRun.Outcome.Drained, acked = 1), send())
        assertEquals("\"2\"", server.requests.last().headers["If-Match"])
        assertEquals("confirmed", server.reports.getValue(rid).state)
        assertEquals(SessionStatus.DONE, session(rid).status)
    }

    @Test fun `a confirm the report already has is acked without resending`() {
        val rid = fetched()
        val rev = submit(rid)
        server.changeOnServer(rid, mapOf("review_state" to JsonPrimitive("auto_accepted")))
        assertEquals(OutboxRun(OutboxRun.Outcome.Drained, acked = 1), send())
        assertEquals(1, server.requests.size)
        assertEquals(2, row(rev.id).resultVersion)
        assertEquals(ReportStatus.CONFIRMED, local(rid).status)
    }

    @Test fun `a discard rebases over a severity change`() {
        val rid = fetched()
        submit(rid, OutboxKind.DISCARD)
        server.changeOnServer(rid, mapOf("severity" to JsonPrimitive("critical")))
        assertEquals(OutboxRun(OutboxRun.Outcome.Drained, acked = 1, rebased = 1), send())
        assertEquals("withdrawn", server.reports.getValue(rid).state)
        assertEquals(ReportStatus.DISCARDED, local(rid).status)
    }

    @Test fun `a resend after a lost answer is a replay, not a second change`() {
        val rid = fetched()
        val rev = submit(rid)
        server.fault({ true }) { req ->
            server.dispatch(req)
            MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
        }
        assertTrue(send().outcome is OutboxRun.Outcome.Retry)
        row(rev.id).let {
            assertEquals(OutboxStatus.PENDING, it.status)
            assertTrue(it.lastError!!.startsWith("network"), it.lastError)
        }
        assertEquals(2, server.reports.getValue(rid).version)

        assertEquals(OutboxRun(OutboxRun.Outcome.Drained, acked = 1), send())
        assertEquals(2, server.reports.getValue(rid).version, "applied once")
        assertEquals(2, row(rev.id).resultVersion)
        assertEquals(2, row(rev.id).attempts)
    }

    @Test fun `a 503 stops the run with the server's delay`() {
        val a = fetched()
        val b = fetched()
        val revA = submit(a)
        submit(b)
        server.fault({ true }) { server.problem(503, "dependency_unavailable").newBuilder().addHeader("Retry-After", "30").build() }
        assertEquals(OutboxRun(OutboxRun.Outcome.Retry(30_000, "http 503")), send())
        assertEquals(1, server.requests.size, "the run stops")
        assertEquals(OutboxStatus.PENDING, row(revA.id).status)
        assertEquals(ReportStatus.CONFIRMED, local(a).status, "the phone's outcome stays")
    }

    @Test fun `without a credential it waits for sign-in`() {
        val rid = fetched()
        val rev = submit(rid)
        token = null
        assertEquals(OutboxRun(OutboxRun.Outcome.WaitForSignIn), send())
        token = "refused"
        assertEquals(OutboxRun(OutboxRun.Outcome.WaitForSignIn), send())
        row(rev.id).let {
            assertEquals(OutboxStatus.PENDING, it.status)
            assertEquals("sign-in required", it.lastError)
        }
    }

    @Test fun `a refusal fails that revision for good and the next one goes on`() {
        val rid = fetched()
        val discard = submit(rid, OutboxKind.DISCARD)
        val confirm = submit(rid)
        assertEquals(OutboxRun(OutboxRun.Outcome.Drained, acked = 1, failed = 1), send())
        assertEquals(OutboxStatus.ACKED, row(discard.id).status)
        row(confirm.id).let {
            assertEquals(OutboxStatus.FAILED, it.status)
            assertEquals("http 409 invalid_transition", it.lastError)
        }
        val odd = submit(rid, "slot_audio", base = 2, payload = "{}")
        val bad = submit(rid, "pin", base = 2, payload = "not json")
        assertEquals(OutboxRun(OutboxRun.Outcome.Drained, failed = 2), send())
        assertEquals("no endpoint for kind slot_audio", row(odd.id).lastError)
        assertTrue(row(bad.id).lastError!!.startsWith("unreadable pin payload"))
        assertNull(row(bad.id).resultVersion)
    }

    @Test fun `a refused confirm reopens the report instead of leaving it shown as sent`() {
        val rid = fetched()
        val rev = submit(rid)
        assertEquals(ReportStatus.CONFIRMED, local(rid).status, "the phone decides at once")
        server.fault({ true }) { server.problem(409, "invalid_transition") }

        assertEquals(OutboxRun(OutboxRun.Outcome.Drained, failed = 1), send())
        assertEquals(OutboxStatus.FAILED, row(rev.id).status)
        assertEquals(ReportStatus.NEEDS_REVIEW, local(rid).status, "back to the server's state")
        assertEquals(1, local(rid).version)
    }

    @Test fun `ownVersion follows the phone's own applied revisions`() {
        fun acked(base: Int, result: Int) = RevisionOutboxEntity("x$base", "r", base, "pin", "{}", 0, OutboxStatus.ACKED, resultVersion = result)
        assertEquals(1, RevisionSender.ownVersion(1, emptyList()))
        assertEquals(4, RevisionSender.ownVersion(1, listOf(acked(3, 4), acked(1, 2), acked(2, 3))))
        assertEquals(2, RevisionSender.ownVersion(2, listOf(acked(1, 2), acked(2, 2))), "a no-op confirm keeps the version")
    }
}
