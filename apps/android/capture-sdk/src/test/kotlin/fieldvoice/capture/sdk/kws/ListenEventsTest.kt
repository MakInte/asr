package fieldvoice.capture.sdk.kws

import fieldvoice.capture.sdk.state.CaptureEvent
import fieldvoice.capture.sdk.state.CaptureModel
import fieldvoice.capture.sdk.state.CaptureParams
import fieldvoice.capture.sdk.state.CaptureReducer
import fieldvoice.capture.sdk.state.CaptureState
import fieldvoice.capture.sdk.state.EarconKind
import fieldvoice.capture.sdk.state.Effect
import fieldvoice.capture.sdk.state.RecPhase
import fieldvoice.capture.sdk.state.ReducerFixtures
import fieldvoice.core.model.FramePos
import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.session.EndReason
import fieldvoice.core.model.session.Trigger
import fieldvoice.wakeword.api.Detection
import fieldvoice.wakeword.api.GatedSpotter
import fieldvoice.wakeword.api.KWS_SAMPLE_RATE
import fieldvoice.wakeword.api.KeywordSet
import fieldvoice.wakeword.api.ListenEvent
import fieldvoice.wakeword.api.PilotKeywordSets
import fieldvoice.wakeword.api.WakeWordEngine
import fieldvoice.wakeword.sherpa.SileroVad
import fieldvoice.wakeword.sherpa.VadBackend
import org.junit.Test
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The VAD and keyword spotter feeding the reducer (T3.1 → T2.1's rows 21–26): a [GatedSpotter] over
 * [SileroVad] (scripted probabilities instead of the model) and a scripted spotter, its events mapped
 * with [toCaptureEvent] and reduced. Silence after speech brings the 8 s knock; the end phrase plus quiet closes.
 */
class ListenEventsTest {
    /** Loud window = speech. */
    private class LoudnessBackend : VadBackend {
        override fun probability(window: FloatArray) = if (window.map { abs(it) }.average() > 0.05) 0.95f else 0.02f
        override fun reset() {}
        override fun close() {}
    }

    /** Fires the END keyword when it hears a sample of [MARK]. */
    private class MarkSpotter : WakeWordEngine {
        override val id = "mark"; override val modelId = "mark"; override val preferredChunkFrames = 640
        override var activeSet: String? = null
        override fun prepare(sets: List<KeywordSet>) {}
        override fun activate(setName: String, at: FramePos, epoch: Int) { activeSet = setName }
        override fun accept(pcm: ShortArray, off: Int, frames: Int, firstFrame: FramePos): List<Detection> =
            (0 until frames).filter { pcm[off + it] == MARK }.map {
                val end = firstFrame + it.toLong() + 1
                Detection(PilotKeywordSets.STOP_RECORDING, null, id, modelId, 0, end - 16_000L, end)
            }
        override fun reset(at: FramePos) {}
        override fun setThresholdBoost(delta: Float) {}
        override fun close() {}
    }

    private val params = CaptureParams(vad = true)
    private val reducer = CaptureReducer(params, ReducerFixtures.FixedIds())
    private var m = CaptureModel()
    private val effects = ArrayList<Effect>()
    private val spotter = GatedSpotter(MarkSpotter(), SileroVad(LoudnessBackend()))
    private val t0 = MonoNanos(50 * MonoNanos.PER_SECOND)

    private fun reduce(e: CaptureEvent) { val t = reducer.reduce(m, e); m = t.model; effects += t.effects }

    /** Feeds [pcm] in 640-frame blocks from frame [from]; each block's events then a 250 ms-cadence tick, timed on frames. */
    private fun play(pcm: ShortArray, from: Long) {
        var f = 0
        while (f < pcm.size) {
            val n = minOf(640, pcm.size - f)
            val first = FramePos(from + f)
            val end = first + n.toLong()
            val at = t0 + end.value * MonoNanos.PER_SECOND / KWS_SAMPLE_RATE
            spotter.accept(pcm, f, n, first).forEach { reduce(it.toCaptureEvent(at, end)) }
            if (end.value % 4_000 < 640) reduce(CaptureEvent.Tick(at, end))
            f += n
        }
    }

    private fun speech(seconds: Double, markAt: Int? = null) =
        ShortArray((seconds * KWS_SAMPLE_RATE).toInt()) { if (it == markAt) MARK else if (it % 2 == 0) 4_000 else -4_000 }

    private fun startRecording() {
        reduce(CaptureEvent.StartShift(t0, Trigger.APP_BUTTON, true))
        reduce(CaptureEvent.ServiceStarted(t0, true, true))
        reduce(CaptureEvent.AudioStarted(t0, 0))
        reduce(CaptureEvent.RecordNow(t0, Trigger.APP_BUTTON, FramePos(0)))
        assertIs<CaptureState.Recording>(m.state)
        spotter.activate("recording", FramePos(0), 0)
        effects.clear()
    }

    @Test fun `speech then quiet gives the silence knock about 8 s after the speech ended`() {
        startRecording()
        play(speech(2.0), 0)
        assertTrue(m.env.speaking, "VadSpeechStart reached the reducer")
        val quietFrom = 32_000L
        var frame = quietFrom
        while ((m.state as CaptureState.Recording).phase !is RecPhase.SilenceWarned) {
            play(ShortArray(4_000), frame); frame += 4_000
            check(frame < 20 * KWS_SAMPLE_RATE) { "no knock" }
        }
        val knockAfterMs = (frame - quietFrom) * 1000 / KWS_SAMPLE_RATE
        assertTrue(knockAfterMs in 8_000..8_600, "knock ${knockAfterMs} ms after speech ended")
        assertTrue(Effect.Earcon(EarconKind.KNOCK) in effects)
    }

    @Test fun `the end phrase closes once the VAD has heard 700 ms of quiet`() {
        startRecording()
        play(speech(3.0, markAt = 40_000), 0)
        assertIs<RecPhase.EndCandidate>((m.state as CaptureState.Recording).phase)
        play(ShortArray(24_000), 48_000)
        val s = m.state
        assertIs<CaptureState.Closing>(s)
        assertEquals(EndReason.END_PHRASE, s.reason)
    }

    @Test fun `every listen event maps to its capture event`() {
        val at = MonoNanos(1)
        val det = Detection(PilotKeywordSets.START, null, "e", "m", 0, FramePos(1), FramePos(2))
        assertEquals(CaptureEvent.KeywordDetected(at, det, FramePos(9)), ListenEvent.Keyword(det).toCaptureEvent(at, FramePos(9)))
        assertEquals(
            CaptureEvent.VadSpeechStart(at, FramePos(5)),
            ListenEvent.Vad(fieldvoice.wakeword.api.VadTransition.SpeechStart(FramePos(5))).toCaptureEvent(at, FramePos(9)),
        )
        assertEquals(
            CaptureEvent.VadSpeechEnd(at, FramePos(6)),
            ListenEvent.Vad(fieldvoice.wakeword.api.VadTransition.SpeechEnd(FramePos(6))).toCaptureEvent(at, FramePos(9)),
        )
    }

    private companion object { const val MARK: Short = 7_777 }
}
