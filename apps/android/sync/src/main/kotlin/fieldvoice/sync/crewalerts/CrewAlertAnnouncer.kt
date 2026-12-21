package fieldvoice.sync.crewalerts

import fieldvoice.core.faults.FaultGeo
import fieldvoice.sync.api.CrewAlert
import fieldvoice.sync.api.CrewAlertType
import kotlin.math.roundToInt

/** "Crew alert: road blocked, about 1.2 miles to the north": say [spoken] once, with an earcon first. */
data class CrewAlertAnnouncement(val alertId: String, val spoken: String)

/**
 * Which crew alerts to speak during a shift (plan 14 T6.15): each alert once, never the worker's own (the
 * reporter knows), never one past its expiry by the phone's clock. One instance per shift, like the approach
 * alert, so a new shift hears the alerts still standing once more. Not thread-safe: called on one thread.
 */
class CrewAlertAnnouncer(private val mine: (String) -> Boolean = { false }) {
    private val told = HashSet<String>()

    fun due(alerts: List<CrewAlert>, lat: Double, lon: Double, nowUtcMs: Long): List<CrewAlertAnnouncement> =
        alerts.filter { a ->
            a.id !in told && !mine(a.id) && (CrewAlertRepository.expiresUtcMs(a)?.let { it > nowUtcMs } ?: false)
        }.map { a ->
            told += a.id
            CrewAlertAnnouncement(a.id, spoken(a, lat, lon))
        }

    companion object {
        private val DIRECTIONS = listOf("north", "northeast", "east", "southeast", "south", "southwest", "west", "northwest")

        fun label(type: CrewAlertType): String = when (type) {
            CrewAlertType.ROADBLOCK -> "road blocked"
            CrewAlertType.FLOODING -> "flooding"
        }

        fun spoken(a: CrewAlert, lat: Double, lon: Double): String {
            val d = FaultGeo.distanceM(lat, lon, a.lat, a.lon)
            if (d < 30) return "Crew alert: ${label(a.alertType)}, right here"
            val dir = DIRECTIONS[((FaultGeo.bearingDeg(lat, lon, a.lat, a.lon) / 45.0).roundToInt() % 8 + 8) % 8]
            return "Crew alert: ${label(a.alertType)}, ${FaultGeo.spokenDistance(d)} to the $dir"
        }
    }
}
