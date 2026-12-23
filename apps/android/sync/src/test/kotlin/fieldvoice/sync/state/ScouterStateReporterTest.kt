package fieldvoice.sync.state

import fieldvoice.sync.api.ReadClient
import fieldvoice.sync.api.ScouterStateName
import fieldvoice.sync.api.StatePosition
import fieldvoice.sync.config.VerifiedSettings
import fieldvoice.sync.trust.TestTrust
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Rscribe T7.12: the phone's state reports, latest only, a heartbeat a minute, the fix only under D1 on. */
class ScouterStateReporterTest {
    private val server = MockWebServer()
    private val sent = CopyOnWriteArrayList<JsonObject>()
    @Volatile private var live = false
    @Volatile private var answer: (JsonObject) -> MockResponse = { ok(it, it["state"]!!.jsonPrimitive.content) }
    private var now = 1_766_491_200_000L   // 2025-12-23T12:00:00Z

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                "/api/v1/config" -> config()
                "/api/v1/devices/$DEVICE/state" -> {
                    val body = Json.parseToJsonElement(request.body!!.utf8()).jsonObject
                    sent += body
                    answer(body)
                }
                else -> resp(404, "{}")
            }
        }
        server.start()
    }

    @After fun tearDown() = server.close()

    private val read = ReadClient(server.url("/api/v1/"), OkHttpClient()) { "read-token" }
    private val settings = VerifiedSettings({ read }, { TestTrust.phone() }, { DEVICE }, nowMs = { now })
    private val reporter = ScouterStateReporter(
        { read }, { DEVICE }, settings, battery = { 77 }, fix = { StatePosition(41.8, -87.6, 12.0, "2025-12-23T11:59:50Z") }, nowMs = { now },
    )

    private val onShift = ScouterFacts(onShift = true, shiftId = "shift-1")
    private fun states() = sent.map { it["state"]!!.jsonPrimitive.content }

    @Test fun `the facts make the state, in order of what wins`() {
        fun d(f: ScouterFacts) = ScouterStateReporter.derive(f, now).state
        assertEquals(ScouterStateName.OFF_SHIFT, d(ScouterFacts(sessionId = "S1")))
        assertEquals(ScouterStateName.REPORTING, d(onShift.copy(sessionId = "S1", availability = Availability.Unavailable())))
        assertEquals(ScouterStateName.UNAVAILABLE, d(onShift.copy(checkWaiting = "S0", availability = Availability.Unavailable("lunch"))))
        assertEquals(ScouterStateName.EN_ROUTE, d(onShift.copy(checkWaiting = "S0", availability = Availability.EnRoute("wo_1"))))
        assertEquals(ScouterStateName.VERIFYING, d(onShift.copy(checkWaiting = "S0")))
        assertEquals(ScouterStateName.AVAILABLE, d(onShift))
        assertEquals("2025-12-23T12:00:00Z", ScouterStateReporter.derive(onShift, now).at)
    }

    @Test fun `each change goes once with the battery, a heartbeat every minute, off_shift once at the end`() {
        assertIs<ScouterStateReporter.Outcome.Idle>(reporter.tick(), "nothing before a shift")
        assertTrue(reporter.update(onShift))
        assertEquals(ScouterStateReporter.Outcome.Sent(ScouterStateName.AVAILABLE), reporter.tick())
        assertFalse(reporter.update(onShift), "the same facts: nothing new")
        now += 30_000
        assertIs<ScouterStateReporter.Outcome.Idle>(reporter.tick())
        reporter.update(onShift.copy(sessionId = "S1"))
        reporter.tick()
        now += ScouterStateReporter.HEARTBEAT_MS
        reporter.tick()   // the heartbeat: still reporting
        reporter.update(ScouterFacts())
        reporter.tick()
        now += 10 * ScouterStateReporter.HEARTBEAT_MS
        assertIs<ScouterStateReporter.Outcome.Idle>(reporter.tick(), "no heartbeat off shift")
        assertEquals(listOf("available", "reporting", "reporting", "off_shift"), states())
        assertEquals("77", sent[0]["battery"].toString())
        assertEquals("shift-1", sent[0]["shift_id"]!!.jsonPrimitive.content)
        assertEquals("S1", sent[1]["session_id"]!!.jsonPrimitive.content)
        assertTrue(sent.all { "position" !in it }, "live_positions off: no fix")
        assertNull(reporter.server.value, "after off_shift nothing is shown")
    }

    @Test fun `offline only the latest waits, and it goes with its own time`() {
        answer = { resp(503, "{}") }
        reporter.update(onShift)
        assertIs<ScouterStateReporter.Outcome.Retry>(reporter.tick())
        now += 5_000
        reporter.update(onShift.copy(sessionId = "S1"))
        now += 5_000
        reporter.update(onShift.copy(checkWaiting = "S1"))
        assertIs<ScouterStateReporter.Outcome.Retry>(reporter.tick())
        answer = { ok(it, "verifying") }
        now += 60_000
        assertEquals(ScouterStateReporter.Outcome.Sent(ScouterStateName.VERIFYING), reporter.tick())
        assertIs<ScouterStateReporter.Outcome.Idle>(reporter.tick())
        assertEquals(listOf("available", "verifying", "verifying"), states(), "the reporting in between never went")
        assertEquals("2025-12-23T12:00:10Z", sent.last()["at"]!!.jsonPrimitive.content)
    }

    @Test fun `the server's answer is shown, and a 429 waits for Retry-After`() {
        answer = { ok(it, "on_job") }
        reporter.update(onShift)
        reporter.tick()
        assertEquals(ScouterStateName.ON_JOB, reporter.server.value?.state)
        answer = { MockResponse.Builder().code(429).addHeader("Retry-After", "20").addHeader("Content-Type", "application/problem+json")
            .body("""{"type":"x","title":"t","status":429,"code":"rate_limited"}""").build() }
        reporter.update(onShift.copy(availability = Availability.Unavailable()))
        assertIs<ScouterStateReporter.Outcome.Retry>(reporter.tick())
        now += 10_000
        assertEquals(ScouterStateReporter.Outcome.Retry("rate limited"), reporter.tick())
        assertEquals(2, sent.size, "no call inside the wait")
        answer = { ok(it, "unavailable") }
        now += 10_000
        assertEquals(ScouterStateReporter.Outcome.Sent(ScouterStateName.UNAVAILABLE), reporter.tick())
    }

    @Test fun `a refused report is dropped, not retried`() {
        answer = { MockResponse.Builder().code(422).addHeader("Content-Type", "application/problem+json")
            .body("""{"type":"x","title":"t","status":422,"code":"at_in_future"}""").build() }
        reporter.update(onShift)
        assertIs<ScouterStateReporter.Outcome.Dropped>(reporter.tick())
        assertIs<ScouterStateReporter.Outcome.Idle>(reporter.tick())
    }

    @Test fun `with live_positions on, from the server in this process, the latest fix goes`() {
        live = true
        reporter.update(onShift)
        reporter.tick()
        val p = sent.single()["position"]!!.jsonObject
        assertEquals("41.8", p["lat"].toString())
        assertEquals("2025-12-23T11:59:50Z", p["fix_at"]!!.jsonPrimitive.content)
    }

    private fun ok(body: JsonObject, state: String) = resp(200, buildJsonObject {
        put("state", state); put("since", body["at"]!!.jsonPrimitive.content); put("applied", true)
        put("position_source", "none")
    }.toString())

    private fun resp(code: Int, body: String) =
        MockResponse.Builder().code(code).body(body).addHeader("Content-Type", "application/json").build()

    private fun config(): MockResponse {
        val payload = buildJsonObject {
            put("org_id", "org-test"); put("user_id", "user-1"); put("device_id", DEVICE); put("issued_at", "2025-12-23T00:00:00Z")
            putJsonObject("settings") { put("live_positions", live) }
        }
        val body = buildJsonObject {
            payload.forEach { (k, v) -> put(k, v) }
            put("jws", TestTrust.orgKey.signConfig(payload))
        }
        return resp(200, body.toString())
    }

    private companion object {
        const val DEVICE = "dev-1"
    }
}
