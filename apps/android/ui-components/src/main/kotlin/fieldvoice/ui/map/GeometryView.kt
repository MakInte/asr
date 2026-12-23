package fieldvoice.ui.map

import fieldvoice.core.model.review.GeoPolygon
import fieldvoice.core.model.review.GeoVerdict
import fieldvoice.core.model.review.ReportLocation
import fieldvoice.core.model.session.TrailPoint
import java.util.Locale
import kotlin.math.roundToInt

data class LatLon(val lat: Double, val lon: Double)

/** 04 §3.3 rule 3: pins mean certain; the marker loses solidity as precision drops, and a cloud has none. */
enum class MarkerStyle { SOLID, HOLLOW, APPROX, NONE }

/** A fuzzy area (rule 2: no crisp outline): densest at [center], fading out to [radiusM]; [level] 68 or 95. */
data class FuzzyCircle(val center: LatLon, val radiusM: Double, val level: Int)

/**
 * A cloud's region as the server drew it (T7.29): a band along the road, or a ring when the direction is
 * unknown. [rings] are closed outlines, the first the outside, any others holes; [level] 68 or 95.
 */
data class FuzzyRegion(val rings: List<List<LatLon>>, val level: Int)

/** "Behind me" while driving (04 §3.2): the stretch of road, densest at [peak], fading toward the ends. */
data class Corridor(val line: List<LatLon>, val peak: LatLon?)

/** A ghost pin of a multi-modal answer, labelled A, B… (04 §3.2 last row). */
data class Candidate(val label: String, val at: LatLon)

/**
 * What the map draws for one report's location (04 §3.3): the best estimate (a marker), the extent
 * (fuzzy fills, a corridor, a cloud) and the confidence as text, encoded separately. Pure: built from
 * the report's [ReportLocation] and the worker's track, rendered by [GeometryMap].
 *
 * [radiusLabel]: rule 1, the number always printed ("±20 ft"); [accessibility]: rule 7, the same as a
 * sentence. [needsLocation]: the unresolved case's "Location unclear, tap to set" (never a pin).
 */
