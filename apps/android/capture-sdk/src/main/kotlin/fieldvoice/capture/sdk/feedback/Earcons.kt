package fieldvoice.capture.sdk.feedback

import fieldvoice.capture.sdk.state.EarconKind
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * The earcon set (04 §1.2), synthesised rather than shipped as audio files, so each cue's pitch contour
 * is data a test can read.
 *
 * Design rules from 04 §1.2:
 * - each earcon is at most [MAX_LENGTH_MS];
 * - earcons differ by **contour** (the direction of each step, glides, note count, chords), not only by
 *   pitch, so they survive cheap earbuds and wind ([Spec.contour] is unique per kind);
 * - one timbre family ([Timbre.BELL]) for the brand, a different one ([Timbre.BUZZ]) for errors;
 *   [Timbre.KNOCK] is the percussive "knock"/"thunk".
 */
object Earcons {
    const val MAX_LENGTH_MS = 400
    const val SAMPLE_RATE_HZ = 48_000

    /** Peak sample at level 1.0: some headroom under full scale. */
    private const val PEAK = 0.9 * Short.MAX_VALUE

    enum class Timbre { BELL, BUZZ, KNOCK }

    /**
     * One note: [hz] (several = a chord) from [startMs] for [durMs]; [glideToRatio] bends the pitch
     * linearly to `hz × ratio` by the note's end (1.0 = steady).
     */
    data class Tone(val hz: List<Double>, val startMs: Int, val durMs: Int, val glideToRatio: Double = 1.0) {
        constructor(hz: Double, startMs: Int, durMs: Int, glideToRatio: Double = 1.0) : this(listOf(hz), startMs, durMs, glideToRatio)
        val endMs: Int get() = startMs + durMs
    }

    data class Spec(val kind: EarconKind, val timbre: Timbre, val level: Double, val tones: List<Tone>) {
        val lengthMs: Int get() = tones.maxOf { it.endMs }

        /**
         * What a listener tells apart (04 §1.2: contour, not pitch): the timbre, the direction of each step
         * between successive notes, each note's glide direction and the chord size.
         */
        val contour: String
            get() {
                val steps = tones.zipWithNext { a, b -> sign(b.hz.min() - a.hz.min()) }.joinToString("")
                val glides = tones.joinToString("") { sign(it.glideToRatio - 1.0) }
                return "$timbre n=${tones.size} steps=$steps glides=$glides chord=${tones.maxOf { it.hz.size }}"
            }

        private fun sign(d: Double) = when {
            d > 1e-9 -> "+"
            d < -1e-9 -> "-"
            else -> "0"
        }
    }

    // Equal-tempered pitches.
    private const val F3 = 174.61
    private const val A3 = 220.0
    private const val G4 = 392.0
    private const val C5 = 523.25
    private const val E5 = 659.25
    private const val G5 = 783.99
    private const val A5 = 880.0
    private const val C6 = 1046.5

