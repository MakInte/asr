package fieldvoice.sync.config

import fieldvoice.sync.api.ReadClient
import fieldvoice.sync.trust.OrgKeyFixture
import fieldvoice.sync.trust.TestTrust
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Test
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** T6.25 (phone): the signed config, verified, bound to the device, cached and verified again on load. */
class VerifiedSettingsTest {
    private val server = MockWebServer()
    @Volatile private var config: () -> MockResponse = { configResponse(TestTrust.orgKey, live = true) }
    private var now = 1_000_000L
    private val dir = Files.createTempDirectory("settings").toFile()
    private val cacheFile = dir.resolve("config.jws")

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.url.encodedPath == "/api/v1/config") config() else resp(404, "{}")
        }
        server.start()
    }

    @After fun tearDown() {
        server.close()
        dir.deleteRecursively()
    }

    private val read = ReadClient(server.url("/api/v1/"), OkHttpClient()) { "read-token" }

    private fun settings(device: String = DEVICE, online: Boolean = true) =
        VerifiedSettings({ read.takeIf { online } }, { TestTrust.phone() }, { device }, FileSettingsCache(cacheFile), { now })

    @Test fun `a verified answer is used, kept, and read back verified in the next process`() {
        val first = settings()
        val s = assertNotNull(first.refresh())
        assertTrue(s.fetched && s.bool("live_positions") && s.boolFetched("live_positions"))
        assertEquals(30, s.config.settings["trail_interval_s"].toString().toInt())
        assertTrue(cacheFile.isFile)

        val next = settings(online = false)
        next.loadCached()
        val cached = assertNotNull(next.state.value)
        assertTrue(cached.bool("live_positions"), "flags are known before the server answers")
        assertFalse(cached.fetched)
        assertFalse(cached.boolFetched("live_positions"), "nothing leaves the phone on a cached answer")
    }

    @Test fun `a tampered or foreign cache is dropped`() {
        settings().refresh()
        val jws = cacheFile.readText()
        val parts = jws.split('.')
        cacheFile.writeText(parts[0] + "." + parts[1].reversed() + "." + parts[2])
        settings(online = false).let { it.loadCached(); assertNull(it.state.value) }
        assertFalse(cacheFile.exists())

        settings().refresh()
        settings(device = "dev-other", online = false).let { it.loadCached(); assertNull(it.state.value) }
        assertFalse(cacheFile.exists(), "another device's answer is not this one's")
    }

    @Test fun `a rejected answer drops what was held, a failed fetch keeps it`() {
        val s = settings()
        s.refresh()
        config = { resp(503, "{}") }
        now += VerifiedSettings.REFRESH_MS
        assertNotNull(s.refresh(), "the server down: keep the last verified answer")
        config = { configResponse(OrgKeyFixture(), live = true) }
        assertNull(s.refresh(force = true))
        assertFalse(cacheFile.exists())
    }

    @Test fun `asks again only after the refresh window`() {
        val s = settings()
        s.refresh()
        config = { configResponse(TestTrust.orgKey, live = false) }
        assertTrue(s.refresh()!!.bool("live_positions"))
        now += VerifiedSettings.REFRESH_MS
        assertFalse(s.refresh()!!.bool("live_positions"))
    }

    private fun resp(code: Int, body: String) =
        MockResponse.Builder().code(code).body(body).addHeader("Content-Type", "application/json").build()

    private fun configResponse(key: OrgKeyFixture, live: Boolean, device: String? = DEVICE): MockResponse {
        val payload = buildJsonObject {
            put("org_id", "org-test"); put("user_id", "user-1"); put("device_id", device); put("issued_at", "2026-12-23T00:00:00Z")
            putJsonObject("settings") { put("live_positions", live); put("shift_trail_upload", false); put("trail_interval_s", 30) }
        }
        val body = buildJsonObject {
            payload.forEach { (k, v) -> put(k, v) }
            put("jws", key.signConfig(payload))
        }
        return resp(200, body.toString())
    }

    private companion object {
        const val DEVICE = "dev-1"
    }
}
