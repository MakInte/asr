package fieldvoice.core.model.drive

/**
 * Whether the vehicle is moving, from the trail's GPS speed (Rscribe T7.6 driving safety): the phone
 * shows no editor while it is, and offers the transcript check by voice or for later instead.
 *
 * Hysteresis, so a red light doesn't flip the screen back and forth:
 * - **moving** on one fix at or above [Params.startMps] (default 4.5 m/s, about 10 mph; a parked
 *   phone's GPS speed jitters well below that);
 * - **parked** again once every fix for [Params.stopMs] (30 s) was at or below [Params.stopMps]
 *   (1.5 m/s, walking pace), or once no fix came for [Params.staleMs] (2 min: the shift ended, the
 *   phone is indoors, or location is off; the check is then offered on screen as usual).
 *
 * Fixes without a speed are ignored. Pure: time comes in with each call (monotonic nanoseconds).
 */
class DriveDetector(private val params: Params = Params()) {
    data class Params(
        val startMps: Double = 4.5,
        val stopMps: Double = 1.5,
        val stopMs: Long = 30_000,
        val staleMs: Long = 120_000,
    ) {
        init {
            require(startMps > stopMps && stopMps >= 0 && stopMs > 0 && staleMs > 0)
        }
    }

    var moving: Boolean = false
        private set

    /** Last fix with a speed, and when the speed last went above [Params.stopMps]. */
    private var lastFixNs: Long? = null
    private var lastFastNs: Long? = null

    /** A fix at [atNs]; returns [moving] after it. */
    fun fix(atNs: Long, speedMps: Double?): Boolean {
        if (speedMps == null || speedMps.isNaN()) return tick(atNs)
        lastFixNs = atNs
        if (speedMps > params.stopMps) lastFastNs = atNs
        if (speedMps >= params.startMps) moving = true
        return tick(atNs)
    }

    /** The clock moved on; returns [moving]. */
    fun tick(atNs: Long): Boolean {
        if (!moving) return false
        val fix = lastFixNs
        val fast = lastFastNs
        when {
            fix == null || atNs - fix >= params.staleMs * NS_PER_MS -> moving = false
            fast == null || atNs - fast >= params.stopMs * NS_PER_MS -> moving = false
        }
        return moving
    }

    private companion object {
        const val NS_PER_MS = 1_000_000L
    }
}