    fun spec(kind: EarconKind): Spec = when (kind) {
        // Soft two-note rise.
        EarconKind.ARMED -> Spec(kind, Timbre.BELL, 0.55, listOf(Tone(G4, 0, 120), Tone(C5, 140, 180)))
        // Rising 3-note chirp C-E-G.
        EarconKind.WAKE -> Spec(kind, Timbre.BELL, 0.85, listOf(Tone(C5, 0, 90), Tone(E5, 100, 90), Tone(G5, 200, 160)))
        // Two soft knocks.
        EarconKind.KNOCK -> Spec(kind, Timbre.KNOCK, 0.7, listOf(Tone(200.0, 0, 90), Tone(200.0, 180, 90)))
        // Cap minus 30 s (04 §1.5): three quick repeats.
        EarconKind.CAP_WARN -> Spec(kind, Timbre.BELL, 0.7, listOf(Tone(E5, 0, 80), Tone(E5, 130, 80), Tone(E5, 260, 80)))
        // Falling 3-note G-E-C.
        EarconKind.STOP -> Spec(kind, Timbre.BELL, 0.85, listOf(Tone(G5, 0, 90), Tone(E5, 100, 90), Tone(C5, 200, 160)))
        // Brief bright "ding".
        EarconKind.SAVED -> Spec(kind, Timbre.BELL, 0.6, listOf(Tone(C6, 0, 220)))
        // Muted "thunk".
        EarconKind.QUEUED_OFFLINE -> Spec(kind, Timbre.KNOCK, 0.55, listOf(Tone(150.0, 0, 160)))
        // Low, buzzy two-note fall, different timbre.
        EarconKind.ERROR -> Spec(kind, Timbre.BUZZ, 0.6, listOf(Tone(A3, 0, 150), Tone(F3, 170, 170)))
        // Descending two-note.
        EarconKind.PAUSED -> Spec(kind, Timbre.BELL, 0.6, listOf(Tone(E5, 0, 130), Tone(C5, 150, 180)))
        // Up, then the same note again: "back on".
        EarconKind.RESUMED -> Spec(kind, Timbre.BELL, 0.6, listOf(Tone(C5, 0, 90), Tone(G5, 110, 90), Tone(G5, 220, 150)))
        // One falling sweep: "thrown away" (undo for 24 h).
        EarconKind.DISCARDED -> Spec(kind, Timbre.BELL, 0.6, listOf(Tone(A5, 0, 300, glideToRatio = 0.5)))
        // Question-shaped: low then high, the second bending up.
        EarconKind.QUESTION -> Spec(kind, Timbre.BELL, 0.7, listOf(Tone(C5, 0, 120), Tone(G5, 150, 200, glideToRatio = 1.12)))
        // Warm single chord.
        EarconKind.CONFIRMED -> Spec(kind, Timbre.BELL, 0.7, listOf(Tone(listOf(C5, E5, G5), 0, 320)))
        // Subtle: two quiet taps on one note ("manager acknowledged", 04 §2).
        EarconKind.ACK -> Spec(kind, Timbre.BELL, 0.35, listOf(Tone(E5, 0, 70), Tone(E5, 110, 110)))
        // Listening off: a fall that keeps sinking.
        EarconKind.OFF -> Spec(kind, Timbre.BELL, 0.6, listOf(Tone(G5, 0, 130), Tone(C5, 150, 230, glideToRatio = 0.75)))
    }

    /**
     * 16-bit mono PCM at [sampleRate], with [leadSilenceMs] of silence first (04 §1.2: ~300 ms when SCO
     * has just opened, so the start isn't clipped).
     */
    fun render(kind: EarconKind, sampleRate: Int = SAMPLE_RATE_HZ, leadSilenceMs: Int = 0): ShortArray {
        require(leadSilenceMs >= 0) { "leadSilenceMs < 0" }
        val s = spec(kind)
        val lead = leadSilenceMs.toLong() * sampleRate / 1000
        val body = DoubleArray((s.lengthMs.toLong() * sampleRate / 1000).toInt())
        for (t in s.tones) addTone(body, t, s.timbre, sampleRate)
        val peak = body.maxOf { abs(it) }.takeIf { it > 0 } ?: 1.0
        val gain = s.level * PEAK / peak
        val out = ShortArray((lead + body.size).toInt())
        for (i in body.indices) out[(lead + i).toInt()] = (body[i] * gain).roundToInt().toShort()
        return out
    }

    private fun addTone(out: DoubleArray, t: Tone, timbre: Timbre, sr: Int) {
        val start = t.startMs * sr / 1000
        val n = min(t.durMs * sr / 1000, out.size - start)
        val attack = max(1, sr * ATTACK_MS / 1000)
        val release = max(1, sr * RELEASE_MS / 1000)
        val partials = when (timbre) {
            Timbre.BELL -> listOf(1.0 to 1.0, 2.0 to 0.3, 3.0 to 0.1)
            // Odd harmonics: square-ish, "buzzy".
            Timbre.BUZZ -> listOf(1.0 to 1.0, 3.0 to 1 / 3.0, 5.0 to 1 / 5.0, 7.0 to 1 / 7.0)
            // A low body plus an inharmonic click.
            Timbre.KNOCK -> listOf(1.0 to 1.0, 2.76 to 0.4)
        }
        val decaySamples = when (timbre) {
            Timbre.BELL -> n * 0.6
            Timbre.BUZZ -> Double.POSITIVE_INFINITY
            Timbre.KNOCK -> sr * 0.025
        }
        for (f0 in t.hz) {
            var phase = 0.0
            for (i in 0 until n) {
                val f = f0 * (1.0 + (t.glideToRatio - 1.0) * i / n)
                phase += 2 * PI * f / sr
                var env = exp(-i / decaySamples)
                if (i < attack) env *= i.toDouble() / attack
                if (i >= n - release) env *= (n - 1 - i).toDouble() / release
                var v = 0.0
                for ((h, a) in partials) v += a * sin(phase * h)
                out[start + i] += env * v
            }
        }
    }

    private const val ATTACK_MS = 5
    private const val RELEASE_MS = 12
}
