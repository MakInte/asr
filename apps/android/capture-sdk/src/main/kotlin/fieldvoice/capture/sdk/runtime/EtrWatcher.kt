package fieldvoice.capture.sdk.runtime

import fieldvoice.capture.sdk.state.EarconKind
import fieldvoice.capture.sdk.state.Effect
import fieldvoice.core.workorders.EtrReminders
import fieldvoice.core.workorders.EtrTimer

/**
 * The ETR reminders during a shift (plan 14 T6.19, 15 APP-GDE-2): [tick] every [TICK_MS] checks the crew's
 * cached ETRs and, 15 minutes before one and again when it passes, plays the warning earcon and says "ETR in
 * 15 minutes for Wire down, unguarded". The earcon plays in quiet mode too; the line only when [verbose].
 * [refresh] (the server's list, which also fills the cache) runs at the first tick and after a `work_order`
 * event ([onChanged]); between them the cache is enough, so the reminders keep time without signal.
 * One instance per shift. Called on one thread; [refresh] and [timers] may block, so never the capture thread.
 */
internal class EtrWatcher(
    private val refresh: () -> Unit,
    private val timers: () -> List<EtrTimer>,
    private val cue: (Effect) -> Unit,
    private val verbose: () -> Boolean,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val reminders: EtrReminders = EtrReminders(),
    private val log: (String, Map<String, Any?>) -> Unit = { _, _ -> },
) {
    @Volatile private var stale = true

    /** The server said work orders changed (or the event stream restarted): refresh at the next tick. */
    fun onChanged() {
        stale = true
    }

    fun tick() {
        if (stale) {
            stale = false
            runCatching(refresh).onFailure { log("etr_refresh_failed", mapOf("error" to it::class.simpleName)) }
        }
        val due = runCatching { reminders.due(timers(), nowMs()) }
            .onFailure { log("etr_check_failed", mapOf("error" to it::class.simpleName)) }
            .getOrNull().orEmpty()
        for (r in due) {
            log("etr_reminder", mapOf("cue" to r.cue.name))
            cue(Effect.Earcon(EarconKind.CAP_WARN))
            if (verbose()) cue(Effect.Speak(SPEAK_KEY, mapOf("line" to r.spoken), verboseOnly = true))
        }
    }

    companion object {
        const val SPEAK_KEY = "etr_reminder"
        const val TICK_MS = 30_000L
    }
}
