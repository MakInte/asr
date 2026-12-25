package fieldvoice.capture.sdk.runtime

import fieldvoice.capture.sdk.state.Effect
import fieldvoice.sync.briefing.BriefingSpeech
import fieldvoice.sync.briefing.DayBriefing

/**
 * The pre-job briefing at shift start (plan 14 T6.35, X12): once per shift, at the first trail point (or after
 * [NO_FIX_WAIT_MS] without one, around the crew's work alone), [load] fetches the briefing, which also keeps it
 * for the briefing screen, and the phone says it line by line. Spoken only when [verbose], like every other
 * non-urgent line: in quiet mode the briefing is on the screen. A briefing kept from more than [STALE_MS] ago
 * isn't said: yesterday's faults would mislead. Read-only; it never starts capture.
 * Called on one thread; [load] may block, so never the capture thread.
 */
internal class BriefingWatcher(
    private val load: (lat: Double?, lon: Double?) -> DayBriefing,
    private val cue: (Effect) -> Unit,
    private val verbose: () -> Boolean,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val log: (String, Map<String, Any?>) -> Unit = { _, _ -> },
) {
    private val startedMs = nowMs()
    @Volatile private var done = false

    fun onPoint(lat: Double, lon: Double) {
        if (!done) brief(lat, lon)
    }

    /** Called on the shift's regular tick: without a fix, brief around the crew's work alone. */
    fun tick() {
        if (!done && nowMs() - startedMs >= NO_FIX_WAIT_MS) brief(null, null)
    }

    private fun brief(lat: Double?, lon: Double?) {
        done = true
        val day = runCatching { load(lat, lon) }
            .onFailure { log("briefing_load_failed", mapOf("error" to it::class.simpleName)) }
            .getOrNull() ?: return
        val b = day.briefing
        val recent = day.fetchedUtcMs?.let { nowMs() - it <= STALE_MS } == true
        log("briefing_loaded", mapOf("fresh" to day.fresh, "said" to (b != null && recent && verbose()), "no_work_area" to day.noWorkArea))
        if (b == null || !recent || !verbose()) return
        BriefingSpeech.lines(b).forEach { cue(Effect.Speak(SPEAK_KEY, mapOf("line" to it), verboseOnly = true)) }
    }

    companion object {
        const val SPEAK_KEY = "briefing"
        const val NO_FIX_WAIT_MS = 90_000L
        const val STALE_MS = 12 * 60 * 60_000L
    }
}
