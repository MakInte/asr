package fieldvoice.wakeword.sherpa

import fieldvoice.core.model.FramePos
import fieldvoice.wakeword.api.VadConfig
import fieldvoice.wakeword.api.VadTransition
import org.junit.Assume.assumeTrue
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SileroVadTest {
    /** Probability = 0.9 if the window's first sample is non-zero; records window starts (as sample values) and resets. */
    private class FakeVad : VadBackend {
        val windows = ArrayList<Float>(); var resets = 0; var closed = false
        override fun probability(window: FloatArray): Float {
            assertEquals(SileroVad.WINDOW_FRAMES, window.size)
            windows += window[0]
            return if (abs(window[0]) > 0f) 0.9f else 0f
        }
        override fun reset() { resets++ }
        override fun close() { closed = true }
    }

    @Test fun `re-blocks any feed into 512-frame windows on the epoch's frames`() {
        val backend = FakeVad()
        val vad = SileroVad(backend, VadConfig(minSpeechMs = 250, minSilenceMs = 300))
        val pcm = ShortArray(64_000) { if (it in 16_000 until 40_000) 1_000 else 0 }
        val out = ArrayList<VadTransition>()
        var f = 0
        val blocks = intArrayOf(640, 100, 1_000, 3)
        var b = 0
        while (f < pcm.size) {
            val n = minOf(blocks[b++ % blocks.size], pcm.size - f)
            out += vad.accept(pcm, f, n, FramePos(5_000_000L + f))
            f += n
        }
        assertEquals(64_000 / 512, backend.windows.size)
        assertEquals(
            listOf(VadTransition.SpeechStart(FramePos(5_000_000L + 16_384)), VadTransition.SpeechEnd(FramePos(5_000_000L + 40_448))),
            out,
        )
        assertTrue(!vad.isSpeech())
        vad.close(); assertTrue(backend.closed)
    }

    @Test fun `a gap in frames resets the model and the decision`() {
        val backend = FakeVad()
        val vad = SileroVad(backend)
        val loud = ShortArray(8_000) { 1_000 }
        vad.accept(loud, 0, loud.size, FramePos(0))
        assertTrue(vad.isSpeech())
        val resets = backend.resets
        assertEquals(emptyList(), vad.accept(ShortArray(512), 0, 512, FramePos(100_000)))
        assertEquals(resets + 1, backend.resets)
        assertTrue(!vad.isSpeech())
    }

    /** The real Silero model through sherpa's JVM binding: speech is speech, tones and noise are not. */
    @Test fun `real silero model separates speech from noise`() {
        val model = File(System.getProperty("fieldvoice.vad.model"))
        assumeTrue("VAD model missing at $model: run apps/android/tools/fetch-models.sh", model.isFile)
        val speechWav = File(System.getProperty("fieldvoice.kws.audioDir"), "neg").listFiles { x -> x.name.endsWith("__samantha.wav") }?.minByOrNull { it.name }
        assumeTrue("no replay audio: run apps/android/tools/make-kws-fixtures.sh (macOS)", speechWav != null)
        val backend = try { SherpaJvmVadBackend(model) } catch (e: Throwable) {
            assumeTrue("sherpa-onnx host natives did not load: $e", false); return
        }
        val vad = SileroVad(backend)
        val rnd = java.util.Random(7)
        val noise = ShortArray(5 * 16_000) { (rnd.nextGaussian() * 1_000).roundToInt().toShort() }
        val tone = ShortArray(3 * 16_000) { (sin(2 * PI * 1_000 * it / 16_000.0) * 8_000).roundToInt().toShort() }
        val speech = HostAudio.readWav(speechWav!!)
        val pcm = noise + tone + ShortArray(8_000) + speech + ShortArray(16_000)
        val out = ArrayList<VadTransition>()
        var f = 0
        while (f < pcm.size) { val n = minOf(640, pcm.size - f); out += vad.accept(pcm, f, n, FramePos(f.toLong())); f += n }
        val speechAt = noise.size + tone.size + 8_000L
        val (s, e) = HostAudio.speechBounds(speech)
        assertTrue(out.isNotEmpty() && out.first() is VadTransition.SpeechStart, "speech found: $out")
        assertTrue(out.none { it.frame.value < speechAt - 1_600 }, "nothing fired on noise or the tone: $out")
        assertTrue(abs(out.first().frame.value - (speechAt + s)) < 4_800, "start ${out.first().frame} vs ${speechAt + s}")
        assertTrue(out.last() is VadTransition.SpeechEnd && abs(out.last().frame.value - (speechAt + e)) < 8_000, "end ${out.last()} vs ${speechAt + e}")
        vad.close()
    }
}
