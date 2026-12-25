package fieldvoice.wakeword.sherpa

import fieldvoice.core.model.FramePos
import fieldvoice.wakeword.api.Detection
import fieldvoice.wakeword.api.GatedSpotter
import fieldvoice.wakeword.api.KWS_SAMPLE_RATE
import fieldvoice.wakeword.api.KeywordSet
import fieldvoice.wakeword.api.ListenEvent

/** The host replays' plumbing (HostReplayTest, WakePhraseEvalTest): clips laid out in time and fed as capture would. */
object Replay {
    class Utterance(val speechStart: Long, val speechEnd: Long)
    class Run(val detections: List<Detection>, val utterances: List<Utterance>, val frames: Long, val spotterFrames: Long)

    /**
     * Concatenates [clips] with random floor gaps in [lo, hi] s and feeds 640-frame blocks, as capture would. Under it
     * all: a gaussian floor (sigma 30 LSB), plus [bed] of the run's length when given (cab noise, say), so the gate
     * and the spotter hear it between the clips too. Speech bounds are the clean clips'.
     */
    fun run(
        spotter: GatedSpotter, set: KeywordSet, clips: List<ShortArray>, rnd: java.util.Random, lo: Double, hi: Double,
        bed: ((Int) -> ShortArray)? = null,
    ): Run {
        val gaps = IntArray(clips.size + 1) { ((lo + rnd.nextDouble() * (hi - lo)) * KWS_SAMPLE_RATE).toInt() }
        gaps[clips.size] = maxOf(gaps[clips.size], KWS_SAMPLE_RATE) // let the last clip finish decoding
        val total = clips.sumOf { it.size } + gaps.sum()
        val audio = ShortArray(total)
        val utterances = ArrayList<Utterance>()
        var at = gaps[0]
        clips.forEachIndexed { i, c ->
            c.copyInto(audio, at)
            val (s, e) = HostAudio.speechBounds(c)
            utterances += Utterance(at + s.toLong(), at + e.toLong())
            at += c.size + gaps[i + 1]
        }
        val floor = HostAudio.whiteNoise(total / KWS_SAMPLE_RATE.toDouble() + 1, 30.0, rnd)
        val under = bed?.invoke(total)
        for (i in audio.indices) {
            audio[i] = (audio[i] + floor[i] + (under?.get(i)?.toInt() ?: 0)).coerceIn(-32_768, 32_767).toShort()
        }

        val frames0 = spotter.spotterFrames
        spotter.reset(FramePos(0))
        spotter.activate(set.name, FramePos(0), epoch = 0)
        val out = ArrayList<Detection>()
        var f = 0
        while (f < total) {
            val n = minOf(640, total - f)
            spotter.accept(audio, f, n, FramePos(f.toLong())).forEach { if (it is ListenEvent.Keyword) out += it.detection }
            f += n
        }
        return Run(out, utterances, total.toLong(), spotter.spotterFrames - frames0)
    }
}
