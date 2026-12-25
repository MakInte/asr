package fieldvoice.wakeword.sherpa

import fieldvoice.wakeword.api.DraftWord
import kotlin.math.ln
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The engine's feeding and word assembly against a scripted backend; the real model is in [DraftSttReplayTest]. */
class SherpaDraftAsrTest {
    private class Scripted(private val result: AsrResult) : AsrBackend {
        val fed = ArrayList<Int>()
        var finished = false
        var closed = false
        var streamsClosed = 0
        override fun createStream() = object : AsrStream {
            private var pending = 0
            override fun acceptWaveform(samples: FloatArray) { check(!finished); fed += samples.size; pending++ }
            override fun inputFinished() { finished = true }
            override fun isReady() = pending > 0
            override fun decode() { pending-- }
            override fun result() = result
            override fun close() { streamsClosed++ }
        }
        override fun close() { closed = true }
    }

    @Test fun `half a second of silence, the audio in 200 ms blocks, a second and a half of silence, then the end`() {
        val b = Scripted(AsrResult(emptyArray(), FloatArray(0), FloatArray(0)))
        var now = 0L
        val asr = SherpaDraftAsr(b, "m", nanoTime = { now.also { now += 250_000_000 } })
        val t = asr.transcribe(ShortArray(16_000 + 100))
        assertEquals(listOf(8_000, 3_200, 3_200, 3_200, 3_200, 3_200, 100, 24_000), b.fed)
        assertTrue(b.finished)
        assertEquals(1, b.streamsClosed)
        assertEquals(1_006, t.audioMs)
        assertEquals(250, t.computeMs)
        assertEquals("", t.text)
        asr.close()
        assertTrue(b.closed)
    }

    @Test fun `pieces join into lower-case words with times and confidence`() {
        val r = AsrResult(
            tokens = arrayOf("▁CR", "EW", "▁SIX", " ON", "▁SITE"),
            timestamps = floatArrayOf(0.40f, 0.52f, 0.80f, 1.20f, 1.44f),
            logProbs = floatArrayOf(ln(0.9f), ln(0.4f), ln(1f), ln(0.5f), ln(0.8f)),
        )
        val words = SherpaDraftAsr.words(r, audioMs = 1_600)
        assertEquals(listOf("crew", "six", "on", "site"), words.map { it.w })
        assertEquals(listOf(400L to 800L, 800L to 1_200L, 1_200L to 1_440L, 1_440L to 1_600L), words.map { it.startMs to it.endMs })
        assertEquals(0.6f, words[0].conf!!, 1e-4f) // sqrt(0.9 · 0.4)
        assertEquals(1f, words[1].conf!!, 1e-6f)
    }

    @Test fun `a leading piece without a marker still starts a word, and no probabilities mean no confidence`() {
        val r = AsrResult(arrayOf("S", "▁OK"), floatArrayOf(0.1f, 0.2f), FloatArray(0))
        assertEquals(
            listOf(DraftWord("s", 100, 200, null), DraftWord("ok", 200, 500, null)),
            SherpaDraftAsr.words(r, audioMs = 5_000),
        )
    }

    @Test fun `the lead padding comes off every time`() {
        val r = AsrResult(arrayOf("\u2581EARLY", "\u2581LATE"), floatArrayOf(0.3f, 1.1f), FloatArray(0))
        assertEquals(listOf(0L to 600L, 600L to 900L), SherpaDraftAsr.words(r, audioMs = 2_000, offsetMs = 500).map { it.startMs to it.endMs })
    }

    @Test fun `the last word ends inside the audio`() {
        val r = AsrResult(arrayOf("▁DOWN"), floatArrayOf(0.95f), FloatArray(0))
        assertEquals(DraftWord("down", 950, 1_000, null), SherpaDraftAsr.words(r, audioMs = 1_000).single())
    }
}
