package fieldvoice.sync.result

import fieldvoice.core.model.review.ReviewBundle
import fieldvoice.core.model.review.ReviewItem
import fieldvoice.core.model.review.ReviewPolicy
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.core.model.session.SessionStatus
import fieldvoice.storage.db.ReportStatus
import fieldvoice.sync.upload.FakeApi
import fieldvoice.sync.upload.Phone
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `GET /sessions/{sid}/result` into Room (T4.2), over every contract fixture the stub server serves (T4.1). */
@RunWith(RobolectricTestRunner::class)
class ResultFetcherTest {
    private val phone = Phone()
    private val api = FakeApi()
    private val logs = mutableListOf<String>()
    private var token: String? = "read-token"
    private val fetcher = ResultFetcher(phone.repo, { api.readClient(token = { token }) }, log = { logs += it }, nowUtcMs = phone.clock)

    @After fun tearDown() {
        api.close()
        phone.close()
    }

    private fun fetch(sid: String) = runBlocking { fetcher.fetchOnce(sid) }

    private fun report(sid: String) = runBlocking { phone.repo.report(Fixtures.reportId(sid)) }

    @Test fun `every fixture is stored with its report, transcript and answer`() {
        assertTrue(Fixtures.names.size >= 11, "fixtures: ${Fixtures.names}")
        for (name in Fixtures.names) {
            val sid = phone.uploaded()
            val json = Fixtures.bundle(name, sid)
            api.results[sid] = json
            val expected = FieldVoiceJson.decodeFromString(ReviewBundle.serializer(), json)
            val wire = expected.reports.single()

            val out = assertIs<FetchOutcome.Stored>(fetch(sid), name)
            val row = assertNotNull(report(sid), name)
            assertEquals(sid, row.sessionId)
            assertEquals(wire.version, row.version, name)
            assertEquals(wire.type, row.reportType, name)
            assertEquals(wire.severity, row.severity, name)
            assertEquals(wire.urgent, row.urgent, name)
            assertEquals(wire.reviewPolicy, FieldVoiceJson.decodeFromString(ReviewPolicy.serializer(), row.reviewPolicy), name)
            assertEquals(ReviewItem(wire, expected.transcript, expected.answer), FieldVoiceJson.decodeFromString(ReviewItem.serializer(), row.payloadJson), name)
            assertEquals(ResultFetcher.status(wire), row.status, name)
            assertEquals(SessionStatus.RESULT_READY, phone.row(sid).status, name)
            assertEquals(row.reportId, phone.row(sid).reportId, name)
            assertEquals(if (row.status == ReportStatus.NEEDS_REVIEW) listOf(row.reportId) else emptyList(), out.needReview, name)
        }
        // Q&A answers keep the answer for the read-back (T4.3); the refused one keeps covered=false.
        val qa = phone.uploaded().also { api.results[it] = Fixtures.bundle("answer-refused", it) }
        fetch(qa)
        val item = FieldVoiceJson.decodeFromString(ReviewItem.serializer(), report(qa)!!.payloadJson)
        assertEquals(false, item.answer!!.covered)
        assertIs<ReviewPolicy.AnswerPolicy>(item.report.reviewPolicy)
    }

    @Test fun `not ready answers with the server's poll delay and stores nothing`() {
        val sid = phone.uploaded()
        api.pollAfterS = 7
        assertEquals(FetchOutcome.NotReady(7_000), fetch(sid))
        assertEquals(SessionStatus.UPLOADED, phone.row(sid).status)
        assertNull(report(sid))
        assertEquals(listOf("GET /sessions/$sid/result"), api.log)
    }

    @Test fun `a refetch stores only a newer version and keeps the voice review progress`() {
        val sid = phone.uploaded()
        api.results[sid] = Fixtures.bundle("hazard-pin", sid)
        assertIs<FetchOutcome.Stored>(fetch(sid))
        runBlocking { phone.db.reports().setReview(Fixtures.reportId(sid), fieldvoice.storage.db.VoiceReviewState.ANNOUNCED) }

        val same = assertIs<FetchOutcome.Stored>(fetch(sid))
        assertEquals(emptyList(), same.result.newReports + same.result.updatedReports)
        assertEquals(emptyList(), same.needReview, "a refetch never notifies again")

        api.results[sid] = Fixtures.bundle("hazard-pin", sid, version = 5)
        val newer = assertIs<FetchOutcome.Stored>(fetch(sid))
        assertEquals(listOf(Fixtures.reportId(sid)), newer.result.updatedReports)
        assertEquals(5, report(sid)!!.version)
        assertEquals(fieldvoice.storage.db.VoiceReviewState.ANNOUNCED, report(sid)!!.reviewState)

        api.results[sid] = Fixtures.bundle("hazard-pin", sid, version = 2)
        assertIs<FetchOutcome.Stored>(fetch(sid))
        assertEquals(5, report(sid)!!.version, "an older version never overwrites a newer one")
        assertEquals(SessionStatus.RESULT_READY, phone.row(sid).status)
    }

