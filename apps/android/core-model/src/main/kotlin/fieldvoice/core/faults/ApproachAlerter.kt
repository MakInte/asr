package fieldvoice.core.faults

/** A fault the alerter watches for: open faults only (plan 14 T6.14). [label] is what the phone says, e.g. "Downed wire". */
data class WatchedFault(val id: String, val lat: Double, val lon: Double, val label: String)

/** One position of the worker, oldest first. */
data class Position(val lat: Double, val lon: Double, val utcMs: Long)

/** "Downed wire, about 500 feet ahead": say [spoken] once, with an earcon first. */
data class ApproachAlert(val faultId: String, val distanceM: Double, val spoken: String)

/**
 * The audible approach alert (plan 14 T6.14, 15 APP-FLT-3). While a shift is on, the worker is alerted when
 * they come within [radiusM] (500 ft by default) of an open fault that is **ahead** of them: within
 * [aheadDeg] of their heading, which comes from their last [headingMinM] or more of travel. Standing still,
 * there is no heading, and only a fault within [closeM] alerts. Each fault alerts at most once per shift
 * ([reset] at shift start). Pure: the caller feeds positions and the open faults, and speaks the result.
 */
class ApproachAlerter(
    private val radiusM: Double = 500 / FaultGeo.FEET_PER_M,
    private val aheadDeg: Double = 60.0,
    private val headingMinM: Double = 15.0,
    private val closeM: Double = 100 / FaultGeo.FEET_PER_M,
) {
    private val alerted = HashSet<String>()

    /** A new shift: every fault may alert again. */
    fun reset() = alerted.clear()

    /** The alerts for the newest position in [track] (oldest first), nearest first; each fault once per shift. */
    fun check(track: List<Position>, faults: List<WatchedFault>): List<ApproachAlert> {
        val here = track.lastOrNull() ?: return emptyList()
        val heading = heading(track)
        val due = faults.asSequence()
            .filter { it.id !in alerted }
            .map { it to FaultGeo.distanceM(here.lat, here.lon, it.lat, it.lon) }
            .filter { (f, d) ->
                d <= radiusM && (
                    d <= closeM ||
                        heading != null && FaultGeo.angleBetween(heading, FaultGeo.bearingDeg(here.lat, here.lon, f.lat, f.lon)) <= aheadDeg
                    )
            }
            .sortedBy { it.second }
            .toList()
        due.forEach { alerted += it.first.id }
        return due.map { (f, d) -> ApproachAlert(f.id, d, "${f.label}, ${FaultGeo.spokenDistance(d)} ${if (d <= closeM) "away" else "ahead"}") }
    }

    /** The direction of travel over the last [headingMinM] metres, or null when the worker hasn't moved that far. */
    private fun heading(track: List<Position>): Double? {
        val here = track.last()
        for (i in track.indices.reversed().drop(1)) {
            val p = track[i]
            if (FaultGeo.distanceM(p.lat, p.lon, here.lat, here.lon) >= headingMinM) {
                return FaultGeo.bearingDeg(p.lat, p.lon, here.lat, here.lon)
            }
        }
        return null
    }
}
