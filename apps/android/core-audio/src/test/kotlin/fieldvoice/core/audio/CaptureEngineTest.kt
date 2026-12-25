package fieldvoice.core.audio

import fieldvoice.core.model.AudioEpoch
import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.VirtualClock
import fieldvoice.core.model.session.EpochReason
import fieldvoice.core.model.session.RouteReason
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Engine rules the device recorder relies on, driven directly (no fixture). */
class CaptureEngineTest {
    private val clock = VirtualClock()
    private val log = mutableListOf<AudioSignal>()
    private val ring = PcmRing(AudioEpoch(0, clock.mono(), 1), 1 shl 12)
    private val engine = CaptureEngine(ring, clock, firstEpochIndex = 4, onSignal = { log += it })

    @Test fun `epoch indices continue from firstEpochIndex and carry boot and start time`() {
        val a = engine.beginEpoch(CaptureConfig(), EpochReason.SHIFT_START, AudioSourceKind.VOICE_RECOGNITION, MicRoute.BuiltIn)
        clock.advanceSeconds(1)
        engine.endEpoch()
        val b = engine.beginEpoch(CaptureConfig(), EpochReason.RESUME, AudioSourceKind.VOICE_RECOGNITION, MicRoute.BuiltIn)
        assertEquals(4, a.index)
        assertEquals(5, b.index)
        assertEquals(a.startedAt + MonoNanos.PER_SECOND, b.startedAt)
        assertEquals(clock.bootCount(), b.bootCount)
        assertEquals(b, ring.epoch)
        engine.stopped()
        assertEquals(null, engine.epoch.value)
    }

    @Test fun `anchor cadence is on our clock and a failed timestamp leaves it due`() {
        engine.beginEpoch(CaptureConfig(anchorPeriodMs = 1_000), EpochReason.SHIFT_START, AudioSourceKind.VOICE_RECOGNITION, MicRoute.BuiltIn)
        assertTrue(engine.anchorDue())
        // getTimestamp failed (not called): still due on the next read
        clock.advanceMillis(40)
        assertTrue(engine.anchorDue())
        engine.onTimestamp(framePosition = -5, nanoTime = clock.mono().value - 1_000)
        assertFalse(engine.anchorDue())
        clock.advanceMillis(999)
        assertFalse(engine.anchorDue())
        clock.advanceMillis(1)
        assertTrue(engine.anchorDue())
        val a = log.filterIsInstance<AudioSignal.Anchor>().single()
        assertEquals(0L, a.framePos, "negative HAL positions are clamped to the schema minimum")
    }

    @Test fun `silencing and route reports are deduplicated and ignored while stopped`() {
        engine.onClientSilenced(true)
        engine.onRoute(MicRoute.Wired("x"), RouteReason.DEVICE_ADDED)
        assertEquals(emptyList(), log)
        engine.beginEpoch(CaptureConfig(), EpochReason.SHIFT_START, AudioSourceKind.VOICE_RECOGNITION, MicRoute.BuiltIn)
        engine.onClientSilenced(false)
        engine.onClientSilenced(true)
        engine.onClientSilenced(true)
        engine.onRoute(MicRoute.BuiltIn, RouteReason.ROUTING_CALLBACK)
        engine.onRoute(MicRoute.Usb("dock"), RouteReason.DEVICE_ADDED)
        engine.onRoute(MicRoute.Usb("dock"), RouteReason.ROUTING_CALLBACK)
        assertEquals(1, log.filterIsInstance<AudioSignal.ClientSilenced>().size)
        assertEquals(1, log.filterIsInstance<AudioSignal.RouteChanged>().size)
        assertTrue(engine.isClientSilenced)
    }

    @Test fun `zeros while silenced do not start a zero run`() {
        engine.beginEpoch(CaptureConfig(zeroRunMs = 100), EpochReason.SHIFT_START, AudioSourceKind.VOICE_RECOGNITION, MicRoute.BuiltIn)
        engine.onClientSilenced(true)
        val zeros = ShortArray(640)
        repeat(10) { engine.onFrames(zeros, 0, zeros.size) }
        assertEquals(0, log.filterIsInstance<AudioSignal.ZeroRun>().size)
        engine.onClientSilenced(false)
        repeat(10) { engine.onFrames(zeros, 0, zeros.size) }
        assertEquals(1, log.filterIsInstance<AudioSignal.ZeroRun>().size)
        assertEquals(6_400L, log.filterIsInstance<AudioSignal.ZeroRun>().single().startFrame)
    }
}
