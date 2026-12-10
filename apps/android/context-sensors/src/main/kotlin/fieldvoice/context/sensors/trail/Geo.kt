package fieldvoice.context.sensors.trail

import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** Spherical-earth geometry for the trail. Good to well under a metre over trail-sized distances. */
internal object Geo {
    /** IUGG mean earth radius. */
    const val EARTH_RADIUS_M = 6_371_008.8

    /** Great-circle distance in metres. */
    fun haversineM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = Math.toRadians(lat1)
        val p2 = Math.toRadians(lat2)
        val dp = p2 - p1
        val dl = Math.toRadians(lon2 - lon1)
        val h = sin(dp / 2).let { it * it } + cos(p1) * cos(p2) * sin(dl / 2).let { it * it }
        return 2 * EARTH_RADIUS_M * asin(min(1.0, sqrt(h)))
    }

    /**
     * Distance in metres from P to the segment A–B, on a local equirectangular projection centred
     * on A. Used only for Douglas–Peucker, where segments are short (seconds to minutes of travel).
     */
    fun pointToSegmentM(
        pLat: Double, pLon: Double,
        aLat: Double, aLon: Double,
        bLat: Double, bLon: Double,
    ): Double {
        val k = cos(Math.toRadians(aLat))
        fun x(lon: Double) = Math.toRadians(wrapLon(lon - aLon)) * k * EARTH_RADIUS_M
        fun y(lat: Double) = Math.toRadians(lat - aLat) * EARTH_RADIUS_M
        val bx = x(bLon); val by = y(bLat)
        val px = x(pLon); val py = y(pLat)
        val len2 = bx * bx + by * by
        if (len2 == 0.0) return hypot(px, py)
        val t = ((px * bx + py * by) / len2).coerceIn(0.0, 1.0)
        return hypot(px - t * bx, py - t * by)
    }

    private fun wrapLon(d: Double): Double = when {
        d > 180 -> d - 360
        d < -180 -> d + 360
        else -> d
    }
}

/**
 * Douglas–Peucker on a polyline. Returns which indices to keep; the first and last are always
 * kept. Iterative, so a long recording run cannot overflow the stack.
 */
internal fun douglasPeucker(lat: DoubleArray, lon: DoubleArray, epsilonM: Double): BooleanArray {
    val n = lat.size
    require(lon.size == n)
    val keep = BooleanArray(n)
    if (n == 0) return keep
    keep[0] = true
    keep[n - 1] = true
    val stack = ArrayDeque<Pair<Int, Int>>()
    stack.addLast(0 to n - 1)
    while (stack.isNotEmpty()) {
        val (a, b) = stack.removeLast()
        if (b - a < 2) continue
        var maxD = -1.0
        var idx = -1
        for (i in a + 1 until b) {
            val d = Geo.pointToSegmentM(lat[i], lon[i], lat[a], lon[a], lat[b], lon[b])
            if (d > maxD) { maxD = d; idx = i }
        }
        if (maxD > epsilonM) {
            keep[idx] = true
            stack.addLast(a to idx)
            stack.addLast(idx to b)
        }
    }
    return keep
}
