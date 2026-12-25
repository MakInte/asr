package fieldvoice.capture.sdk.feedback

import fieldvoice.capture.sdk.state.EarconKind
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sqrt
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class EarconsTest {
    private val sr = Earcons.SAMPLE_RATE_HZ

    @Test
    fun `every earcon is at most 400 ms and renders to that length`() {
        for (k in EarconKind.entries) {
            val s = Earcons.spec(k)
            assertTrue(s.lengthMs <= Earcons.MAX_LENGTH_MS, "$k is ${s.lengthMs} ms")
            assertEquals(s.lengthMs * sr / 1000, Earcons.render(k).size, "$k")
        }
    }

    @Test
    fun `contours are pairwise distinct`() {
        val byContour = EarconKind.entries.groupBy { Earcons.spec(it).contour }
        val clashes = byContour.filterValues { it.size > 1 }
        assertTrue(clashes.isEmpty(), "same contour: $clashes")
    }

    @Test
    fun `errors alone use the error timbre`() {
        for (k in EarconKind.entries) {
            val buzz = Earcons.spec(k).timbre == Earcons.Timbre.BUZZ
            assertEquals(k == EarconKind.ERROR, buzz, "$k")
        }
    }

    @Test
    fun `wake rises C-E-G and stop falls G-E-C, as heard in the audio`() {
        assertEquals(listOf(523.25, 659.25, 783.99), dominantPitches(EarconKind.WAKE, listOf(523.25, 659.25, 783.99)))
        assertEquals(listOf(783.99, 659.25, 523.25), dominantPitches(EarconKind.STOP, listOf(523.25, 659.25, 783.99)))
    }

    @Test
    fun `the error timbre has more odd-harmonic energy than the brand timbre`() {
        fun thirdToFirst(k: EarconKind): Double {
            val t = Earcons.spec(k).tones.first()
            val pcm = Earcons.render(k)
            val w = window(pcm, t.startMs, t.durMs)
            return goertzel(w, t.hz.first() * 3) / goertzel(w, t.hz.first())
        }
        assertTrue(thirdToFirst(EarconKind.ERROR) > 3 * thirdToFirst(EarconKind.STOP))
    }

    @Test
    fun `no clicks, no clipping, audible`() {
        for (k in EarconKind.entries) {
            val pcm = Earcons.render(k)
            val peak = pcm.maxOf { abs(it.toInt()) }
            assertTrue(peak in 3_000..(0.9 * Short.MAX_VALUE).toInt() + 1, "$k peak $peak")
            assertTrue(abs(pcm.first().toInt()) < 100 && abs(pcm.last().toInt()) < 100, "$k starts/ends with a click")
        }
    }

    @Test
    fun `lead silence is prepended for a fresh SCO link`() {
        val plain = Earcons.render(EarconKind.WAKE)
        val led = Earcons.render(EarconKind.WAKE, leadSilenceMs = 300)
        val lead = 300 * sr / 1000
        assertEquals(plain.size + lead, led.size)
        assertTrue((0 until lead).all { led[it] == 0.toShort() })
        assertTrue(plain.contentEquals(led.copyOfRange(lead, led.size)))
    }

    /** For each note of [k], the candidate with the most energy in that note's window. */
    private fun dominantPitches(k: EarconKind, candidates: List<Double>): List<Double> {
        val pcm = Earcons.render(k)
        return Earcons.spec(k).tones.map { t ->
            val w = window(pcm, t.startMs, t.durMs)
            candidates.maxBy { goertzel(w, it) }
        }
    }

    private fun window(pcm: ShortArray, startMs: Int, durMs: Int) =
        pcm.copyOfRange(startMs * sr / 1000, (startMs + durMs) * sr / 1000)

    private fun goertzel(x: ShortArray, hz: Double): Double {
        val c = 2 * cos(2 * PI * hz / sr)
        var s1 = 0.0
        var s2 = 0.0
        for (v in x) {
            val s0 = v + c * s1 - s2
            s2 = s1; s1 = s0
        }
        return sqrt(s1 * s1 + s2 * s2 - c * s1 * s2)
    }
}
