package fieldvoice.capture.sdk.runtime

import fieldvoice.capture.sdk.state.EarconKind
import fieldvoice.capture.sdk.state.Effect
import fieldvoice.sync.api.CrewAlert
import fieldvoice.sync.crewalerts.CrewAlertAnnouncer

/**
 * Alerts from other crews during a shift (plan 14 T6.15, 15 APP-ALR-2). The server pushes a content-free
 * `crew_alert` event to the devices near a new roadblock or flooding; on it ([onChanged]) the watcher fetches
 * the alerts near the worker's last trail point and, for each one [CrewAlertAnnouncer] hasn't said yet,
 * plays the warning earcon and says "Crew alert: road blocked, about 1.2 miles to the north". The earcon
 * plays in quiet mode too (the server sends these as "look now"); the line only when [verbose].
 * The alerts standing when the shift starts are said once at its first trail point. One instance per shift.
 * Called on one thread; [load] may block (network, Room), so that thread is never the capture thread.
 */
internal class CrewAlertWatcher(
    private val load: (lat: Double, lon: Double) -> List<CrewAlert>,
    private val cue: (Effect) -> Unit,
    private val verbose: () -> Boolean,
    mine: (String) -> Boolean = { false },
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val log: (String, Map<String, Any?>) -> Unit = { _, _ -> },
) {
    private val announcer = CrewAlertAnnouncer(mine)
    private var at: Pair<Double, Double>? = null
    private var pending = true

    fun onPoint(lat: Double, lon: Double) {
        at = lat to lon
        if (pending) check()
    }

    /** The server said crew alerts changed (or the event stream restarted). */
    fun onChanged() {
        pending = true
        if (at != null) check()
    }

    private fun check() {
        val (lat, lon) = at ?: return
        pending = false
        val alerts = runCatching { load(lat, lon) }
            .onFailure { log("crew_alert_load_failed", mapOf("error" to it::class.simpleName)) }
            .getOrNull() ?: return
        val due = announcer.due(alerts, lat, lon, nowMs())
        if (due.isEmpty()) return
        log("crew_alert_announced", mapOf("count" to due.size))
        cue(Effect.Earcon(EarconKind.CAP_WARN))
        if (!verbose()) return
        due.forEach { cue(Effect.Speak(SPEAK_KEY, mapOf("line" to it.spoken), verboseOnly = true)) }
    }

    companion object {
        const val SPEAK_KEY = "crew_alert"
    }
}
