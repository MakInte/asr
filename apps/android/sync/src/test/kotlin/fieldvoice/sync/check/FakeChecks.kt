package fieldvoice.sync.check

import fieldvoice.core.model.review.SessionTranscript
import fieldvoice.core.model.review.SubmitRequest
import fieldvoice.core.model.review.Transcript
import fieldvoice.core.model.review.TranscriptVerification
import fieldvoice.core.model.review.VerifyStatus
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.sync.api.ReadClient
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The check endpoints as `services/api/src/fieldvoice_api/verification.py` serves them (Rscribe T7.5):
 * the transcript while it waits (409 `not_transcribed` before), a submit that recomputes the checked
 * text from the machine words and the edits (422 `verified_text_mismatch` when they don't add up), the
 * photos named must be stored (422 `unknown_photo`), the Idempotency-Key replayed with the same body,
 * and 409 once the server stopped waiting. Also `GET /sessions/{sid}/result` from [results].
 */
class FakeChecks : Dispatcher(), AutoCloseable {
    val server = MockWebServer()
    val sessions = ConcurrentHashMap<String, SessionTranscript>()
    val results = ConcurrentHashMap<String, String>()
    /** Photo ids the server stored. */
    val photos: MutableSet<String> = ConcurrentHashMap.newKeySet()
    val requests = CopyOnWriteArrayList<RecordedRequest>()
    /** Session id → (key, body) of the check it took. */
    private val taken = ConcurrentHashMap<String, Pair<String, String>>()
    /** Apply the next submit, then answer 500 (the answer is lost). */
    @Volatile var loseNextAnswer = false
    private val faults = CopyOnWriteArrayList<Pair<(RecordedRequest) -> Boolean, (RecordedRequest) -> MockResponse>>()

    init {
        server.dispatcher = this
        server.start()
    }

    fun client(token: () -> String? = { "read-token" }) = ReadClient(server.url("/api/v1/"), OkHttpClient(), { token() })

    /** [sid] transcribed as [t], waiting for its check (urgent: already extracted, checked afterwards). */
    fun waiting(sid: String, t: Transcript, urgent: Boolean = false) {
        sessions[sid] = SessionTranscript(
            sid, "processing", if (urgent) "extract" else "verify", t, null,
            TranscriptVerification(if (urgent) VerifyStatus.PENDING_AFTER else VerifyStatus.AWAITING, if (urgent) null else "2026-12-23T11:00:00+00:00"),
            0.6,
        )
    }

    fun timeOut(sid: String) {
        val s = sessions.getValue(sid)
        sessions[sid] = s.copy(stage = "extract", verification = s.verification.copy(status = VerifyStatus.TIMED_OUT, mode = "timeout"))
    }

    fun fault(match: (RecordedRequest) -> Boolean, respond: (RecordedRequest) -> MockResponse) {
        faults += match to respond
    }

    fun submits(sid: String) = requests.filter { it.method == "POST" && it.url.encodedPath.endsWith("/$sid/submit") }

    override fun dispatch(request: RecordedRequest): MockResponse {
        requests += request
        faults.firstOrNull { it.first(request) }?.let { f ->
            faults.remove(f)
            return f.second(request)
        }
        if (request.headers["Authorization"] != "Bearer read-token") return problem(401, "unauthenticated")
        val seg = request.url.pathSegments.drop(2)
        if (seg.size != 3 || seg[0] != "sessions") return problem(404, "not_found")
        val sid = seg[1]
        return when ("${request.method} ${seg[2]}") {
            "GET result" -> results[sid]?.let { json(200, it) } ?: problem(404, "not_found")
            "GET transcript" -> sessions[sid]?.let { json(200, FieldVoiceJson.encodeToString(SessionTranscript.serializer(), it)) }
                ?: problem(409, "not_transcribed")
            "POST submit" -> submit(sid, request)
            else -> problem(404, "not_found")
        }
    }

    private fun submit(sid: String, request: RecordedRequest): MockResponse {
        val s = sessions[sid] ?: return problem(404, "not_found")
        val raw = request.body?.utf8().orEmpty()
        val key = request.headers["Idempotency-Key"]
        taken[sid]?.let { (k, body) ->
            if (body == raw && (key == null || key == k)) return json(202, view(sid), replayed = true)
            if (key == k) return problem(422, "idempotency_key_reused")
            return problem(409, "already_verified")
        }
        if (s.verification.status == VerifyStatus.TIMED_OUT) return problem(409, "verify_timed_out")
        if (!s.verification.status.open) return problem(409, "not_awaiting_verify")
        val body = FieldVoiceJson.decodeFromString(SubmitRequest.serializer(), raw)
        val expected = applyEdits(s.transcript, body)
        if (body.verifiedText.split(WS).filter { it.isNotEmpty() }.joinToString(" ") != expected) return problem(422, "verified_text_mismatch")
        if (body.photoIds.any { it !in photos }) return problem(422, "unknown_photo")
        taken[sid] = (key ?: "") to raw
        val mode = if (s.verification.status == VerifyStatus.AWAITING) "scouter" else "urgent_after"
        sessions[sid] = s.copy(stage = "extract", verification = s.verification.copy(status = VerifyStatus.VERIFIED, mode = mode, photoIds = body.photoIds))
        if (loseNextAnswer) {
            loseNextAnswer = false
            return problem(500, "internal")
        }
        return json(202, view(sid))
    }

    private fun view(sid: String) = FieldVoiceJson.encodeToString(SessionTranscript.serializer(), sessions.getValue(sid))

    /** verification.py `apply_edits` then `joined`. */
    private fun applyEdits(t: Transcript, body: SubmitRequest): String {
        val by = body.wordEdits.groupBy { it.segment }
        return t.segments.joinToString(" ") { seg ->
            val words = seg.text.split(WS).filter { it.isNotEmpty() }.toMutableList()
            for (e in by[seg.idx].orEmpty().sortedByDescending { it.fromWord }) {
                repeat(e.toWord - e.fromWord) { words.removeAt(e.fromWord) }
                words.addAll(e.fromWord, e.text.split(WS).filter { it.isNotEmpty() })
            }
            words.joinToString(" ")
        }.split(WS).filter { it.isNotEmpty() }.joinToString(" ")
    }

    override fun close() = server.close()

    companion object {
        private val WS = Regex("\\s+")

        fun json(code: Int, body: String, replayed: Boolean = false): MockResponse = MockResponse.Builder().code(code)
            .addHeader("Content-Type", "application/json")
            .apply { if (replayed) addHeader("Idempotent-Replayed", "true") }
            .body(body).build()

        fun problem(code: Int, problem: String): MockResponse = MockResponse.Builder().code(code)
            .addHeader("Content-Type", "application/problem+json")
            .body("""{"type":"about:blank","title":"$problem","status":$code,"code":"$problem"}""").build()
    }
}
