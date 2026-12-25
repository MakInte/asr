package fieldvoice.core.model.session

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/** T5.18: the phone's end of speech is the server's (packages/fieldvoice-core test_conformance.py checks the same values). */
class SessionTimingTest {
    private val dir = File(System.getProperty("fieldvoice.schemasDir") ?: error("fieldvoice.schemasDir not set"))
    private val manifest = File(dir, "examples").listFiles { f -> f.name.startsWith("session-") }!!.minBy { it.name }
        .let { FieldVoiceJson.decodeFromString(SessionManifest.serializer(), File(it, "manifest.json").readText()) }

    private fun end(f: (SessionManifest.End) -> SessionManifest.End) = manifest.copy(end = f(manifest.end)).speechEndUtcMs()

    @Test fun `the example ends 44_5 s after its trigger, where the end phrase starts`() =
        assertEquals(1765390044500, manifest.speechEndUtcMs())

    @Test fun `without an end phrase it is the end of the recording`() =
        assertEquals(1765390046100, end { it.copy(speechEndFrame = null) })

    @Test fun `an end phrase after the end counts as the end`() =
        assertEquals(1765390046100, end { it.copy(speechEndFrame = it.frame + 16_000) })

    @Test fun `never before the trigger`() = assertEquals(1765390000000, end { it.copy(speechEndFrame = 0) })

    @Test fun `another epoch uses the mono span less the end phrase`() =
        assertEquals(1765390044500, end { it.copy(epoch = 1, monoNs = manifest.start.monoNs + 46_100_000_000) })

    @Test fun `an end before the start has no span`() =
        assertEquals(1765390000000, end { it.copy(epoch = 1, monoNs = manifest.start.monoNs - 5) })
}
