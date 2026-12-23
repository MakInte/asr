package fieldvoice.sync.check

import fieldvoice.core.model.review.Segment
import fieldvoice.core.model.review.SessionTranscript
import fieldvoice.core.model.review.Transcript
import fieldvoice.core.model.review.TranscriptKind
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.storage.db.CheckState
import fieldvoice.sync.result.FetchOutcome
import fieldvoice.sync.result.Fixtures
import fieldvoice.sync.result.ResultFetcher
import fieldvoice.sync.upload.Phone
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Finding the transcripts that wait for the scouter's check (Rscribe T7.6): `GET /sessions/{sid}/transcript`, alone and from the result fetch. */
@RunWith(RobolectricTestRunner::class)
class CheckFetcherTest {
    private val phone = Phone()
    private val server = FakeChecks()
    private val logs = mutableListOf<String>()
    private var signedIn = true
    private val checks = CheckFetcher(phone.repo, { if (signedIn) server.client() else null }, log = { logs += it })
    private val results = ResultFetcher(phone.repo, { server.client() }, nowUtcMs = phone.clock, checks = checks)

    @After fun close() {
        server.close()
        phone.close()
    }

    private val heard = Transcript("tr_1", TranscriptKind.FINAL, "parakeet", listOf(Segment(0, 0, 1_000, "pole leaning north", null)))

    private fun fetch(sid: String) = runBlocking { checks.fetch(sid) }
    private fun row(sid: String) = runBlocking { phone.repo.check(sid) }

    private fun notReady(sid: String, stage: String) {
        server.results[sid] = """{"session":{"id":"$sid","state":"processing","stage":"$stage","poll_after_s":5},"reports":[]}"""
    }

    @Test fun `not transcribed yet stores nothing and logs nothing`() {
        assertEquals(CheckFetch.NOT_YET, fetch("s1"))
        assertNull(row("s1"))
        assertTrue(logs.isEmpty(), "$logs")
    }

    @Test fun `a waiting transcript is stored once with its due time, then refreshed`() {
        server.waiting("s1", heard)
        assertEquals(CheckFetch.NEW, fetch("s1"))
        val r = row("s1")!!
        assertEquals(CheckState.AWAITING, r.state)
        assertEquals(1_798_023_600_000L, r.dueUtcMs)
        assertEquals(heard, FieldVoiceJson.decodeFromString(SessionTranscript.serializer(), r.transcriptJson).transcript)
        assertEquals(CheckFetch.REFRESHED, fetch("s1"))
    }

    @Test fun `a transcript the server stopped waiting for expires the check`() {
        server.waiting("s1", heard)
        fetch("s1")
        server.timeOut("s1")
        assertEquals(CheckFetch.CLOSED, fetch("s1"))
        assertEquals(CheckState.EXPIRED, row("s1")!!.state)
    }

    @Test fun `signed out or unreachable is not yet`() {
        server.waiting("s1", heard)
        signedIn = false
        assertEquals(CheckFetch.NOT_YET, fetch("s1"))
        signedIn = true
        server.fault({ true }) { FakeChecks.problem(503, "unavailable") }
        assertEquals(CheckFetch.NOT_YET, fetch("s1"))
        assertNull(row("s1"))
    }

    @Test fun `due times read with any offset, and nonsense is no due time`() {
        assertEquals(1_798_023_600_000L, CheckFetcher.dueUtcMs("2026-12-23T05:00:00-06:00"))
        assertNull(CheckFetcher.dueUtcMs("tomorrow"))
        assertNull(CheckFetcher.dueUtcMs(null))
    }

    @Test fun `the result fetch stores the transcript when the server waits for the check`() {
        val sid = phone.uploaded()
        notReady(sid, "transcribe")
        assertEquals(FetchOutcome.NotReady(5_000), runBlocking { results.fetchOnce(sid) })
        assertTrue(server.requests.none { it.url.encodedPath.endsWith("/transcript") }, "no transcript fetch before stage verify")

        notReady(sid, "verify")
        server.waiting(sid, heard)
        assertEquals(FetchOutcome.NotReady(5_000, newCheck = true), runBlocking { results.fetchOnce(sid) })
        assertEquals(CheckState.AWAITING, row(sid)!!.state)
        assertEquals(FetchOutcome.NotReady(5_000, newCheck = false), runBlocking { results.fetchOnce(sid) }, "notified once")
    }

    @Test fun `a report made before the check expires the check still waiting`() {
        val sid = phone.uploaded()
        server.waiting(sid, heard)
        fetch(sid)
        server.results[sid] = Fixtures.bundle("hazard-pin", sid)
        val out = assertIs<FetchOutcome.Stored>(runBlocking { results.fetchOnce(sid) })
        assertEquals(false, out.newCheck)
        assertEquals(CheckState.EXPIRED, row(sid)!!.state)
    }

    @Test fun `an urgent report fetches its transcript to check afterwards`() {
        val sid = phone.uploaded()
        server.waiting(sid, heard, urgent = true)
        server.results[sid] = Fixtures.bundle("hazard-urgent", sid)
        val out = assertIs<FetchOutcome.Stored>(runBlocking { results.fetchOnce(sid) })
        assertEquals(true, out.newCheck)
        val r = row(sid)!!
        assertEquals(CheckState.AWAITING, r.state)
        assertNull(r.dueUtcMs, "checked after the report: no deadline")
        // Fetched again (a later revision): the check is already there and stays.
        assertEquals(false, assertIs<FetchOutcome.Stored>(runBlocking { results.fetchOnce(sid) }).newCheck)
        assertEquals(CheckState.AWAITING, row(sid)!!.state)
    }
}
