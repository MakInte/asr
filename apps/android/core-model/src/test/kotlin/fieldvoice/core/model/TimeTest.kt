package fieldvoice.core.model

import fieldvoice.core.model.session.EventBody
import fieldvoice.core.model.session.SessionEvent
import fieldvoice.core.model.session.Trigger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TimeTest {
    @Test fun `mono arithmetic`() {
        val a = MonoNanos(1_000)
        val b = a + 500
        assertEquals(500L, b - a)
        assertEquals(a, b - 500L)
        assertTrue(b > a)
        assertEquals(listOf(a, b), listOf(b, a).sorted())
    }

    @Test fun `frame arithmetic`() {
        val f = FramePos(16_000)
        assertEquals(FramePos(16_100), f + 100)
        assertEquals(FramePos(15_900), f - 100L)
        assertEquals(100L, FramePos(16_100) - f)
        assertTrue(f < f + 1)
    }

    @Test fun `trigger source is the wire enum`() {
        val t: TriggerSource = Trigger.WAKE_WORD
        assertEquals(Trigger.entries.toList(), TriggerSource.entries.toList())
        assertEquals("WAKE_WORD", t.name)
    }

    @Test fun `one frame is exactly 62_5 us at 16 kHz`() {
        val tl = FrameTimeline(FramePos(0), MonoNanos(0))
        assertEquals(62_500L, tl.nanosFor(1))
        assertEquals(1_000_000_000L, tl.nanosFor(16_000))
        assertEquals(9 * 3600 * 1_000_000_000L, tl.nanosFor(9 * 3600 * 16_000L))
    }

    @Test fun `frame to mono and back is exact around an anchor`() {
        val tl = FrameTimeline(FramePos(1_203_200), MonoNanos(81_234_567_890_123))
        for (f in (1_203_200L - 50_000)..(1_203_200L + 50_000) step 7) {
            val m = tl.monoAt(FramePos(f))
            assertEquals(81_234_567_890_123 + (f - 1_203_200) * 62_500, m.value)
            assertEquals(FramePos(f), tl.frameAt(m))
            // Any instant inside the frame maps to that frame.
            assertEquals(FramePos(f), tl.frameAt(m + 62_499))
            assertEquals(FramePos(f - 1), tl.frameAt(m - 1))
        }
    }

    @Test fun `round trip holds for a non-integer frame period`() {
        val tl = FrameTimeline(FramePos(10), MonoNanos(5_000), sampleRate = 44_100)
        for (f in -1_000L..1_000L) {
            val m = tl.monoAt(FramePos(f))
            assertEquals(FramePos(f), tl.frameAt(m))
            assertEquals(FramePos(f - 1), tl.frameAt(m - 1))
        }
    }

    @Test fun `timeline from an audio_anchor event`() {
        val e = SessionEvent(seq = 4, tMonoNs = 2_000_000_000, boot = 3,
            body = EventBody.AudioAnchor(epoch = 0, framePos = 32_000, readFrames = 32_640, timebase = "boottime"))
        val tl = FrameTimeline.of(e)
        assertEquals(MonoNanos(2_000_000_000), tl.monoAt(FramePos(32_000)))
        assertEquals(MonoNanos(1_000_000_000), tl.monoAt(FramePos(16_000)))
        assertEquals(FramePos(48_000), tl.frameAt(MonoNanos(3_000_000_000)))
    }

    @Test fun `virtual clock wall jumps do not move mono`() {
        val c = VirtualClock()
        val m0 = c.mono()
        c.jumpWall(-3_600_000)
        assertEquals(m0, c.mono())
        c.advanceMillis(1)
        assertEquals(m0 + 1_000_000, c.mono())
    }
}
