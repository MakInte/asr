package fieldvoice.core.telemetry

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RecentLogTelemetryTest {
    @Test fun `keeps the newest lines, redacted, and passes events on`() {
        val passed = mutableListOf<String>()
        val inner = object : Telemetry {
            override fun event(name: String, attrs: Map<String, Any?>) { passed += name }
            override fun error(name: String, t: Throwable?, attrs: Map<String, Any?>) { passed += name }
        }
        val log = RecentLogTelemetry(inner, capacity = 3)
        log.event("one")
        log.event("upload_failed", mapOf("status" to 503, "url" to "https://api.example.com/api/v1/sessions/01JF3Z8Q4K7M2N5P8R1S3T6V9W"))
        log.error("parse_failed", IllegalStateException("JSON input: {\"text\":\"transformer down on main street\"}", RuntimeException("41.881234")))
        log.event("four", mapOf("lat" to 41.881234))
        assertEquals(listOf("one", "upload_failed", "parse_failed", "four"), passed)
        val lines = log.recent()
        assertEquals(3, lines.size, "only the newest three")
        assertEquals("upload_failed status=503 url=https://api.example.com/<redacted>", lines[0])
        assertEquals("parse_failed error=IllegalStateException<RuntimeException", lines[1], "class names only, no message")
        assertEquals("four lat=<coord>", lines[2])
        assertFalse(lines.any { "transformer" in it || "41.88" in it })
    }

    @Test fun `debug lines are not kept`() {
        val log = RecentLogTelemetry(Telemetry.NONE)
        log.debug("detail")
        assertTrue(log.recent().isEmpty())
    }
}
