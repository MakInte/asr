package fieldvoice.core.audio

/**
 * Pre-roll: how much idle audio from before a Session's start frame may be kept (10 SEC-02, 12 R1).
 *
 * The cap is compiled in. Requests above it are **clamped**, never honoured and never an error, so a
 * bad `ToolConfig.preroll_ms` can't stop a recording from starting; config validation (0–2000) is
 * where an out-of-range value is reported.
 */
object PreRoll {
    /** Hard cap on persisted pre-roll. Raising it is a security review item (ADR-0002). */
    const val MAX_PRE_ROLL_MS: Int = 2_000

    /** Default pre-roll: the wake phrase plus a short guard. */
    const val DEFAULT_PRE_ROLL_MS: Int = 500

    /** [requestedMs] clamped to `0..MAX_PRE_ROLL_MS`. */
    fun clampMs(requestedMs: Int): Int = requestedMs.coerceIn(0, MAX_PRE_ROLL_MS)

    /** Frames of pre-roll for [requestedMs] at [sampleRate], after clamping. */
    fun frames(requestedMs: Int, sampleRate: Int = PcmRing.SAMPLE_RATE): Int =
        (clampMs(requestedMs).toLong() * sampleRate / 1_000).toInt()
}
