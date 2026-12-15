package fieldvoice.wakeword.api

import com.fasterxml.jackson.databind.ObjectMapper
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import fieldvoice.core.model.FramePos
import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.VirtualClock
import fieldvoice.core.model.session.AudioSource
import fieldvoice.core.model.session.DeviceType
import fieldvoice.core.model.session.EpochReason
import fieldvoice.core.model.session.EventBody
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.core.model.session.GapCause
import fieldvoice.core.model.session.SessionEvent
import fieldvoice.core.model.session.WakeIgnored
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class DetectionLoggerTest {
    private val clock = VirtualClock()
    private val out = StringBuilder()
    private val logger = DetectionLogger(out, clock)

    private fun hit(k: Keyword = PilotKeywordSets.START, epoch: Int = 0, end: Long = 32_000, score: Float? = null) =
        Detection(k, score, "sherpa-kws", "kws-test", epoch, FramePos(end - 16_000), FramePos(end))

    private val lines get() = out.lines().filter { it.isNotBlank() }

    @Test fun `each detection is one schema-valid wake line with only ids, times, frames and score`() {
        logger.log(hit(score = 0.5f))
        clock.advanceSeconds(10)
        logger.log(hit(PilotKeywordSets.STOP_RECORDING))

        val schemaFile = File(System.getProperty("fieldvoice.schemasDir"), "session-event.schema.json")
        val schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(schemaFile.readText())
        assertEquals(2, lines.size)
        lines.forEach { line ->
            val errors = schema.validate(ObjectMapper().readTree(line))
            if (errors.isNotEmpty()) fail("invalid wake line: $errors\n$line")
            val keys = FieldVoiceJson.parseToJsonElement(line).jsonObject.keys
            val allowed = setOf("v", "seq", "t_mono_ns", "boot", "type", "engine", "model_id", "keyword_id",
                "score", "epoch", "start_frame", "end_frame", "ignored")
            assertTrue(allowed.containsAll(keys), "unexpected keys ${keys - allowed}")
        }
        val first = FieldVoiceJson.decodeFromString(SessionEvent.serializer(), lines[0])
        assertEquals(1, first.seq)
        assertEquals(clock.bootCount(), first.boot)
        val wake = first.body as EventBody.Wake
        assertEquals("start.okay_field_voice", wake.keywordId)
        assertEquals(0.5, wake.score)
        assertEquals("sherpa-kws", wake.engine)
        assertEquals("kws-test", wake.modelId)
        assertNull(wake.phrase, "the phrase text is not logged, only its id")
        assertEquals(2L, FieldVoiceJson.decodeFromString(SessionEvent.serializer(), lines[1]).seq)
    }

    @Test fun `a repeat within the refractory window is marked, a later one counts again`() {
        logger.log(hit())
        clock.advanceMillis(500)
        val repeat = logger.log(hit())
        clock.advanceMillis(500)
        val other = logger.log(hit(PilotKeywordSets.CONTINUE))
        clock.advanceSeconds(3)
        val later = logger.log(hit())
        val blocked = logger.log(hit(PilotKeywordSets.URGENT_REPORT), blocked = true)

        assertEquals("refractory", ignored(repeat))
        assertNull(ignored(other), "refractory is per keyword")
        assertNull(ignored(later))
        assertEquals("blocked", ignored(blocked))
    }

    @Test fun `a new epoch is not refractory`() {
        logger.log(hit(epoch = 0))
        clock.advanceMillis(100)
        assertNull(ignored(logger.log(hit(epoch = 1))))
    }

    @Test fun `false accepts per hour per keyword come from the shift log`() {
        val events = mutableListOf<SessionEvent>()
        var seq = 100L
        fun add(body: EventBody) { events += SessionEvent(seq++, clock.mono().value, clock.bootCount(), body) }
        add(EventBody.AudioEpochStart(0, 16_000, AudioSource.VOICE_RECOGNITION, DeviceType.BUILTIN, EpochReason.SHIFT_START))
        clock.advanceSeconds(600)
        logger.log(hit())
        clock.advanceMillis(300)
        logger.log(hit()) // refractory: not a new accept
        clock.advanceSeconds(1_200)
        logger.log(hit(PilotKeywordSets.URGENT_REPORT))
        // A 6 min zero-run gap (open + closed line, as T1.3 writes it), then 30 more minutes.
        add(EventBody.Gap(0, 1_000, GapCause.ZERO))
        add(EventBody.Gap(0, 1_000, GapCause.ZERO, 1_000 + 360 * 16_000L))
        clock.advanceSeconds(1_800)
        add(EventBody.State("IdleListening", "Off", "StopShift", "user"))
        events += lines.map { FieldVoiceJson.decodeFromString(SessionEvent.serializer(), it) }

        val rates = FalseAcceptRates.compute(events)
        assertEquals((3_600.3 - 360) / 3_600, rates.listenedHours, 1e-9) // epoch span minus the gap
        assertEquals(listOf("start.okay_field_voice", "urgent.urgent_report"), rates.byKeyword.map { it.keywordId })
        rates.byKeyword.forEach { assertEquals(1, it.falseAccepts); assertEquals(1 / rates.listenedHours, it.perHour, 1e-9) }

        // A bare logger file with the listening time supplied by the caller.
        val bare = FalseAcceptRates.fromJsonl(out.lineSequence(), listenedNs = 2 * 3_600 * MonoNanos.PER_SECOND)
        assertEquals(0.5, bare.byKeyword.first().perHour, 1e-9)
        assertFailsWith<IllegalArgumentException> { FalseAcceptRates.fromJsonl(out.lineSequence()) }
    }

    @Test fun `nothing reachable from a detection or the logger can hold audio`() {
        // Structural guard (T1.9): no array, buffer or stream field anywhere on the logging path.
        val audioish = listOf(ShortArray::class.java, FloatArray::class.java, ByteArray::class.java, IntArray::class.java,
            java.nio.Buffer::class.java, java.io.InputStream::class.java)
        val seen = mutableSetOf<Class<*>>()
        fun walk(c: Class<*>) {
            if (!seen.add(c) || c.isPrimitive || c.name.startsWith("java.lang.") || c.isEnum) return
            var k: Class<*>? = c
            while (k != null && k != Any::class.java) {
                k.declaredFields.filter { !Modifier.isStatic(it.modifiers) }.forEach { f ->
                    assertTrue(audioish.none { it.isAssignableFrom(f.type) } && !f.type.isArray,
                        "${k!!.name}.${f.name}: ${f.type.name} could carry audio")
                    if (f.type.name.startsWith("fieldvoice.")) walk(f.type)
                }
                k = k.superclass
            }
        }
        listOf(Detection::class.java, Keyword::class.java, DetectionLogger::class.java).forEach(::walk)
        assertTrue(seen.none { it.name.startsWith("fieldvoice.core.audio") })
    }

    private fun ignored(e: SessionEvent) =
        (e.body as EventBody.Wake).ignored?.let { FieldVoiceJson.encodeToString(WakeIgnored.serializer(), it).trim('"') }
}
