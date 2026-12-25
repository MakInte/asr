package fieldvoice.sync.assets

import fieldvoice.core.assets.AssetIds
import fieldvoice.core.faults.FaultGeo
import fieldvoice.sync.api.ApiResult
import fieldvoice.sync.api.AssetFeature
import fieldvoice.sync.api.AssetPage
import fieldvoice.sync.api.ReadClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlin.math.cos

/** The asset call the repository needs; [ReadClient] in the app, a fake in tests. */
fun interface AssetApi {
    fun list(minLon: Double, minLat: Double, maxLon: Double, maxLat: Double, limit: Int): ApiResult<AssetPage>

    companion object {
        fun of(client: ReadClient): AssetApi = AssetApi { a, b, c, d, limit -> client.listAssets(a, b, c, d, limit = limit) }
    }
}

/** One register asset near the worker: what the picker lists and what a pick writes ([externalId]). */
data class NearbyAsset(
    val externalId: String,
    val assetType: String,
    val name: String?,
    val distanceM: Double,
    val attribution: String?,
)

/**
 * Assets near the worker, nearest first. [fresh] false: the server couldn't be reached, and these are the
 * last ones fetched (possibly none); typing an id still works.
 */
data class NearbyAssets(val assets: List<NearbyAsset>, val attributions: List<String>, val fresh: Boolean)

/**
 * The review screen's asset picker (Rscribe T8.1, the phone half of T6.16). Asks the register for a box
 * [radiusM] around the worker and keeps the last answer in memory, so the next report at the same spot
 * doesn't ask again and a dropped connection still has a list. The offline territory map (T8.3) is where
 * assets are kept on the phone for good.
 */
class AssetRepository(
    private val api: () -> AssetApi?,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val radiusM: Double = RADIUS_M,
) {
    private val lock = Mutex()
    private var last: Fetched? = null

    private class Fetched(val lat: Double, val lon: Double, val atMs: Long, val features: List<AssetFeature>, val attributions: List<String>)

    suspend fun nearby(lat: Double, lon: Double, preferType: String? = null): NearbyAssets = lock.withLock {
        val cached = last
        val reuse = cached != null && nowMs() - cached.atMs < REUSE_MS && FaultGeo.distanceM(lat, lon, cached.lat, cached.lon) < REUSE_M
        if (!reuse) {
            val dLat = Math.toDegrees(radiusM / FaultGeo.EARTH_RADIUS_M)
            val dLon = dLat / cos(Math.toRadians(lat)).coerceAtLeast(0.01)
            val client = api()
            val r = client?.let { runInterruptible(Dispatchers.IO) { it.list(lon - dLon, lat - dLat, lon + dLon, lat + dLat, LIMIT) } }
            if (r is ApiResult.Ok) {
                last = Fetched(lat, lon, nowMs(), r.value.features, r.value.attributions)
            } else {
                return@withLock ranked(cached?.features.orEmpty(), lat, lon, preferType, cached?.attributions.orEmpty(), fresh = false)
            }
        }
        val f = last!!
        ranked(f.features, lat, lon, preferType, f.attributions, fresh = true)
    }

    private fun ranked(features: List<AssetFeature>, lat: Double, lon: Double, preferType: String?, attributions: List<String>, fresh: Boolean): NearbyAssets {
        val assets = features.filter { !it.properties.retired }.mapNotNull { f ->
            val d = nearestVertexM(f.geometry, lat, lon) ?: return@mapNotNull null
            if (d > radiusM) return@mapNotNull null
            NearbyAsset(f.properties.externalId, f.properties.assetType, f.properties.name, d, f.properties.attribution)
        }.sortedWith(compareBy<NearbyAsset>({ preferType != null && !it.assetType.equals(preferType, ignoreCase = true) }, { it.distanceM }))
        return NearbyAssets(assets, attributions, fresh)
    }

    companion object {
        /** The server's `asset_far` distance (pipeline/verify.py MAX_ASSET_DISTANCE_M): further picks are flagged. */
        const val RADIUS_M = 800.0
        const val LIMIT = 1000
        const val REUSE_M = 100.0
        const val REUSE_MS = 10 * 60_000L

        /** The ones [text] names (see [AssetIds.matches]), keeping their order. */
        fun filter(assets: List<NearbyAsset>, text: String): List<NearbyAsset> = assets.filter { AssetIds.matches(it.externalId, text) }

        /**
         * Metres to the nearest vertex of a GeoJSON geometry; null for a missing or unreadable one. A span
         * (LineString) or a lot (Polygon) is near when any of its corners is; good enough to rank a list.
         */
        fun nearestVertexM(geometry: JsonObject?, lat: Double, lon: Double): Double? {
            val coords = geometry?.get("coordinates") ?: return null
            var best: Double? = null
            fun walk(e: JsonElement) {
                if (e !is JsonArray || e.isEmpty()) return
                val x = (e[0] as? JsonPrimitive)?.doubleOrNull
                val y = (e.getOrNull(1) as? JsonPrimitive)?.doubleOrNull
                if (x != null && y != null) {
                    val d = FaultGeo.distanceM(lat, lon, y, x)
                    if (best == null || d < best!!) best = d
                } else {
                    e.forEach(::walk)
                }
            }
            walk(coords)
            return best
        }
    }
}
