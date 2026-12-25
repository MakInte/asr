package fieldvoice.core.telemetry

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TelemetryFormatTest {
    private enum class Plan { TAP_TO_RESUME }
    private data class Transcript(val text: String)

    @Test
    fun `attributes are typed and strings are scrubbed`() {
        val line = TelemetryFormat.line(
            "session_sealed",
            mapOf(
                "result" to "Sealed",
                "chunks" to 3,
                "urgent" to false,
                "plan" to Plan.TAP_TO_RESUME,
                "detail" to "seal 01JF3Z8Q4W5X6Y7Z8A9BCDEFGH ok",
                "lat" to 37.774929,
                "ratio" to 0.5,
                "missing" to null,
            ),
            DefaultRedactor,
        )
        assertEquals("session_sealed result=Sealed chunks=3 urgent=false plan=TAP_TO_RESUME detail=seal <id> ok lat=<coord> ratio=0.5 missing=null", line)
    }

    @Test
    fun `objects render as their class name only`() {
        val line = TelemetryFormat.line("x", mapOf("t" to Transcript("transformer down on main street")), DefaultRedactor)
        assertEquals("x t=<Transcript>", line)
    }

    @Test
    fun `bad names and keys cannot smuggle text`() {
        assertEquals("invalid_event invalid_key=1", TelemetryFormat.line("Pole down at 5th street", mapOf("Some Key" to 1), DefaultRedactor))
    }

    @Test
    fun `long strings are truncated to one line`() {
        val v = TelemetryFormat.value("a\nb " + "x ".repeat(200), DefaultRedactor)
        assertFalse('\n' in v)
        assertTrue(v.length <= TelemetryFormat.MAX_VALUE + 1)
    }

    @Test
    fun `throwables keep classes and frames but scrub messages`() {
        val t = IllegalStateException(
            "seal 01JF3Z8Q4W5X6Y7Z8A9BCDEFGH failed",
            IOException("open /data/user/0/app/files/sessions/01JF3Z8Q4W5X6Y7Z8A9BCDEFGH/a.flac: EACCES"),
        )
        val s = TelemetryFormat.throwable(t, DefaultRedactor)
        assertTrue(s.startsWith("java.lang.IllegalStateException: seal <id> failed"), s)
        assertTrue("Caused by: java.io.IOException: open <path>: EACCES" in s, s)
        assertTrue("\tat fieldvoice.core.telemetry.TelemetryFormatTest" in s, s)
        assertFalse("01JF3Z8Q" in s, s)
    }

    @Test
    fun `NONE drops everything`() {
        Telemetry.NONE.event("x")
        Telemetry.NONE.error("x", RuntimeException("boom"))
        Telemetry.NONE.debug("x")
    }
}
