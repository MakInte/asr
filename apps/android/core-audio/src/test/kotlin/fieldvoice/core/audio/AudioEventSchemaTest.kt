package fieldvoice.core.audio

import com.fasterxml.jackson.databind.ObjectMapper
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import fieldvoice.core.audio.fixture.FixtureAudioCapture
import fieldvoice.core.audio.fixture.Injection
import fieldvoice.core.audio.fixture.TestAudio
import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.VirtualClock
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.core.model.session.SessionEvent
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.fail

/** Every event body the capture layer can produce validates against schemas/session-event. */
class AudioEventSchemaTest {
    private val dir = File(System.getProperty("fieldvoice.schemasDir") ?: error("fieldvoice.schemasDir not set"))
    private val schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
        .getSchema(File(dir, "session-event.schema.json").readText())
    private val mapper = ObjectMapper()

    @Test fun `scripted capture produces schema-valid events of every audio type`() {
        val clock = VirtualClock()
        val cap = FixtureAudioCapture(
            clock, TestAudio.sine(30_000),
            script = listOf(
                Injection.ZeroRun(1_000, 5_000),
                Injection.ClientSilenced(6_000, 8_000),
                Injection.RouteChanged(9_000, MicRoute.Wired("USB-C Headset")),
                Injection.RouteChanged(9_500, MicRoute.BleHeadset(null, "x")),
                Injection.ReadError(10_000, lostMs = 100),
                Injection.Anchor(12_000),
            ),
        )
        cap.start(CaptureConfig(preferred = MicRoute.BuiltIn))
        cap.runToEnd()
        cap.restart(fieldvoice.core.model.session.EpochReason.ROUTE)
        cap.stop()
        val signals = cap.signalLog + listOf(
            AudioSignal.Overrun(clock.mono(), 1, "writer", 1_000, 320),
            AudioSignal.CaptureFailed(clock.mono(), 1, -3, "x".repeat(600)),
        )
        val types = mutableSetOf<String>()
        var seq = 0L
        signals.forEach { s ->
            AudioEvents.bodies(s).forEach { body ->
                val e = SessionEvent(seq++, s.at.value, clock.bootCount(), body)
                types += e.type
                val line = FieldVoiceJson.encodeToString(SessionEvent.serializer(), e)
                val errors = schema.validate(mapper.readTree(line))
                if (errors.isNotEmpty()) fail("invalid: $errors\n$line")
                assertEquals(e, FieldVoiceJson.decodeFromString(SessionEvent.serializer(), line))
            }
        }
        assertEquals(setOf("audio_epoch", "audio_anchor", "mic_state", "gap", "route_change", "error"), types)
        assertEquals(true, signals.first().at >= MonoNanos(0))
    }
}
