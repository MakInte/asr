package fieldvoice.core.map

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** A box in WGS 84 degrees. */
data class Bounds(val minLon: Double, val minLat: Double, val maxLon: Double, val maxLat: Double) {
    val centerLon get() = (minLon + maxLon) / 2
    val centerLat get() = (minLat + maxLat) / 2

    fun contains(lat: Double, lon: Double) = lat in minLat..maxLat && lon in minLon..maxLon
}

/** What the phone reads from a basemap archive's header: the territory it covers and its zooms. */
data class PmtilesInfo(val bounds: Bounds, val minZoom: Int, val maxZoom: Int, val centerZoom: Int, val vector: Boolean)

/**
 * The fixed 127-byte header of a PMTiles v3 archive (github.com/protomaps/PMTiles, spec/v3). The offline map
 * (T8.3) takes the territory's box from it: the appliance cuts its basemap to the utility's territory, so
 * the basemap's bounds are where the phone keeps assets too.
 */
object Pmtiles {
    const val HEADER_BYTES = 127
    private const val TILE_TYPE_MVT = 1

    /** Null when [header] isn't a PMTiles v3 header (too short, wrong magic or version, empty box). */
    fun parse(header: ByteArray): PmtilesInfo? {
        if (header.size < HEADER_BYTES) return null
        if (String(header, 0, 7, Charsets.US_ASCII) != "PMTiles" || header[7].toInt() != 3) return null
        val b = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        fun deg(at: Int) = b.getInt(at) / 10_000_000.0
        val box = Bounds(deg(102), deg(106), deg(110), deg(114))
        if (box.minLon >= box.maxLon || box.minLat >= box.maxLat) return null
        if (box.minLon < -180 || box.maxLon > 180 || box.minLat < -90 || box.maxLat > 90) return null
        val u = { at: Int -> header[at].toInt() and 0xff }
        return PmtilesInfo(box, minZoom = u(100), maxZoom = u(101), centerZoom = u(118), vector = u(99) == TILE_TYPE_MVT)
    }
}
