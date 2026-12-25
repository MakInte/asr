package fieldvoice.core.audio

/**
 * Heuristic for the system mic toggle (F3, 08 §2.5 E2): a run of at least [thresholdFrames] samples
 * that are **exactly** zero. A real mic on `VOICE_RECOGNITION` practically never produces that; quiet
 * audio still has ±1 LSB of noise and never triggers.
 *
 * Runs while [process] is told `suppressed` (a call owns the mic, or the platform already reports
 * client silencing) don't count: an active run ends there and the count restarts after.
 *
 * Capture thread only. No allocation: results go to [listener].
 */
class ZeroRunDetector(val thresholdFrames: Long, private val listener: Listener) {
    init { require(thresholdFrames > 0) }

    interface Listener {
        /** A run starting at [startFrame] reached the threshold at frame [atFrame] (exclusive). */
        fun onZeroRunStarted(startFrame: Long, atFrame: Long)
        /** The run from [startFrame] ended at [endFrame] (first non-zero frame, exclusive end). */
        fun onZeroRunEnded(startFrame: Long, endFrame: Long)
    }

    /** First frame of the current zero run, or -1. */
    var runStart: Long = -1L
        private set

    /** True once the current run has been reported. */
    var active: Boolean = false
        private set

    /** Feeds frames [off, off+len) of [buf]; the first is frame [startFrame] of the epoch. */
    fun process(buf: ShortArray, off: Int, len: Int, startFrame: Long, suppressed: Boolean = false) {
        if (suppressed) {
            end(startFrame)
            return
        }
        for (i in 0 until len) {
            val f = startFrame + i
            if (buf[off + i].toInt() == 0) {
                if (runStart < 0) runStart = f
                if (!active && f + 1 - runStart >= thresholdFrames) {
                    active = true
                    listener.onZeroRunStarted(runStart, f + 1)
                }
            } else if (runStart >= 0) {
                end(f)
            }
        }
    }

    /** Ends any run at [frame] (epoch end, suppression). */
    fun end(frame: Long) {
        if (active) listener.onZeroRunEnded(runStart, frame)
        active = false
        runStart = -1L
    }

    /** Forgets the run without reporting (new epoch, positions restart). */
    fun reset() {
        active = false
        runStart = -1L
    }

    companion object {
        const val DEFAULT_THRESHOLD_MS = 3_000

        fun framesFor(ms: Int, sampleRate: Int = PcmRing.SAMPLE_RATE): Long = ms.toLong() * sampleRate / 1000
    }
}
