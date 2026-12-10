package fieldvoice.core.model

import com.fasterxml.jackson.databind.ObjectMapper
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import fieldvoice.core.model.session.AnchorReason
import fieldvoice.core.model.session.EventBody
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.core.model.session.SessionEvent
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.fail

class ClockAnchorTest {
    private val schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(
        File(System.getProperty("fieldvoice.schemasDir") ?: error("fieldvoice.schemasDir not set"), "session-event.schema.json").readText(),
    )
    private val mapper = ObjectMapper()

    private fun assertValid(e: SessionEvent) {
        val text = FieldVoiceJson.encodeToString(SessionEvent.serializer(), e)
        val errors = schema.validate(mapper.readTree(text))
        if (errors.isNotEmpty()) fail("invalid: $errors\n$text")
        assertEquals(e, FieldVoiceJson.decodeFromString(SessionEvent.serializer(), text))
    }

    private val clock = VirtualClock()
    private var gnss: GnssFix? = null
    private val policy = ClockAnchorPolicy(clock, { "America/Denver" }, { gnss })
    private var seq = 0L

    private fun reasons(events: List<SessionEvent>) = events.map { (it.body as EventBody.ClockAnchor).reason }

    @Test fun `periodic every 60 s of mono time, reset by forced anchors`() {
        val out = mutableListOf<SessionEvent>()
        // tick every second for 5 minutes; open at 30 s, clock change at 100 s, close at 250 s (next due 310 s)
        for (s in 0..300) {
            when (s) {
                30 -> out += policy.anchor(AnchorReason.SESSION_OPEN, seq++)
                100 -> out += policy.anchor(AnchorReason.CLOCK_CHANGE, seq++)
                250 -> out += policy.anchor(AnchorReason.SESSION_CLOSE, seq++)
            }
            policy.poll(seq)?.let { seq++; out += it }
            clock.advanceSeconds(1)
        }
        val at = out.map { (it.tMonoNs - 1_000 * MonoNanos.PER_SECOND) / MonoNanos.PER_SECOND }
        assertEquals(listOf(0L, 30, 90, 100, 160, 220, 250), at)
        assertEquals(
            listOf(AnchorReason.PERIODIC, AnchorReason.SESSION_OPEN, AnchorReason.PERIODIC, AnchorReason.CLOCK_CHANGE,
                AnchorReason.PERIODIC, AnchorReason.PERIODIC, AnchorReason.SESSION_CLOSE),
            reasons(out),
        )
        assertEquals((0L until out.size).toList(), out.map { it.seq })
        out.forEach(::assertValid)
    }

    @Test fun `not due before the period`() {
        assertNotNull(policy.poll(0))
        clock.advance(60 * MonoNanos.PER_SECOND - 1)
        assertNull(policy.poll(1))
        clock.advance(1)
        assertNotNull(policy.poll(1))
    }

    @Test fun `wall clock jumps neither trigger nor skip periodic anchors`() {
        policy.poll(seq++)
        clock.jumpWall(+86_400_000)
        clock.advanceSeconds(30)
        assertNull(policy.poll(seq))
        clock.jumpWall(-2 * 86_400_000)
        clock.advanceSeconds(29)
        assertNull(policy.poll(seq))
        clock.advanceSeconds(1)
        assertNotNull(policy.poll(seq))
    }

    @Test fun `anchor carries wall, boot, tz and a fresh gnss fix only`() {
        gnss = GnssFix(utcMs = 1_765_000_000_500, fixMono = clock.mono() - 2 * MonoNanos.PER_SECOND)
        val fresh = policy.anchor(AnchorReason.STATE, 0)
        val b = fresh.body as EventBody.ClockAnchor
        assertEquals(clock.wallMillis(), b.utcMs)
        assertEquals(clock.wallMillis(), fresh.tUtcMs)
        assertEquals(clock.bootCount(), fresh.boot)
        assertEquals(clock.mono().value, fresh.tMonoNs)
        assertEquals("America/Denver", b.tz)
        assertEquals(1_765_000_000_500, b.gnssUtcMs)
        assertEquals(gnss!!.fixMono.value, b.gnssFixMonoNs)
        assertValid(fresh)

        clock.advanceSeconds(8)
        val stale = policy.anchor(AnchorReason.PERIODIC, 1).body as EventBody.ClockAnchor
        assertNull(stale.gnssUtcMs)
        assertNull(stale.gnssFixMonoNs)
    }

    @Test fun `mono to utc mapping survives a clock jump`() {
        val anchors = mutableListOf<SessionEvent>()
        anchors += policy.anchor(AnchorReason.SESSION_OPEN, seq++)
        val t0Mono = clock.mono()
        val t0Wall = clock.wallMillis()

        clock.advanceSeconds(30)
        val beforeJump = clock.mono()                       // an event stamped before the jump
        clock.advanceSeconds(10)
        clock.jumpWall(+3_600_000)                          // user sets the clock an hour ahead
        anchors += policy.anchor(AnchorReason.CLOCK_CHANGE, seq++)
        val jumpMono = clock.mono()
        clock.advanceSeconds(20)
        val afterJump = clock.mono()

        // The jump moved no mono timestamp.
        assertEquals(t0Mono + 60 * MonoNanos.PER_SECOND, afterJump)

        val m = MonoUtcMapper(anchors)
        assertEquals(t0Wall + 30_000, m.utcMillis(1, beforeJump))
        assertEquals(t0Wall + 40_000 + 3_600_000, m.utcMillis(1, jumpMono))
        assertEquals(t0Wall + 60_000 + 3_600_000, m.utcMillis(1, afterJump))
        // Before the first anchor: extrapolate back from it.
        assertEquals(t0Wall - 5_000, m.utcMillis(1, t0Mono - 5 * MonoNanos.PER_SECOND))
        // Other boots have no mapping.
        assertNull(m.utcMillis(2, beforeJump))
    }

    @Test fun `mapping prefers the gnss point and is per boot`() {
        val wrongWall = 1_000_000_000_000L
        clock.setWall(wrongWall)                            // phone clock is badly off
        val trueUtc = 1_765_000_000_000L
        gnss = GnssFix(utcMs = trueUtc, fixMono = clock.mono() - MonoNanos.PER_SECOND)
        val a = policy.anchor(AnchorReason.SESSION_OPEN, 0)
        clock.reboot()
        gnss = null
        val b = ClockAnchorPolicy(clock, { "UTC" }).anchor(AnchorReason.SESSION_OPEN, 0)

        val m = MonoUtcMapper(listOf(a, b, /* non-anchors are ignored */
            SessionEvent(9, 1, 1, EventBody.Thermal(fieldvoice.core.model.session.ThermalStatus.NONE))))
        assertEquals(trueUtc + 1_000, m.utcMillis(1, MonoNanos(a.tMonoNs)))
        assertEquals(clock.wallMillis(), m.utcMillis(2, clock.mono()))
    }
}
