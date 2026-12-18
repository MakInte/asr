package fieldvoice.capture.sdk.runtime

import fieldvoice.capture.sdk.state.EarconKind
import fieldvoice.capture.sdk.state.Effect
import fieldvoice.core.faults.ApproachAlerter
import fieldvoice.core.faults.Position
import fieldvoice.core.faults.WatchedFault

/**
 * The audible approach alert during a shift (plan 14 T6.14, 15 APP-FLT-3). Fed every trail point; keeps the
 * last [TRACK] positions for the heading, reloads the open faults near the worker at most every [reloadMs]
 * (from the server when it answers, from the T6.12 cache when not), and for each fault [ApproachAlerter] reports, plays the warning earcon and says
 * "Downed wire, about 500 feet ahead". One instance per shift, so each fault alerts once per shift.
 * Nothing in quiet mode ([verbose] false); the feedback player also drops it in a call or in the background.
 * Called on one thread; [openFaults] may block (Room), so that thread is never the capture thread.
 */
internal class FaultApproachWatcher(
    private val openFaults: (lat: Double, lon: Double) -> List<WatchedFault>,
    private val cue: (Effect) -> Unit,
    private val verbose: () -> Boolean,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val reloadMs: Long = 5 * 60_000,
    private val alerter: ApproachAlerter = ApproachAlerter(),
    private val log: (String, Map<String, Any?>) -> Unit = { _, _ -> },
) {
    private val track = ArrayDeque<Position>()
    private var faults: List<WatchedFault> = emptyList()
    private var loadedAt: Long? = null

    fun onPoint(lat: Double, lon: Double) {
        val now = nowMs()
        track.addLast(Position(lat, lon, now))
        while (track.size > TRACK) track.removeFirst()
        if (loadedAt == null || now - loadedAt!! >= reloadMs) {
            faults = runCatching { openFaults(lat, lon) }.onFailure { log("fault_watch_load_failed", mapOf("error" to it::class.simpleName)) }
                .getOrDefault(faults)
            loadedAt = now
        }
        if (faults.isEmpty() || !verbose()) return
        for (a in alerter.check(track.toList(), faults)) {
            log("fault_approach_alert", mapOf("distance_m" to a.distanceM.toInt()))
            cue(Effect.Earcon(EarconKind.CAP_WARN))
            cue(Effect.Speak(SPEAK_KEY, mapOf("line" to a.spoken), verboseOnly = true))
        }
    }

    companion object {
        const val TRACK = 20
        const val SPEAK_KEY = "fault_ahead"
    }
}
