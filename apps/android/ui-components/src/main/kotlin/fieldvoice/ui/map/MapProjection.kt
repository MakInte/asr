package fieldvoice.ui.map

import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sinh
import kotlin.math.tan

/**
 * Web Mercator in dp, the way MapLibre Native lays out its world (512 dp per tile at zoom 0), so the
 * geometry drawn over a MapLibre basemap lands where the basemap puts the same coordinates.
 */
data class MapProjection(val center: LatLon, val zoom: Double, val widthDp: Float, val heightDp: Float) {
    private val world = TILE_DP * Math.pow(2.0, zoom)
    private val cx = x(center.lon)
    private val cy = y(center.lat)

    /** [p] in dp from the top-left of the map. */
    fun toDp(p: LatLon): Pair<Float, Float> =
        ((x(p.lon) - cx) * world + widthDp / 2).toFloat() to ((y(p.lat) - cy) * world + heightDp / 2).toFloat()

    fun fromDp(xDp: Float, yDp: Float): LatLon {
        val wx = cx + (xDp - widthDp / 2) / world
        val wy = cy + (yDp - heightDp / 2) / world
        val lon = wx * 360.0 - 180.0
        val lat = Math.toDegrees(atan(sinh(PI * (1 - 2 * wy))))
        return LatLon(lat, lon)
    }

    /** [meters] at latitude [lat] in dp. */
    fun metersToDp(meters: Double, lat: Double): Float =
        (meters / (EARTH_CIRCUMFERENCE_M * cos(Math.toRadians(lat))) * world).toFloat()

    /** The same view at zoom [z] (clamped). */
    fun withZoom(z: Double) = copy(zoom = z.coerceIn(MIN_ZOOM, MAX_ZOOM))

    companion object {
        const val TILE_DP = 512.0
        const val EARTH_CIRCUMFERENCE_M = 40_075_016.686
        const val MIN_ZOOM = 2.0
        const val MAX_ZOOM = 19.0

        /** Never closer than this across the view: a 6 m pin still shows its surroundings. */
        const val MIN_SPAN_M = 120.0

        private fun x(lon: Double) = (lon + 180.0) / 360.0
        private fun y(lat: Double): Double {
            val s = Math.toRadians(lat.coerceIn(-85.0511, 85.0511))
            return (1 - ln(tan(s) + 1 / cos(s)) / PI) / 2
        }

        /** The view that shows every (point, radius m) of [extent] inside [paddingDp]; null when empty. */
        fun fit(extent: List<Pair<LatLon, Double>>, widthDp: Float, heightDp: Float, paddingDp: Float): MapProjection? {
            if (extent.isEmpty() || widthDp <= 0 || heightDp <= 0) return null
            var minX = Double.MAX_VALUE; var maxX = -Double.MAX_VALUE
            var minY = Double.MAX_VALUE; var maxY = -Double.MAX_VALUE
            for ((p, r) in extent) {
                val m = max(r, MIN_SPAN_M / 2)
                // The radius as a fraction of the world at this latitude.
                val d = m / (EARTH_CIRCUMFERENCE_M * cos(Math.toRadians(p.lat)))
                minX = min(minX, x(p.lon) - d); maxX = max(maxX, x(p.lon) + d)
                minY = min(minY, y(p.lat) - d); maxY = max(maxY, y(p.lat) + d)
            }
            val w = (widthDp - 2 * paddingDp).coerceAtLeast(1f)
            val h = (heightDp - 2 * paddingDp).coerceAtLeast(1f)
            val zx = log2(w / ((maxX - minX) * TILE_DP))
            val zy = log2(h / ((maxY - minY) * TILE_DP))
            val zoom = min(zx, zy).coerceIn(MIN_ZOOM, MAX_ZOOM)
            val cxw = (minX + maxX) / 2
            val cyw = (minY + maxY) / 2
            val center = LatLon(Math.toDegrees(atan(sinh(PI * (1 - 2 * cyw)))), cxw * 360.0 - 180.0)
            return MapProjection(center, zoom, widthDp, heightDp)
        }
    }
}

