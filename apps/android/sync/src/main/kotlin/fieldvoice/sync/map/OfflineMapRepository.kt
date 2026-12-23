package fieldvoice.sync.map

import fieldvoice.core.assets.AssetIds
import fieldvoice.core.faults.FaultGeo
import fieldvoice.core.map.Bounds
import fieldvoice.core.map.OfflineStyle
import fieldvoice.core.map.Pmtiles
import fieldvoice.core.map.PmtilesInfo
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.core.voice.VoiceGrammar
import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.ApiResult
import fieldvoice.sync.api.AssetPage
import fieldvoice.sync.api.BasemapBody
import fieldvoice.sync.api.PatrolZone
import fieldvoice.sync.api.PatrolZoneList
import fieldvoice.sync.api.ReadClient
import fieldvoice.sync.api.TileLayers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile

/** The server calls the offline map needs; [of] wraps the real client, tests pass a fake. */
interface OfflineMapApi {
    fun layers(): ApiResult<TileLayers>
    fun basemap(ifNoneMatch: String?, resumeFrom: Long, ifRange: String?, sink: (InputStream, BasemapBody) -> Unit): ApiResult<BasemapBody?>
    fun assets(box: Bounds, after: String?, limit: Int): ApiResult<AssetPage>
    fun zones(): ApiResult<PatrolZoneList>

    companion object {
        fun of(client: ReadClient): OfflineMapApi = object : OfflineMapApi {
            override fun layers() = client.listTileLayers()
            override fun basemap(ifNoneMatch: String?, resumeFrom: Long, ifRange: String?, sink: (InputStream, BasemapBody) -> Unit) =
                client.getBasemap(ifNoneMatch, resumeFrom, ifRange, sink)
            override fun assets(box: Bounds, after: String?, limit: Int) =
                client.listAssets(box.minLon, box.minLat, box.maxLon, box.maxLat, limit = limit, after = after)
            override fun zones() = client.listPatrolZones(mine = true)
        }
    }
}

/**
 * The territory map on the phone, as of [syncedUtcMs]. [basemap] null: none downloaded yet (the map screen says
 * why: [waiting]). [assets] and [zones] are GeoJSON files; [assetCount] features, [assetsComplete] false when
 * the register was larger than the phone keeps.
 */
data class OfflineMap(
    val basemap: File?,
    val info: PmtilesInfo?,
    val attribution: String?,
    val bytes: Long,
    val assets: File?,
    val assetCount: Int,
    val assetsComplete: Boolean,
    val assetAttributions: List<String>,
    val zones: File?,
    val zoneNames: List<String>,
    val syncedUtcMs: Long?,
    val waiting: Waiting?,
) {
    /** The style for the small review maps, or null with no basemap. */
    fun basemapStyle(dark: Boolean): String? = basemap?.let { OfflineStyle.basemap(it.path, attribution.orEmpty(), palette(dark)) }

    /** The map screen's style, or null with no basemap. */
    fun territoryStyle(dark: Boolean): String? = basemap?.let {
        OfflineStyle.territory(it.path, attribution.orEmpty(), assets?.path, zones?.path, assetAttributions, palette(dark))
    }

    private fun palette(dark: Boolean) = if (dark) OfflineStyle.DARK else OfflineStyle.LIGHT
}

/** Why the basemap isn't on the phone (or isn't current). */
enum class Waiting {
    /** Large downloads wait for an unmetered network. */
    WIFI,
    /** The server has no basemap installed. */
    NO_BASEMAP,
    /** The archive is larger than the phone's budget for it. */
    TOO_BIG,
    /** Not enough free storage for it. */
    NO_SPACE,
}

sealed interface OfflineMapSync {
    /** What is on the phone now; [basemapDownloaded] when a new archive arrived. */
    data class Synced(val map: OfflineMap, val basemapDownloaded: Boolean) : OfflineMapSync

    /** Offline, the server is down, or no credential: what is on the phone stays. */
    data class Failed(val failure: ApiFailure) : OfflineMapSync
}

/** A register asset near the scouter ([OfflineMapRepository.assetsNear]): its register id and type. */
data class NearAsset(val id: String, val type: String, val distanceM: Double)

/** An asset the map search found ([OfflineMapRepository.findAssets]); [distanceM] null without a position. */
data class AssetMatch(val id: String, val type: String, val lat: Double, val lon: Double, val distanceM: Double?)

