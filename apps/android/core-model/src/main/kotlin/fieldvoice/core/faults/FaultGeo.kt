package fieldvoice.core.faults

import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** Spherical-earth helpers for faults near the worker (plan 14 T6.12, T6.14). */
object FaultGeo {
    const val EARTH_RADIUS_M = 6_371_008.8
    const val FEET_PER_M = 3.28084
    const val M_PER_MILE = 1609.344

    /** Great-circle distance in metres. */
    fun distanceM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = Math.toRadians(lat1)
        val p2 = Math.toRadians(lat2)
        val dp = p2 - p1
        val dl = Math.toRadians(lon2 - lon1)
        val h = sin(dp / 2).let { it * it } + cos(p1) * cos(p2) * sin(dl / 2).let { it * it }
        return 2 * EARTH_RADIUS_M * asin(min(1.0, sqrt(h)))
    }

    /** Initial bearing from the first point to the second, degrees clockwise from north in [0, 360). */
    fun bearingDeg(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = Math.toRadians(lat1)
        val p2 = Math.toRadians(lat2)
        val dl = Math.toRadians(lon2 - lon1)
        val y = sin(dl) * cos(p2)
        val x = cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dl)
        return (Math.toDegrees(atan2(y, x)) + 360) % 360
    }

    /** The smallest angle between two bearings, in [0, 180]. */
    fun angleBetween(a: Double, b: Double): Double {
        val d = ((a - b) % 360 + 360) % 360
        return if (d > 180) 360 - d else d
    }

    /** Offset of the second point from the first in metres east and north (local flat projection). */
    fun offsetM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Pair<Double, Double> {
        val east = Math.toRadians(lon2 - lon1) * cos(Math.toRadians(lat1)) * EARTH_RADIUS_M
        val north = Math.toRadians(lat2 - lat1) * EARTH_RADIUS_M
        return east to north
    }

    /** "about 500 feet" / "about 1.2 miles", the way the phone says and shows a distance. */
    fun spokenDistance(m: Double): String {
        val feet = m * FEET_PER_M
        return when {
            feet < 1000 -> "about ${(feet / 50).let { kotlin.math.round(it).toInt() * 50 }.coerceAtLeast(50)} feet"
            else -> "about ${"%.1f".format(m / M_PER_MILE)} miles"
        }
    }
}
