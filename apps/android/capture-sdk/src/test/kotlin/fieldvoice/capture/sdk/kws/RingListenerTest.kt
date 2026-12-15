package fieldvoice.capture.sdk.kws

import fieldvoice.capture.sdk.state.KeywordSetName
import fieldvoice.core.audio.PcmRing
import fieldvoice.core.model.AudioEpoch
import fieldvoice.core.model.FramePos
import fieldvoice.core.model.MonoNanos
import fieldvoice.wakeword.api.Detection
import fieldvoice.wakeword.api.GateConfig
import fieldvoice.wakeword.api.GatedSpotter
import fieldvoice.wakeword.api.KeywordSet
import fieldvoice.wakeword.api.ListenEvent
import fieldvoice.wakeword.api.PilotKeywordSets
import fieldvoice.wakeword.api.VadTransition
import fieldvoice.wakeword.api.VoiceActivityDetector
import fieldvoice.wakeword.api.WakeWordEngine
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** T3.2: the ring → VAD/KWS pump the capture controller runs on each heartbeat. */
class RingListenerTest {
    /** Records what it is fed; fires START on a sample equal to [MARK]. */
    private class RecordingEngine : WakeWordEngine {
        override val id = "rec"; override val modelId = "rec-model"; override val preferredChunkFrames = 640
        override var activeSet: String? = null
        val activations = mutableListOf<Triple<String, Long, Int>>()
        val fed = mutableListOf<LongRange>()
        var prepared: List<KeywordSet> = emptyList()
        private var epoch = -1
        override fun prepare(sets: List<KeywordSet>) { prepared = sets }
        override fun activate(setName: String, at: FramePos, epoch: Int) {
            activeSet = setName; this.epoch = epoch; activations += Triple(setName, at.value, epoch)
        }
        override fun accept(pcm: ShortArray, off: Int, frames: Int, firstFrame: FramePos): List<Detection> {
            fed += firstFrame.value until firstFrame.value + frames
            return (0 until frames).filter { pcm[off + it] == MARK }.map {
                val end = firstFrame + it.toLong() + 1
                Detection(PilotKeywordSets.START, null, id, modelId, epoch, end - 8_000L, end)
            }
        }
        override fun reset(at: FramePos) {}
        override fun setThresholdBoost(delta: Float) {}
        override fun close() {}
    }

    /** Never hears speech; the gate is off in these tests so the engine hears every frame. */
    private class QuietVad : VoiceActivityDetector {
        override val id = "quiet"; override val modelId = "quiet"; override val windowFrames = 512
        override fun accept(pcm: ShortArray, off: Int, frames: Int, firstFrame: FramePos) = emptyList<VadTransition>()
        override fun isSpeech() = false
        override fun reset() {}
        override fun close() {}
    }

    private val engine = RecordingEngine()
    private val listener = RingListener(GatedSpotter(engine, QuietVad(), GateConfig(enabled = false)))
    private fun epoch(i: Int) = AudioEpoch(i, MonoNanos(i.toLong()), 1)
    private val ring = PcmRing(epoch(0), capacityFrames = 1 shl 14)

    private fun write(frames: Int, markAt: Int? = null) =
        ring.write(ShortArray(frames) { if (it == markAt) MARK else 1 })

    /** Fed ranges merged into contiguous runs. */
    private fun runs(): List<LongRange> = engine.fed.fold(mutableListOf()) { acc, r ->
        val last = acc.lastOrNull()
        if (last != null && last.last + 1 == r.first) acc[acc.size - 1] = last.first..r.last else acc += r
        acc
    }

    @Test fun `prepares every pilot set and starts at the ring head, hearing only new audio`() {
        assertEquals(PilotKeywordSets.tuned().map { it.name }, engine.prepared.map { it.name })
        write(3_000) // before listening: never heard
        assertTrue(listener.pump(ring, KeywordSetName.IDLE).isEmpty())
        assertEquals(listOf(Triple("idle", 3_000L, 0)), engine.activations)
        write(2_000)
        listener.pump(ring, KeywordSetName.IDLE)
        write(1_000)
        listener.pump(ring, KeywordSetName.IDLE)
        assertEquals(listOf(3_000L..5_999L), runs())
        assertEquals(3_000L, listener.framesHeard)
    }

    @Test fun `a keyword comes back as a listen event with the frames and epoch it was heard in`() {
        listener.pump(ring, KeywordSetName.IDLE)
        write(4_000, markAt = 2_500)
        val ev = listener.pump(ring, KeywordSetName.IDLE).single()
        val det = assertIs<ListenEvent.Keyword>(ev).detection
        assertEquals(2_501L, det.endFrame.value)
        assertEquals(0, det.epoch)
    }

