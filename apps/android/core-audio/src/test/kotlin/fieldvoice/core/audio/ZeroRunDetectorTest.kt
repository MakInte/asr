package fieldvoice.core.audio

import fieldvoice.core.audio.fixture.TestAudio
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ZeroRunDetectorTest {
    private class Log : ZeroRunDetector.Listener {
        val events = mutableListOf<String>()
        override fun onZeroRunStarted(startFrame: Long, atFrame: Long) { events += "start $startFrame@$atFrame" }
        override fun onZeroRunEnded(startFrame: Long, endFrame: Long) { events += "end $startFrame-$endFrame" }
    }

    private val threshold = ZeroRunDetector.framesFor(3_000) // 48 000

    /** Feeds [audio] in 640-frame reads like the capture thread. */
    private fun feed(d: ZeroRunDetector, audio: ShortArray, suppressedAt: (Long) -> Boolean = { false }, block: Int = 640) {
        var off = 0
        while (off < audio.size) {
            val n = minOf(block, audio.size - off)
            d.process(audio, off, n, off.toLong(), suppressedAt(off.toLong()))
            off += n
        }
    }

    @Test fun `threshold is 3 s at 16 kHz`() = assertEquals(48_000L, threshold)

    @Test fun `exactly 3 s of zeros triggers at the last zero, 1 frame less does not`() {
        val log = Log()
        val d = ZeroRunDetector(threshold, log)
        feed(d, TestAudio.concat(TestAudio.sine(1_000), ShortArray(48_000), TestAudio.sine(1_000)))
        assertEquals(listOf("start 16000@64000", "end 16000-64000"), log.events)

        val log2 = Log()
        feed(ZeroRunDetector(threshold, log2), TestAudio.concat(TestAudio.sine(1_000), ShortArray(47_999), TestAudio.sine(1_000)))
        assertEquals(emptyList(), log2.events)
    }

    @Test fun `run spanning read boundaries with odd block sizes is counted once`() {
        val log = Log()
        val d = ZeroRunDetector(threshold, log)
        feed(d, TestAudio.concat(TestAudio.sine(333), TestAudio.zeros(5_000), TestAudio.sine(100)), block = 517)
        assertEquals(listOf("start 5328@53328", "end 5328-85328"), log.events)
    }

    @Test fun `quiet but non-zero audio never triggers`() {
        val log = Log()
        val d = ZeroRunDetector(threshold, log)
        feed(d, TestAudio.quietNonZero(60_000, maxAmplitude = 1))
        assertEquals(emptyList(), log.events)
    }

    @Test fun `isolated zeros inside quiet audio (zero crossings) reset the run`() {
        // ±1 noise with a zero every other sample and 2.9 s zero stretches: still nothing.
        val quiet = ShortArray(TestAudio.frames(20_000)) { if (it % 2 == 0) 0 else 1 }
        val log = Log()
        val d = ZeroRunDetector(threshold, log)
        feed(d, TestAudio.concat(quiet, TestAudio.zeros(2_900), quiet, TestAudio.zeros(2_900), quiet))
        assertEquals(emptyList(), log.events)
    }

    @Test fun `zeros during a call do not count, and a call ends an active run`() {
        val log = Log()
        val d = ZeroRunDetector(threshold, log)
        val audio = TestAudio.zeros(20_000)
        val callFrom = TestAudio.frames(5_000).toLong()
        val callTo = TestAudio.frames(15_000).toLong()
        feed(d, audio, suppressedAt = { it in callFrom until callTo })
        // first run: 0..5 s reported at 3 s, ended by the call at 5 s; second: from 15 s, reported at 18 s
        assertEquals(
            listOf("start 0@48000", "end 0-$callFrom", "start $callTo@${callTo + 48_000}"),
            log.events,
        )
        assertTrue(d.active)
    }

    @Test fun `end and reset`() {
        val log = Log()
        val d = ZeroRunDetector(threshold, log)
        feed(d, TestAudio.zeros(4_000))
        d.end(64_000)
        assertEquals(listOf("start 0@48000", "end 0-64000"), log.events)
        feed(d, TestAudio.zeros(4_000))
        d.reset()
        assertEquals(3, log.events.size)
        assertEquals(-1L, d.runStart)
    }
}