    @Test fun `a server-urgent report marks a Session the phone did not mark`() {
        val plain = phone.uploaded()
        api.results[plain] = Fixtures.bundle("hazard-urgent", plain)
        fetch(plain)
        assertTrue(phone.row(plain).urgentServer)

        val hinted = phone.uploaded(urgent = true)
        api.results[hinted] = Fixtures.bundle("hazard-urgent", hinted)
        fetch(hinted)
        assertFalse(phone.row(hinted).urgentServer, "the phone's own hint is not a server judgement")

        val calm = phone.uploaded()
        api.results[calm] = Fixtures.bundle("cloud", calm)
        fetch(calm)
        assertFalse(phone.row(calm).urgentServer)
    }

    @Test fun `a processed result without a report finishes the Session`() {
        val sid = phone.uploaded()
        api.results[sid] = """{"session":{"id":"$sid","state":"processed","outcome":"empty"},"reports":[]}"""
        val out = assertIs<FetchOutcome.Stored>(fetch(sid))
        assertTrue(out.result.done)
        assertEquals(SessionStatus.DONE, phone.row(sid).status)
    }

    @Test fun `errors map to retry, sign-in or gone`() {
        val sid = phone.uploaded()
        api.failNext("/result", 503, "unavailable", retryAfter = 40)
        assertEquals(FetchOutcome.Retry(40_000, "http 503"), fetch(sid))
        api.failNext("/result", 500, "boom")
        assertEquals(FetchOutcome.Retry(null, "http 500"), fetch(sid))
        api.failNext("/result", 404, "not_found")
        assertIs<FetchOutcome.Gone>(fetch(sid))
        api.failNext("/result", 403, "forbidden")
        assertIs<FetchOutcome.Gone>(fetch(sid))
        api.failNext("/result", 422, "schema_invalid_fields")
        assertTrue(assertIs<FetchOutcome.Gone>(fetch(sid)).reason.startsWith("bug:"))
        api.fault({ "/result" in it.url.encodedPath }) { FakeApi.json(200, """{"not":"a bundle"}""") }
        assertEquals(ResultFetcher.BAD_RESPONSE_RETRY_MS, assertIs<FetchOutcome.Retry>(fetch(sid)).afterMs)
        api.fault({ "/result" in it.url.encodedPath }) { FakeApi.json(200, """{"session":{"id":"01JF3Z8Q4K7M2N5P8R1S3T6V9W","state":"processed"},"reports":[]}""") }
        assertEquals(ResultFetcher.BAD_RESPONSE_RETRY_MS, assertIs<FetchOutcome.Retry>(fetch(sid)).afterMs, "a bundle for another Session is never stored")
        api.fault({ "/result" in it.url.encodedPath }) { FakeApi.json(200, """{"session":{"id":"$sid","state":"failed"},"reports":[]}""") }
        assertIs<FetchOutcome.Gone>(fetch(sid))
        assertEquals(SessionStatus.UPLOADED, phone.row(sid).status, "nothing stored by any of them")

        token = null
        val before = api.log.size
        assertEquals(FetchOutcome.WaitForSignIn, fetch(sid))
        assertEquals(before, api.log.size, "no request without a credential")
    }

    @Test fun `Sessions not uploaded yet, or past review, are not fetched`() {
        val sealed = phone.record(chunks = 1).also { phone.seal(it) }
        assertIs<FetchOutcome.Gone>(fetch(sealed))
        assertIs<FetchOutcome.Gone>(fetch("01JF3Z8Q4K7M2N5P8R1S3T6V9W"))
        assertEquals(emptyList(), api.log)
    }
}
