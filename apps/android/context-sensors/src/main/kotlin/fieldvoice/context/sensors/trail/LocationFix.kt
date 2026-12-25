package fieldvoice.context.sensors.trail

import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.session.EventBody
import fieldvoice.core.model.session.LocationMode
import fieldvoice.core.model.session.LocationProvider
import fieldvoice.core.model.session.TrailPoint
import fieldvoice.core.model.session.TrailTier

/**
 * One fix as delivered by the platform, before it joins the trail. Pure, so the Android adapter
 * stays a field copy and everything else is JVM-testable.
 *
 * [tMono] is `Location.getElapsedRealtimeNanos()` (the fix time, not the callback time, 08 §5.1)
 * and is only comparable with fixes of the same [boot].
 */
data class LocationFix(
    val tMono: MonoNanos,
    val boot: Int,
    val lat: Double,
    val lon: Double,
    val provider: LocationProvider = LocationProvider.FUSED,
    val accM: Double? = null,
    val altM: Double? = null,
    val vAccM: Double? = null,
    val speedMps: Double? = null,
    val speedAccMps: Double? = null,
    val bearingDeg: Double? = null,
    val bearingAccDeg: Double? = null,
    val fixUtcMs: Long? = null,
    val approximate: Boolean = false,
    val mock: Boolean = false,
    val mode: LocationMode? = null,
) {
    /** A fix the trail can hold: finite coordinates in range, non-negative mono time and boot. */
    val isUsable: Boolean
        get() = tMono.value >= 0 && boot >= 0 &&
            lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0

    /** The wire point, with optional fields cleaned so the line always validates against the schema. */
    internal fun toPoint(cumDistM: Double): TrailPoint = TrailPoint(
        tMonoNs = tMono.value,
        boot = boot,
        tier = TrailTier.RAW,
        lat = lat,
        lon = lon,
        provider = provider,
        accM = accM.nonNegative(),
        altM = altM?.takeIf { it.isFinite() },
        vAccM = vAccM.nonNegative(),
        speedMps = speedMps.nonNegative(),
        speedAccMps = speedAccMps.nonNegative(),
        bearingDeg = bearingDeg?.takeIf { it.isFinite() }?.let { ((it % 360.0) + 360.0) % 360.0 }?.let { if (it >= 360.0) 0.0 else it },
        bearingAccDeg = bearingAccDeg.nonNegative(),
        fixUtcMs = fixUtcMs,
        cumDistM = cumDistM,
        approximate = approximate,
        mock = mock,
        mode = mode,
    )

    private fun Double?.nonNegative(): Double? = this?.takeIf { it.isFinite() && it >= 0.0 }
}

/** The `location` event body for a trail point (08 §5.1: every fix also goes to the open session's log). */
fun TrailPoint.toLocationEvent(): EventBody.Location = EventBody.Location(
    lat = lat, lon = lon, provider = provider,
    accM = accM, altM = altM, vAccM = vAccM,
    speedMps = speedMps, speedAccMps = speedAccMps,
    bearingDeg = bearingDeg, bearingAccDeg = bearingAccDeg,
    fixUtcMs = fixUtcMs, cumDistM = cumDistM,
    approximate = approximate, mock = mock, mode = mode,
)