    @Test fun `a set switch activates at the cursor without hearing anything twice`() {
        listener.pump(ring, KeywordSetName.IDLE)
        write(1_500)
        listener.pump(ring, KeywordSetName.IDLE)
        write(1_000)
        listener.pump(ring, KeywordSetName.RECORDING)
        assertEquals(listOf(Triple("idle", 0L, 0), Triple("recording", 1_500L, 0)), engine.activations)
        assertEquals(listOf(0L..2_499L), runs())
    }

    @Test fun `NONE stops listening and audio meanwhile is never heard`() {
        listener.pump(ring, KeywordSetName.IDLE)
        write(1_000)
        listener.pump(ring, KeywordSetName.IDLE)
        write(5_000)
        assertTrue(listener.pump(ring, KeywordSetName.NONE).isEmpty())
        write(1_000)
        listener.pump(ring, KeywordSetName.IDLE)
        write(500)
        listener.pump(ring, KeywordSetName.IDLE)
        assertEquals(listOf(0L..999L, 7_000L..7_499L), runs())
        assertEquals(Triple("idle", 7_000L, 0), engine.activations.last())
    }

    @Test fun `a new epoch reopens at its head and drops what the old epoch still had`() {
        listener.pump(ring, KeywordSetName.IDLE)
        write(1_000, markAt = 900)
        ring.startEpoch(epoch(1)) // the recorder restarted before this pump
        write(700)
        assertTrue(listener.pump(ring, KeywordSetName.IDLE).isEmpty(), "old epoch's keyword dropped")
        write(300)
        listener.pump(ring, KeywordSetName.IDLE)
        assertEquals(Triple("idle", 700L, 1), engine.activations.last())
        assertEquals(700L..999L, runs().last())
    }

    @Test fun `falling more than the ring behind skips ahead and keeps going`() {
        listener.pump(ring, KeywordSetName.IDLE)
        repeat(5) { write(ring.capacityFrames / 2) } // 2.5 rings unread
        listener.pump(ring, KeywordSetName.IDLE)
        val head = ring.writePos().value
        assertEquals(head - 1, engine.fed.last().last, "caught up to the head")
        assertTrue(engine.fed.first().first > 0, "skipped what was overwritten")
    }

    /** Speech while [speaking]; reports the change at the next block's first frame. */
    private class SwitchVad : VoiceActivityDetector {
        override val id = "switch"; override val modelId = "switch"; override val windowFrames = 512
        var speaking = false
        private var reported = false
        override fun accept(pcm: ShortArray, off: Int, frames: Int, firstFrame: FramePos): List<VadTransition> {
            if (speaking == reported) return emptyList()
            reported = speaking
            return listOf(if (speaking) VadTransition.SpeechStart(firstFrame) else VadTransition.SpeechEnd(firstFrame))
        }
        override fun isSpeech() = speaking
        override fun reset() { reported = false }
        override fun close() {}
    }

    @Test fun `the read-back boost comes off only at a quiet gap, never mid-utterance (T4_4)`() {
        val vad = SwitchVad()
        val l = RingListener(GatedSpotter(engine, vad, GateConfig(hangoverMs = 100)))
        l.pump(ring, KeywordSetName.REVIEW_TTS)
        vad.speaking = true                              // the read-back, then the worker straight after it
        write(4_000); l.pump(ring, KeywordSetName.REVIEW_TTS)
        write(4_000); l.pump(ring, KeywordSetName.REVIEW) // the read-back ended: the gate is still open
        assertEquals(KeywordSetName.REVIEW_TTS, l.activeSet)
        vad.speaking = false
        write(4_000); l.pump(ring, KeywordSetName.REVIEW) // the gate closes after the hangover
        write(640); l.pump(ring, KeywordSetName.REVIEW)
        assertEquals(KeywordSetName.REVIEW, l.activeSet)
        assertEquals(listOf("review_tts", "review"), engine.activations.map { it.first })
        // Leaving review (or any other switch) is immediate.
        vad.speaking = true
        write(640); l.pump(ring, KeywordSetName.REVIEW)
        write(640); l.pump(ring, KeywordSetName.IDLE)
        assertEquals(KeywordSetName.IDLE, l.activeSet)
    }

    @Test fun `refuses keyword sets that miss a listened set`() {
        assertFailsWith<IllegalArgumentException> {
            RingListener(GatedSpotter(RecordingEngine(), QuietVad()), listOf(PilotKeywordSets.IDLE))
        }
    }

    private companion object { const val MARK: Short = 7_777 }
}
