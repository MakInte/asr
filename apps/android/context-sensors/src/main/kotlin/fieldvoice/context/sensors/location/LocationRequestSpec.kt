package fieldvoice.context.sensors.location

import fieldvoice.core.model.session.LocationMode

/**
 * The fused-location request for a sensing mode (08 §5.1), as plain data so the table is testable
 * without Play services.
 */
data class LocationRequestSpec(
    val highAccuracy: Boolean,
    val intervalMs: Long,
    val minUpdateIntervalMs: Long,
    val minUpdateDistanceM: Float,
    /** Batching: how long fixes may be held before delivery. 0 = deliver each fix at once. */
    val maxUpdateDelayMs: Long,
) {
    companion object {
        /** Balanced power, a fix every 30 s (at most every 10 s), batched up to 2 min. */
        val IDLE = LocationRequestSpec(
            highAccuracy = false, intervalMs = 30_000, minUpdateIntervalMs = 10_000,
            minUpdateDistanceM = 0f, maxUpdateDelayMs = 120_000,
        )

        /** High accuracy at 1 Hz, no batching. */
        val RECORDING = LocationRequestSpec(
            highAccuracy = true, intervalMs = 1_000, minUpdateIntervalMs = 1_000,
            minUpdateDistanceM = 0f, maxUpdateDelayMs = 0,
        )

        fun forMode(mode: LocationMode): LocationRequestSpec = when (mode) {
            LocationMode.IDLE -> IDLE
            LocationMode.RECORDING -> RECORDING
        }
    }
}
