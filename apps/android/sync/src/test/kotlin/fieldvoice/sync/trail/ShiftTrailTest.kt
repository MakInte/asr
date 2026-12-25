package fieldvoice.sync.trail

import fieldvoice.core.model.session.LocationProvider
import fieldvoice.core.model.session.TrailPoint
import fieldvoice.core.model.session.TrailTier
import fieldvoice.sync.api.ReadClient
import fieldvoice.sync.api.UploadClient
import fieldvoice.sync.trust.OrgKeyFixture
import fieldvoice.sync.trust.TestTrust
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The shift trail upload (SEC-29, X5): off unless the org's signed config says on, then batches after a cursor. */
class ShiftTrailTest {
    private val server = MockWebServer()
    private val http = OkHttpClient()
    @Volatile private var config: () -> MockResponse = { configResponse(TestTrust.orgKey, on = true) }
    @Volatile private var trail: (RecordedRequest) -> MockResponse = { resp(201, receipt(it)) }
    private val batches = CopyOnWriteArrayList<Pair<String, Int>>()
    private var now = 1_000_000L
    private var ids = 0

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.url.encodedPath == "/api/v1/config" -> config()
                request.url.encodedPath.startsWith("/api/v1/devices/$DEVICE/trail/") -> {
                    val lines = String(request.body?.toByteArray() ?: ByteArray(0)).split('\n').count { it.isNotBlank() }
                    batches += request.url.encodedPath.substringAfterLast('/') to lines
                    trail(request)
                }
                else -> resp(404, "{}")
            }
        }
        server.start()
    }

    @After fun tearDown() = server.close()

    private val read = ReadClient(server.url("/api/v1/"), http) { "read-token" }
    private val upload = UploadClient(server.url("/api/v1/"), http) { "upload-token" }
    private val policy = ShiftTrailPolicy({ read }, { TestTrust.phone() }, { DEVICE }, { now })
    private val points = mutableListOf<TrailPoint>()
    private val uploader = ShiftTrailUploader({ upload }, { DEVICE }, policy, { points.toList() }, { "batch-${ids++}" })

    private fun point(sec: Long, boot: Int = 7) =
        TrailPoint(sec * 1_000_000_000L, boot, TrailTier.RAW, 39.96, -83.0, LocationProvider.FUSED, accM = 5.0)

    @Test fun `off until a verified config says on`() {
        points += point(1)
        assertEquals(ShiftTrailUploader.Outcome.Off, uploader.tick())
        policy.refresh()
        assertTrue(policy.enabled)
        assertEquals(ShiftTrailUploader.Outcome.Sent(1), uploader.tick())
    }

    @Test fun `bound to the device, the server's user id need not be the sign-in subject`() {
        config = { configResponse(TestTrust.orgKey, on = true, user = "01a29461-0072-7668-80f3-54cfb818d2ba") }
        policy.refresh()
        assertTrue(policy.enabled)
    }

    @Test fun `a config signed by another key, for another or no device, or saying off leaves it off`() {
        config = { configResponse(OrgKeyFixture(), on = true) }
        policy.refresh(); assertFalse(policy.enabled)
        config = { configResponse(TestTrust.orgKey, on = true, device = "dev-other") }
        policy.refresh(force = true); assertFalse(policy.enabled)
        config = { configResponse(TestTrust.orgKey, on = true, device = null) }
        policy.refresh(force = true); assertFalse(policy.enabled)
        config = { configResponse(TestTrust.orgKey, on = false) }
        policy.refresh(force = true); assertFalse(policy.enabled)
        config = { configResponse(TestTrust.orgKey, on = true) }
        policy.refresh(); assertFalse(policy.enabled, "asked again only after REFRESH_MS")
        now += ShiftTrailPolicy.REFRESH_MS
        policy.refresh(); assertTrue(policy.enabled)
    }

    @Test fun `each batch has the points after the last stored one, and a failed one goes again unchanged`() {
        policy.refresh()
        points += listOf(point(1), point(2))
        assertEquals(ShiftTrailUploader.Outcome.Sent(2), uploader.tick())
        assertEquals(ShiftTrailUploader.Outcome.Nothing, uploader.tick())
        points += point(3)
        trail = { resp(503, "{}") }
        assertTrue(uploader.tick() is ShiftTrailUploader.Outcome.Retry)
        points += point(4)
        trail = { resp(201, receipt(it)) }
        assertEquals(ShiftTrailUploader.Outcome.Sent(1), uploader.tick(), "the same batch: only point 3")
        assertEquals(ShiftTrailUploader.Outcome.Sent(1), uploader.tick())
        assertEquals(listOf(2, 1, 1, 1), batches.map { it.second })
        assertEquals(batches[1].first, batches[2].first, "retried with the same id")
        // A new boot's points come after the old boot's.
        points += point(1, boot = 8)
        assertEquals(ShiftTrailUploader.Outcome.Sent(1), uploader.tick())
    }

    @Test fun `trail_upload_off turns it off until the server says on again`() {
        policy.refresh()
        points += point(1)
        trail = { MockResponse.Builder().code(403).addHeader("Content-Type", "application/problem+json")
            .body("""{"type":"x","title":"Forbidden","status":403,"code":"trail_upload_off"}""").build() }
        assertEquals(ShiftTrailUploader.Outcome.Refused, uploader.tick())
        assertFalse(policy.enabled)
        assertEquals(ShiftTrailUploader.Outcome.Off, uploader.tick())
        now += ShiftTrailPolicy.REFRESH_MS
        policy.refresh()
        assertTrue(policy.enabled)
    }

    private fun resp(code: Int, body: String) =
        MockResponse.Builder().code(code).body(body).addHeader("Content-Type", "application/json").build()

    private fun receipt(r: RecordedRequest) =
        """{"status":"stored","batch_id":"${r.url.encodedPath.substringAfterLast('/')}","points":1}"""

    private fun configResponse(key: OrgKeyFixture, on: Boolean, device: String? = DEVICE, user: String = USER): MockResponse {
        val payload = buildJsonObject {
            put("org_id", "org-test"); put("user_id", user); put("device_id", device); put("issued_at", "2026-12-20T00:00:00Z")
            putJsonObject("settings") { put("shift_trail_upload", on); put("trail_interval_s", 30) }
        }
        val body = buildJsonObject {
            payload.forEach { (k, v) -> put(k, v) }
            put("jws", key.signConfig(payload))
        }
        return resp(200, body.toString())
    }

    private companion object {
        const val USER = "user-1"
        const val DEVICE = "dev-1"
    }
}
