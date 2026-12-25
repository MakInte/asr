package fieldvoice.context.sensors.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.os.Build
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.Granularity
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import fieldvoice.context.sensors.trail.LocationFix
import fieldvoice.context.sensors.trail.LocationTrail
import fieldvoice.core.model.MonoClock
import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.session.LocationMode
import fieldvoice.core.model.session.LocationProvider
import fieldvoice.core.model.session.TrailPoint
import java.util.concurrent.Executor

/**
 * Fused location into the [LocationTrail] (08 §5.1). Thin on purpose: it copies each fix into a
 * [LocationFix] and hands it to the pure trail; the trail does the math.
 *
 * Foreground only. The caller starts it with the shift and stops it at shift end; from T1.7 it
 * runs inside the capture FGS (type `location`). There is no background-location permission
 * (10-android-security §0 item 10), so [start] returns false when neither fine nor coarse
 * location is granted.
 *
 * Mock locations are kept and flagged `mock = true`. With only coarse permission, points are
 * flagged `approximate = true`.
 *
 * @param onPoint called on [executor] with every point the trail accepted (to log a `location` event).
 */
class LocationTrailSource(
    private val context: Context,
    private val trail: LocationTrail,
    private val clock: MonoClock,
    private val executor: Executor,
    private val onPoint: (TrailPoint) -> Unit = {},
    private val client: FusedLocationProviderClient = LocationServices.getFusedLocationProviderClient(context),
) {
    @Volatile var mode: LocationMode? = null
        private set
    private var currentFix: CancellationTokenSource? = null

    private val callback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            result.locations.forEach(::onLocation)
        }
    }

    private fun granted(permission: String) =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    val hasPermission: Boolean
        get() = granted(Manifest.permission.ACCESS_FINE_LOCATION) || granted(Manifest.permission.ACCESS_COARSE_LOCATION)

    /** Starts updates in [mode]. False (and nothing started) when location permission is missing. */
    @Synchronized fun start(mode: LocationMode): Boolean {
        if (!hasPermission) return false
        request(mode)
        return true
    }

    /** Switches the request. On entering RECORDING, batched idle fixes are flushed first and a fresh fix is asked for. */
    @Synchronized fun setMode(mode: LocationMode) {
        if (this.mode == null || this.mode == mode) return
        if (!hasPermission) { stop(); return }
        request(mode)
    }

    @Synchronized fun stop() {
        mode = null
        currentFix?.cancel()
        currentFix = null
        client.removeLocationUpdates(callback)
    }

    @SuppressLint("MissingPermission") // checked by every caller via hasPermission
    private fun request(mode: LocationMode) {
        val entering = mode == LocationMode.RECORDING && this.mode != LocationMode.RECORDING
        this.mode = mode
        if (entering) client.flushLocations()
        val spec = LocationRequestSpec.forMode(mode)
        val request = LocationRequest.Builder(spec.priority, spec.intervalMs)
            .setMinUpdateIntervalMillis(spec.minUpdateIntervalMs)
            .setMinUpdateDistanceMeters(spec.minUpdateDistanceM)
            .setMaxUpdateDelayMillis(spec.maxUpdateDelayMs)
            .setWaitForAccurateLocation(false)
            .setGranularity(Granularity.GRANULARITY_PERMISSION_LEVEL)
            .build()
        // Same callback: replaces the previous request.
        client.requestLocationUpdates(request, executor, callback)
        if (entering) {
            currentFix?.cancel()
            val cts = CancellationTokenSource().also { currentFix = it }
            client.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, cts.token)
                .addOnSuccessListener(executor) { it?.let(::onLocation) }
        }
    }

    private val LocationRequestSpec.priority: Int
        get() = if (highAccuracy) Priority.PRIORITY_HIGH_ACCURACY else Priority.PRIORITY_BALANCED_POWER_ACCURACY

    private fun onLocation(l: Location) {
        val m = mode ?: return
        val fix = l.toFix(boot = clock.bootCount(), mode = m, approximate = !granted(Manifest.permission.ACCESS_FINE_LOCATION))
        trail.append(fix)?.let(onPoint)
    }
}

internal fun Location.toFix(boot: Int, mode: LocationMode, approximate: Boolean) = LocationFix(
    tMono = MonoNanos(elapsedRealtimeNanos),
    boot = boot,
    lat = latitude,
    lon = longitude,
    provider = when (provider) {
        "fused" -> LocationProvider.FUSED
        "gps" -> LocationProvider.GPS
        "network" -> LocationProvider.NETWORK
        else -> LocationProvider.UNKNOWN
    },
    accM = if (hasAccuracy()) accuracy.toDouble() else null,
    altM = if (hasAltitude()) altitude else null,
    vAccM = if (hasVerticalAccuracy()) verticalAccuracyMeters.toDouble() else null,
    speedMps = if (hasSpeed()) speed.toDouble() else null,
    speedAccMps = if (hasSpeedAccuracy()) speedAccuracyMetersPerSecond.toDouble() else null,
    bearingDeg = if (hasBearing()) bearing.toDouble() else null,
    bearingAccDeg = if (hasBearingAccuracy()) bearingAccuracyDegrees.toDouble() else null,
    fixUtcMs = time,
    approximate = approximate,
    mock = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) isMock else @Suppress("DEPRECATION") isFromMockProvider,
    mode = mode,
)
