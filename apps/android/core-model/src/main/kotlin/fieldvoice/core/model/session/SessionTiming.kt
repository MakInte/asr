package fieldvoice.core.model.session

/**
 * When the speaker stopped, on the phone's wall clock (T5.18, 07 §7): the start of the end phrase, or the
 * end of the recording when there is none. The server computes the same value from the same manifest
 * (`fieldvoice_core.session.speech_end_utc_ms`), so the latency each side reports (end of speech → draft
 * report) starts at the same instant.
 *
 * The audio timeline is the clock: `start.frame` is the trigger, read at `createdUtcMs` (to within the few
 * milliseconds the open takes). When the recorder restarted during the Session the two epochs' frames
 * don't compare, and the mono clock span stands in, less the end phrase.
 */
fun SessionManifest.speechEndUtcMs(): Long {
    val rate = audio.sampleRate.toLong()
    val stop = end.speechEndFrame?.let { minOf(it, end.frame) } ?: end.frame
    if (end.epoch == start.epoch) return createdUtcMs + maxOf(0L, stop - start.frame) * 1000 / rate
    val spanMs = maxOf(0L, (end.monoNs - start.monoNs) / 1_000_000)
    val tailMs = maxOf(0L, end.frame - stop) * 1000 / rate
    return createdUtcMs + maxOf(0L, spanMs - tailMs)
}