/**
 * The offline territory map (Rscribe T8.3 = T6.39, T6.24 on the phone): the appliance's PMTiles basemap, the
 * register's assets inside it, and the crew's patrol zones, kept in [dir] so the map works with no signal.
 * Faults come from [fieldvoice.sync.faults.FaultRepository]'s cache.
 *
 * - The basemap downloads only on an unmetered network, at most [budgetBytes], and only with room to spare
 *   ([reserveBytes] left free). A broken download resumes (`Range` + `If-Range`); an unchanged archive is a 304.
 *   The new archive replaces the old only once whole and readable (a PMTiles v3 header).
 * - Assets: the register inside the basemap's box, paged, on an unmetered network, at most every
 *   [assetRefreshMs], capped at [maxAssets] features. Only id, type and name are kept.
 * - Zones: `listPatrolZones?mine=true` on any network (they are small).
 *
 * Files are app-private and outside backups. They are the org's map data, not a worker's recordings.
 */
class OfflineMapRepository(
    private val dir: File,
    private val api: () -> OfflineMapApi?,
    private val unmetered: () -> Boolean,
    private val nowUtcMs: () -> Long = System::currentTimeMillis,
    private val budgetBytes: Long = BUDGET_BYTES,
    private val reserveBytes: Long = RESERVE_BYTES,
    private val maxAssets: Int = MAX_ASSETS,
    private val assetRefreshMs: Long = ASSET_REFRESH_MS,
    private val freeBytes: (File) -> Long = { it.usableSpace },
) {
    private val lock = Mutex()
    private val basemapFile = File(dir, "basemap.pmtiles")
    private val basemapPart = File(dir, "basemap.pmtiles$PART")
    private val assetsFile = File(dir, "assets.geojson")
    private val pointsFile = File(dir, "assets.points.tsv")
    private val zonesFile = File(dir, "zones.geojson")
    private val stateFile = File(dir, "state.json")

    private val state = MutableStateFlow<OfflineMap?>(null)

    /** The map as on the phone; null until [load] or [sync] ran. */
    val current: StateFlow<OfflineMap?> = state.asStateFlow()

    /** Reads what is on the phone (no network). */
    suspend fun load(): OfflineMap = lock.withLock { runInterruptible(Dispatchers.IO) { publish(read() ?: Stored()) } }

    suspend fun sync(): OfflineMapSync = lock.withLock { runInterruptible(Dispatchers.IO) { syncBlocking() } }

    private fun syncBlocking(): OfflineMapSync {
        dir.mkdirs()
        var s = read() ?: Stored()
        val client = api() ?: return failed(s, ApiFailure.NoCredential)

        // Zones first: small, any network, and what the crew most needs to see.
        when (val z = client.zones()) {
            is ApiResult.Ok -> {
                writeAtomically(zonesFile, zonesGeoJson(z.value.zones))
                s = s.copy(zoneNames = z.value.zones.map { it.name }, zonesUtcMs = nowUtcMs())
            }
            is ApiFailure -> return failed(s, z)
        }

        val listing = when (val l = client.layers()) {
            is ApiResult.Ok -> l.value.basemap
            is ApiFailure -> return failed(s, l)
        }
        var downloaded = false
        var waiting: Waiting? = null
        when {
            listing == null -> waiting = Waiting.NO_BASEMAP
            listing.bytes > budgetBytes -> waiting = Waiting.TOO_BIG
            !unmetered() -> waiting = Waiting.WIFI
            else -> {
                val partHeld = basemapPart.takeIf { it.isFile && s.partEtag != null }?.length() ?: 0L
                // Room for the rest of the download, the old archive kept until the new one is whole, and a reserve.
                if (freeBytes(dir) - (listing.bytes - partHeld) < reserveBytes) {
                    waiting = Waiting.NO_SPACE
                } else {
                    when (val r = downloadBasemap(client, s, partHeld)) {
                        is Fetch.Unchanged -> Unit
                        is Fetch.Done -> {
                            s = s.copy(etag = r.etag, partEtag = null, attribution = listing.attribution, bytes = basemapFile.length())
                            downloaded = true
                        }
                        is Fetch.Broken -> {
                            write(s.copy(partEtag = r.partEtag))
                            return failed(s.copy(partEtag = r.partEtag), r.failure)
                        }
                    }
                }
            }
        }
        if (listing != null && basemapFile.isFile) s = s.copy(attribution = listing.attribution)

        val info = basemapFile.takeIf { it.isFile }?.let(::header)
        if (info != null && unmetered() && (downloaded || s.assetsUtcMs == null || nowUtcMs() - s.assetsUtcMs!! >= assetRefreshMs)) {
            when (val a = downloadAssets(client, info.bounds)) {
                is Assets.Done -> s = s.copy(assetCount = a.count, assetsComplete = a.complete, assetAttributions = a.attributions, assetsUtcMs = nowUtcMs())
                is Assets.Broken -> {
                    s = s.copy(syncedUtcMs = nowUtcMs())
                    write(s)
                    publish(s, waiting)
                    return OfflineMapSync.Failed(a.failure)
                }
            }
        }
        s = s.copy(syncedUtcMs = nowUtcMs())
        write(s)
        return OfflineMapSync.Synced(publish(s, waiting), downloaded)
    }

    private fun failed(s: Stored, f: ApiFailure): OfflineMapSync.Failed {
        publish(s, state.value?.waiting)
        return OfflineMapSync.Failed(f)
    }

    private sealed interface Fetch {
        data object Unchanged : Fetch
        data class Done(val etag: String?) : Fetch
        data class Broken(val failure: ApiFailure, val partEtag: String?) : Fetch
    }

    private fun downloadBasemap(client: OfflineMapApi, s: Stored, partHeld: Long): Fetch {
        val have = s.etag.takeIf { basemapFile.isFile && header(basemapFile) != null }
        val resume = partHeld > 0 && s.partEtag != null
        // The archive the part's bytes come from, known once the answer's headers arrive.
        var from: String? = s.partEtag.takeIf { resume }
        val r = client.basemap(have, if (resume) partHeld else 0, if (resume) s.partEtag else null) { input, body ->
            val append = body.append && resume
            from = body.etag
            var size = if (append) partHeld else 0L
            FileOutputStream(basemapPart, append).use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    size += n
                    if (size > budgetBytes) throw IOException("the basemap is larger than the phone keeps")
                    out.write(buf, 0, n)
                }
            }
        }
        return when (r) {
            is ApiResult.Ok -> {
                val body = r.value ?: return Fetch.Unchanged.also { basemapPart.delete() }
                if (header(basemapPart) == null) {
                    basemapPart.delete()
                    Fetch.Broken(ApiFailure.BadResponse(r.status, "the basemap isn't a PMTiles v3 archive"), null)
                } else if (!basemapPart.renameTo(basemapFile)) {
                    Fetch.Broken(ApiFailure.Network(IOException("can't keep the basemap")), null)
                } else {
                    Fetch.Done(body.etag)
                }
            }
            // Keep the part to resume from, if the server named the archive it came from and it is within budget.
            is ApiFailure -> {
                val keep = from != null && basemapPart.isFile && basemapPart.length() in 1..budgetBytes
                if (!keep) basemapPart.delete()
                Fetch.Broken(r, from.takeIf { keep })
            }
        }
    }

    private sealed interface Assets {
        data class Done(val count: Int, val complete: Boolean, val attributions: List<String>) : Assets
        data class Broken(val failure: ApiFailure) : Assets
    }

    /**
     * Rscribe T8.5: the register assets within [radiusM] of a point, nearest first, at most [limit]: what the
     * scouter may name aloud ("pole 4417"). Reads `assets.points.tsv` (one line per asset, written with
     * `assets.geojson`), so it needs no lock and works with no signal; empty before the first asset download.
     * Blocking; call it off the main thread and not on every fix (a full territory is a few hundred thousand lines).
     */
    fun assetsNear(lat: Double, lon: Double, radiusM: Double, limit: Int): List<NearAsset> {
        val f = pointsFile.takeIf { it.isFile } ?: return emptyList()
        // A box first (cheap), then the true distance.
        val dLat = radiusM / 111_320.0
        val dLon = radiusM / (111_320.0 * kotlin.math.cos(Math.toRadians(lat)).coerceAtLeast(0.01))
        val near = mutableListOf<NearAsset>()
        runCatching {
            f.bufferedReader().useLines { lines ->
                for (line in lines) {
                    val t1 = line.indexOf('\t'); if (t1 < 0) continue
                    val t2 = line.indexOf('\t', t1 + 1); if (t2 < 0) continue
                    val t3 = line.indexOf('\t', t2 + 1); if (t3 < 0) continue
                    val aLat = line.substring(0, t1).toDoubleOrNull() ?: continue
                    if (aLat < lat - dLat || aLat > lat + dLat) continue
                    val aLon = line.substring(t1 + 1, t2).toDoubleOrNull() ?: continue
                    if (aLon < lon - dLon || aLon > lon + dLon) continue
                    val d = FaultGeo.distanceM(lat, lon, aLat, aLon)
                    if (d <= radiusM) near += NearAsset(line.substring(t2 + 1, t3), line.substring(t3 + 1), d)
                }
            }
        }
        return near.sortedBy { it.distanceM }.take(limit)
    }

    /**
     * Rscribe T8.5: the map's asset search. [query] is an id as written or said, with or without its type word:
     * "P-4417", "pole 4417", "pole four four one seven", "4417". Exact ids first, then ids holding it (three
     * characters or more), each nearest first when [lat]/[lon] are given; at most [limit]. Reads
     * `assets.points.tsv` like [assetsNear]; empty before the first asset download. Blocking.
     */
    fun findAssets(query: String, lat: Double?, lon: Double?, limit: Int = 5): List<AssetMatch> {
        val f = pointsFile.takeIf { it.isFile } ?: return emptyList()
        val words = query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        val rest = (if (words.size > 1 && (words[0] in VoiceGrammar.ASSET_WORDS || words[0] == "asset")) words.drop(1) else words).joinToString(" ")
        val keys = (AssetIds.candidates(rest) + AssetIds.normalize(rest)).filter { it.isNotEmpty() }.toSet()
        if (keys.isEmpty()) return emptyList()
        val partial = keys.filter { it.length >= 3 }
        val exact = mutableListOf<AssetMatch>()
        val holding = mutableListOf<AssetMatch>()
        runCatching {
            f.bufferedReader().useLines { lines ->
                for (line in lines) {
                    val p = line.split('\t')
                    if (p.size < 4) continue
                    val norm = AssetIds.normalize(p[2])
                    val into = when {
                        norm in keys -> exact
                        partial.any { norm.contains(it) } -> holding
                        else -> continue
                    }
                    val aLat = p[0].toDoubleOrNull() ?: continue
                    val aLon = p[1].toDoubleOrNull() ?: continue
                    val d = if (lat != null && lon != null) FaultGeo.distanceM(lat, lon, aLat, aLon) else null
                    into += AssetMatch(p[2], p[3], aLat, aLon, d)
                }
            }
        }
        val byDistance = compareBy<AssetMatch, Double?>(nullsLast()) { it.distanceM }
        return (exact.sortedWith(byDistance) + holding.sortedWith(byDistance)).take(limit)
    }

    /** Streams every page into `assets.geojson.part` (and its points into `assets.points.tsv.part`), then swaps them in; a failure keeps the old files. */
    private fun downloadAssets(client: OfflineMapApi, box: Bounds): Assets {
        val part = File(dir, assetsFile.name + PART)
        val pointsPart = File(dir, pointsFile.name + PART)
        var count = 0
        var after: String? = null
        val attributions = sortedSetOf<String>()
        var complete = true
        val points = pointsPart.bufferedWriter()
        part.bufferedWriter().use { w ->
            w.write("""{"type":"FeatureCollection","features":[""")
            while (true) {
                val page = when (val r = client.assets(box, after, ASSET_PAGE)) {
                    is ApiResult.Ok -> r.value
                    is ApiFailure -> { w.close(); points.close(); part.delete(); pointsPart.delete(); return Assets.Broken(r) }
                }
                attributions += page.attributions
                for (f in page.features) {
                    if (f.properties.retired || f.geometry == null) continue
                    if (count >= maxAssets) { complete = false; break }
                    if (count > 0) w.write(",")
                    w.write(FieldVoiceJson.encodeToString(JsonObject.serializer(), buildJsonObject {
                        put("type", "Feature")
                        put("geometry", f.geometry)
                        put("properties", buildJsonObject {
                            put("id", f.properties.externalId)
                            put("type", f.properties.assetType)
                            f.properties.name?.let { put("name", it) }
                        })
                    }))
                    count++
                    // Tabs and line breaks can't be in an id or type the line format splits on.
                    representativePoint(f.geometry)?.let { (aLat, aLon) ->
                        val id = f.properties.externalId.replace(BREAKS, " ")
                        points.write("$aLat\t$aLon\t$id\t${f.properties.assetType.replace(BREAKS, " ")}\n")
                    }
                }
                after = page.next
                if (!complete || after == null) break
            }
            w.write("]}")
        }
        points.close()
        if (!part.renameTo(assetsFile)) return Assets.Broken(ApiFailure.Network(IOException("can't keep the assets")))
        if (!pointsPart.renameTo(pointsFile)) pointsPart.delete()
        return Assets.Done(count, complete, attributions.toList())
    }

    /** A point of an asset's geometry to measure from: the point, or a line's or polygon's first vertex. */
    private fun representativePoint(g: JsonObject?): Pair<Double, Double>? = runCatching {
        var c: JsonElement = g?.get("coordinates") ?: return null
        while (c is JsonArray && c.firstOrNull() is JsonArray) c = c.first()
        val xy = c as JsonArray
        xy[1].jsonPrimitive.double to xy[0].jsonPrimitive.double
    }.getOrNull()

    private fun zonesGeoJson(zones: List<PatrolZone>): String = FieldVoiceJson.encodeToString(JsonObject.serializer(), buildJsonObject {
        put("type", "FeatureCollection")
        put("features", kotlinx.serialization.json.JsonArray(zones.map { z ->
            buildJsonObject {
                put("type", "Feature")
                put("id", z.id)
                put("geometry", z.geometry)
                put("properties", buildJsonObject { put("id", z.id); put("name", z.name); put("status", z.status) })
            }
        }))
    })

    private fun header(f: File): PmtilesInfo? = runCatching {
        RandomAccessFile(f, "r").use { raf ->
            if (raf.length() < Pmtiles.HEADER_BYTES) return@use null
            ByteArray(Pmtiles.HEADER_BYTES).also { raf.readFully(it) }.let(Pmtiles::parse)
        }
    }.getOrNull()

    private fun publish(s: Stored, waiting: Waiting? = null): OfflineMap {
        val base = basemapFile.takeIf { it.isFile }
        val map = OfflineMap(
            basemap = base,
            info = base?.let(::header),
            attribution = s.attribution,
            bytes = base?.length() ?: 0,
            assets = assetsFile.takeIf { it.isFile },
            assetCount = s.assetCount,
            assetsComplete = s.assetsComplete,
            assetAttributions = s.assetAttributions,
            zones = zonesFile.takeIf { it.isFile },
            zoneNames = s.zoneNames,
            syncedUtcMs = s.syncedUtcMs,
            waiting = waiting,
        ).let { if (it.basemap != null && it.info == null) it.copy(basemap = null) else it }
        state.value = map
        return map
    }

    @Serializable
    private data class Stored(
        val etag: String? = null,
        /** The ETag of the archive `basemap.pmtiles.part` holds the start of. */
        val partEtag: String? = null,
        val attribution: String? = null,
        val bytes: Long = 0,
        val assetCount: Int = 0,
        val assetsComplete: Boolean = true,
        val assetAttributions: List<String> = emptyList(),
        val assetsUtcMs: Long? = null,
        val zoneNames: List<String> = emptyList(),
        val zonesUtcMs: Long? = null,
        val syncedUtcMs: Long? = null,
    )

    private fun read(): Stored? = stateFile.takeIf { it.isFile }?.let {
        runCatching { FieldVoiceJson.decodeFromString(Stored.serializer(), it.readText()) }.getOrNull()
    }

    private fun write(s: Stored) = writeAtomically(stateFile, FieldVoiceJson.encodeToString(Stored.serializer(), s))

    private fun writeAtomically(target: File, text: String) {
        dir.mkdirs()
        val tmp = File(dir, target.name + PART)
        tmp.writeText(text)
        if (!tmp.renameTo(target)) throw IOException("can't write ${target.name}")
    }

    companion object {
        /** The most the phone keeps for a basemap; a territory's archive is usually a few hundred MB. */
        const val BUDGET_BYTES = 2L * 1024 * 1024 * 1024
        /** Free storage left after a download, so recordings never run out of room for a map. */
        const val RESERVE_BYTES = 1L * 1024 * 1024 * 1024
        /** Assets kept on the phone (a large territory's poles and spans); about 150 bytes each on disk. */
        const val MAX_ASSETS = 400_000
        const val ASSET_PAGE = 5000
        private val BREAKS = Regex("[\\t\\r\\n]")
        const val ASSET_REFRESH_MS = 24 * 3600_000L
        private const val PART = ".part"
    }
}