data class GeometryView(
    val verdict: GeoVerdict?,
    val marker: LatLon?,
    val markerStyle: MarkerStyle,
    val fuzzy: List<FuzzyCircle>,
    val regions: List<FuzzyRegion>,
    val corridor: Corridor?,
    val candidates: List<Candidate>,
    val track: List<LatLon>,
    val userSet: Boolean,
    val radiusLabel: String?,
    val explanation: String?,
    val needsLocation: Boolean,
    val accessibility: String,
) {
    /** Everything drawn, for fitting the camera (the 95 % extent included); empty when there is nothing to place. */
    fun extent(): List<Pair<LatLon, Double>> =
        fuzzy.map { it.center to it.radiusM } +
            regions.flatMap { r -> r.rings.firstOrNull().orEmpty().map { it to 0.0 } } +
            listOfNotNull(marker).map { it to 0.0 } +
            corridor?.line.orEmpty().map { it to 0.0 } +
            candidates.map { it.at to 0.0 } +
            track.map { it to 0.0 }

    /** Where to start the pin editor: the estimate, else the first candidate, else where the worker was. */
    val anchor: LatLon? get() = marker ?: corridor?.peak ?: candidates.firstOrNull()?.at ?: track.lastOrNull()

    companion object {
        /** Up to this 68 % radius a pin is solid; up to [HOLLOW_MAX_M] hollow; beyond, "approx." */
        const val SOLID_MAX_M = 25.0
        const val HOLLOW_MAX_M = 150.0

        /** An unresolved location around the worker's last position (04 §3.2: a large cloud, never a pin). */
        const val UNRESOLVED_RADIUS_M = 800.0

        fun of(loc: ReportLocation?, track: List<TrailPoint>, userSet: Boolean): GeometryView {
            val path = track.map { LatLon(it.lat, it.lon) }
            val point = loc?.point?.coordinates?.toLatLon()
            val r68 = loc?.radius68M
            val r95 = loc?.radius95M
            val verdict = loc?.verdict
            val fuzzy = mutableListOf<FuzzyCircle>()
            val regions = mutableListOf<FuzzyRegion>()
            var marker: LatLon? = null
            var style = MarkerStyle.NONE
            var corridor: Corridor? = null
            var candidates = emptyList<Candidate>()
            var needs = false
            when (verdict) {
                GeoVerdict.PIN -> {
                    marker = point
                    style = when {
                        userSet -> MarkerStyle.SOLID
                        r68 == null || r68 <= SOLID_MAX_M -> MarkerStyle.SOLID
                        r68 <= HOLLOW_MAX_M -> MarkerStyle.HOLLOW
                        else -> MarkerStyle.APPROX
                    }
                    if (point != null && !userSet) circles(point, r68, r95, fuzzy)
                }
                GeoVerdict.CLOUD -> {
                    // A cloud has no marker (rule 3's last step). Its shape is the server's regions when it sent
                    // them (a band along the road, a ring); else circles round the point, the fill's centre.
                    val drawn = listOfNotNull(region(loc.region95, 95), region(loc.region68, 68))
                    if (drawn.isNotEmpty()) regions += drawn
                    else if (point != null) circles(point, r68, r95, fuzzy)
                }
                GeoVerdict.CORRIDOR -> {
                    val line = loc.corridor?.coordinates?.mapNotNull { it.toLatLon() }.orEmpty()
                    corridor = Corridor(line, point)
                    marker = point
                    style = if (point != null) MarkerStyle.APPROX else MarkerStyle.NONE
                }
                GeoVerdict.CANDIDATES -> {
                    candidates = loc.candidates.orEmpty().mapNotNull { it.coordinates.toLatLon() }
                        .mapIndexed { i, at -> Candidate(('A' + i).toString(), at) }
                }
                GeoVerdict.UNRESOLVED, null -> {
                    needs = true
                    path.lastOrNull()?.let { fuzzy += FuzzyCircle(it, UNRESOLVED_RADIUS_M, 95) }
                }
            }
            val label = when {
                verdict == GeoVerdict.PIN && userSet -> null
                verdict == GeoVerdict.PIN || verdict == GeoVerdict.CLOUD -> (r68 ?: r95)?.let { "±" + distance(it) }
                else -> null
            }
            val a11y = when {
                needs -> "Location unclear. Set it on the map."
                verdict == GeoVerdict.PIN && userSet -> "Location set by you."
                verdict == GeoVerdict.CANDIDATES -> "${candidates.size} possible places: " + candidates.joinToString(", ") { it.label } + ". Pick one."
                verdict == GeoVerdict.CORRIDOR -> "Somewhere along the road you drove" + (point?.let { ", most likely near the marked point" } ?: "") + "."
                label != null -> "Within about ${distance(r68 ?: r95!!)} of the " + (if (marker != null) "pin" else "centre of the area") + "."
                else -> "Location shown on the map."
            }
            return GeometryView(
                verdict, marker, style, fuzzy, regions, corridor, candidates, path, userSet, label,
                loc?.explanation, needs, listOfNotNull(a11y, loc?.explanation).joinToString(" "),
            )
        }

        private fun circles(at: LatLon, r68: Double?, r95: Double?, out: MutableList<FuzzyCircle>) {
            r95?.takeIf { it > 0 }?.let { out += FuzzyCircle(at, it, 95) }
            r68?.takeIf { it > 0 }?.let { out += FuzzyCircle(at, it, 68) }
        }

        private fun region(poly: GeoPolygon?, level: Int): FuzzyRegion? {
            val rings = poly?.coordinates.orEmpty().map { ring -> ring.mapNotNull { it.toLatLon() } }.filter { it.size >= 4 }
            return if (rings.isEmpty()) null else FuzzyRegion(rings, level)
        }

        private fun List<Double>.toLatLon(): LatLon? = if (size >= 2) LatLon(this[1], this[0]) else null

        /** US units (the pilot is US only): feet up to 1,000 ft, then miles. */
        fun distance(m: Double): String {
            val ft = m * 3.28084
            return if (ft < 1000) {
                val r = if (ft < 100) (ft / 5).roundToInt() * 5 else (ft / 10).roundToInt() * 10
                "%,d ft".format(Locale.US, maxOf(r, 5))
            } else {
                val mi = m / 1609.344
                if (mi < 10) "%.1f mi".format(Locale.US, mi) else "%d mi".format(Locale.US, mi.roundToInt())
            }
        }
    }
}
