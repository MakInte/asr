package fieldvoice.context.sensors.location

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource

/** Where the phone is, once: for "faults near me" and filing a fault (plan 14 T6.12). */
data class LatLon(val lat: Double, val lon: Double, val accM: Double?)

/**
 * One fresh fix from fused location, outside the shift's trail (which runs only inside the capture service).
 * [onResult] gets null without location permission or when no fix comes. Returns a cancel function.
 */
object CurrentLocation {
    fun request(context: Context, onResult: (LatLon?) -> Unit): () -> Unit {
        val fine = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) {
            onResult(null)
            return {}
        }
        val token = CancellationTokenSource()
        val priority = if (fine) Priority.PRIORITY_HIGH_ACCURACY else Priority.PRIORITY_BALANCED_POWER_ACCURACY
        try {
            LocationServices.getFusedLocationProviderClient(context).getCurrentLocation(priority, token.token)
                .addOnSuccessListener { l -> onResult(l?.let { LatLon(it.latitude, it.longitude, if (it.hasAccuracy()) it.accuracy.toDouble() else null) }) }
                .addOnFailureListener { onResult(null) }
        } catch (_: SecurityException) {
            onResult(null)
        }
        return { token.cancel() }
    }
}
