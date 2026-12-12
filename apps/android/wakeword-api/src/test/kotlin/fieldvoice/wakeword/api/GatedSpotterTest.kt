package fieldvoice.wakeword.api

import fieldvoice.core.model.FramePos
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The gate's logic with scripted engines; the real Silero + sherpa pair runs in wakeword-sherpa's HostReplayTest. */
class GatedSpotterTest {
    /** Speech = a 512-frame window whose mean |sample| is over 1 000. */
    private class EnergyVad(config: VadConfig = VadConfig()) : VoiceActivityDetector {
        override val id = "energy"; override val modelId = "energy"; override val windowFrames = 512
        private val d = VadDecision(config, windowFrames)
        private var acc = 0L; private var n = 0; private var start = 0L; private var next: Long? = null
        override fun accept(pcm: ShortArray, off: Int, frames: Int, firstFrame: FramePos): List<VadTransition> {
            if (next != firstFrame.value) { reset(); start = firstFrame.value }
            val out = ArrayList<VadTransition>()
            for (i in 0 until frames) {
                acc += abs(pcm[off + i].toInt()); n++
                if (n == windowFrames) { d.window(start, if (acc / n > 1_000) 0.9f else 0f)?.let { out += it }; start += n; acc = 0; n = 0 }
            }
            next = firstFrame.value + frames
            return out
        }
        override fun isSpeech() = d.speaking
        override fun reset() { d.reset(); acc = 0; n = 0; next = null }
        override fun close() {}
    }

    /** Records what it hears; fires [keyword] when it hears the [MARK] sample, if it has heard contiguous audio since its last reset. */
    private class RecordingEngine : WakeWordEngine {
        override val id = "rec"; override val modelId = "rec"; override val preferredChunkFrames = 640
        override var activeSet: String? = null
        val heard = ArrayList<Long>()           // every frame fed, in order
        val resets = ArrayList<Long>()
        var next = 0L
        override fun prepare(sets: List<KeywordSet>) {}
        override fun activate(setName: String, at: FramePos, epoch: Int) { activeSet = setName; reset(at) }
        override fun accept(pcm: ShortArray, off: Int, frames: Int, firstFrame: FramePos): List<Detection> {
            if (firstFrame.value != next) reset(firstFrame)
            val out = ArrayList<Detection>()
            for (i in 0 until frames) {
                val f = firstFrame.value + i
                heard += f
                if (pcm[off + i] == MARK) out += Detection(PilotKeywordSets.START, null, id, modelId, 0, FramePos(resets.last()), FramePos(f + 1))
            }
            next = firstFrame.value + frames
            return out
        }
        override fun reset(at: FramePos) { resets += at.value; next = at.value }
        override fun setThresholdBoost(delta: Float) {}
        override fun close() {}
    }

    private val engine = RecordingEngine()
    private val spotter = GatedSpotter(engine, EnergyVad(), GateConfig(hangoverMs = 1_000, backfillMs = 300))

    /** [seconds] of audio: silence, with speech (±3 000 square wave) in [speech] (frames) and [MARK] at [markAt]. */
    private fun audio(seconds: Int, speech: LongRange, markAt: Long? = null) = ShortArray(seconds * KWS_SAMPLE_RATE) { i ->
        when {
            i.toLong() == markAt -> MARK
            i in speech -> if (i % 2 == 0) 3_000 else -3_000
            else -> 0
        }.toShort()
    }

    private fun feed(pcm: ShortArray, block: Int = 640, from: Long = 0): List<ListenEvent> {
        val out = ArrayList<ListenEvent>()
        var f = 0
        while (f < pcm.size) {
            val n = minOf(block, pcm.size - f)
            out += spotter.accept(pcm, f, n, FramePos(from + f))
            f += n
        }
        return out
    }

    @Test fun `silence never reaches the spotter`() {
        spotter.activate("idle", FramePos(0), 0)
        assertEquals(emptyList(), feed(audio(10, LongRange.EMPTY)))
        assertEquals(0, spotter.spotterFrames)
        assertTrue(engine.heard.isEmpty())
    }

    @Test fun `speech opens the gate with backfill from before the onset, and the hangover closes it`() {
        spotter.activate("idle", FramePos(0), 0)
        val onset = 48_000L                 // 3 s
        val speechEnd = 64_000L             // 1 s of speech
        val events = feed(audio(8, onset until speechEnd, markAt = onset + 8_000))

        val vad = events.filterIsInstance<ListenEvent.Vad>().map { it.transition }
        assertEquals(2, vad.size)
        val start = vad[0] as VadTransition.SpeechStart
        assertTrue(start.frame.value in onset - 512..onset + 512, "start ${start.frame} near onset $onset")
        assertTrue(vad[1] is VadTransition.SpeechEnd)

        // The spotter was reset 300 ms before the speech start and heard everything from there, contiguously.
        val from = start.frame.value - 4_800
        assertEquals(from, engine.resets.last())
        assertEquals(from, engine.heard.first())
        assertEquals((engine.heard.first()..engine.heard.last()).toList(), engine.heard, "contiguous, no repeats")
        assertTrue(onset in engine.heard)
        // ... and stopped about 1 s (hangover) after the speech ended, not at the end of the audio.
        val last = engine.heard.last()
        assertTrue(last in speechEnd + 16_000 - 640..speechEnd + 16_000 + 4_800 + 1_280, "stopped at $last")
        assertEquals(engine.heard.size.toLong(), spotter.spotterFrames)

        val kw = events.filterIsInstance<ListenEvent.Keyword>().single()
        assertEquals(onset + 8_001, kw.detection.endFrame.value)
        assertEquals(events.sortedBy { it.frame.value }, events, "frame order")
    }

    @Test fun `a second utterance after the hangover gets a fresh stream`() {
        spotter.activate("recording", FramePos(0), 2)
        val pcm = audio(10, 16_000L until 32_000L)
        for (i in 96_000 until 112_000) pcm[i] = if (i % 2 == 0) 3_000 else -3_000
        feed(pcm)
        val resetsAfterActivate = engine.resets.drop(1)
        assertEquals(2, resetsAfterActivate.size, "one reset per utterance: $resetsAfterActivate")
        assertTrue(resetsAfterActivate[1] in 96_000L - 4_800 - 512..96_000L - 4_800)
    }

    @Test fun `with the gate off every frame reaches the spotter`() {
        val open = GatedSpotter(engine, EnergyVad(), GateConfig(enabled = false))
        open.activate("idle", FramePos(1_000), 0)
        val pcm = audio(3, LongRange.EMPTY)
        var f = 0
        while (f < pcm.size) { open.accept(pcm, f, 640, FramePos(1_000L + f)); f += 640 }
        assertEquals(pcm.size, engine.heard.size)
        assertTrue(open.isOpen)
    }

    @Test fun `a jump in frames restarts both engines`() {
        spotter.activate("idle", FramePos(0), 0)
        feed(audio(2, 8_000L until 32_000L))
        val before = engine.resets.size
        spotter.accept(ShortArray(640), 0, 640, FramePos(1_000_000))
        assertTrue(engine.resets.size > before)
        assertEquals(1_000_000L, engine.resets.last())
        assertTrue(!spotter.vad.isSpeech())
    }

    private companion object { const val MARK: Short = 7_777 }
}
