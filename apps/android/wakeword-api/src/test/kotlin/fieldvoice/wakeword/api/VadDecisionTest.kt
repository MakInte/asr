package fieldvoice.wakeword.api

import fieldvoice.core.model.FramePos
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class VadDecisionTest {
    private val w = 512
    private fun run(d: VadDecision, probs: List<Float>, first: Long = 0): List<Pair<Int, VadTransition>> =
        probs.mapIndexedNotNull { i, p -> d.window(first + i.toLong() * w, p)?.let { i to it } }

    @Test fun `speech starts at the first window of a long enough run and ends where silence began`() {
        val d = VadDecision(VadConfig(minSpeechMs = 250, minSilenceMs = 300), w) // 250 ms = 4000 frames → 8 windows; 300 ms → 10
        val probs = List(3) { 0.1f } + List(20) { 0.9f } + List(12) { 0.1f }
        val out = run(d, probs, first = 10_000)
        assertEquals(2, out.size)
        val (iStart, start) = out[0]
        assertEquals(VadTransition.SpeechStart(FramePos(10_000L + 3 * w)), start)
        assertEquals(3 + 7, iStart, "reported once the run reaches min speech (8 windows)")
        val (iEnd, end) = out[1]
        assertEquals(VadTransition.SpeechEnd(FramePos(10_000L + 23 * w)), end)
        assertEquals(23 + 9, iEnd, "reported once silence reaches min silence (10 windows)")
    }

    @Test fun `short blips are not speech, and dips above the negative threshold don't end it`() {
        val d = VadDecision(VadConfig(threshold = 0.5f), w)
        assertEquals(emptyList(), run(d, List(5) { 0.9f } + List(5) { 0.1f }))
        // In speech, 0.4 is above neg threshold 0.35: still speech.
        val out = run(d, List(10) { 0.9f } + List(30) { 0.4f } + List(11) { 0.2f })
        assertEquals(2, out.size)
        assertEquals(FramePos(40L * w), out[1].second.frame)
    }

    @Test fun `reset forgets a half-started run`() {
        val d = VadDecision(VadConfig(), w)
        repeat(6) { d.window(it.toLong() * w, 0.9f) }
        d.reset()
        assertNull(d.window(6L * w, 0.9f))
        assertEquals(false, d.speaking)
    }
}
