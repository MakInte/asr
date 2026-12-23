package fieldvoice.sync.map

import fieldvoice.core.map.Bounds
import fieldvoice.core.map.Pmtiles
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.ApiResult
import fieldvoice.sync.api.AssetFeature
import fieldvoice.sync.api.AssetPage
import fieldvoice.sync.api.AssetProperties
import fieldvoice.sync.api.BasemapBody
import fieldvoice.sync.api.BasemapInfo
import fieldvoice.sync.api.PatrolZone
import fieldvoice.sync.api.PatrolZoneList
import fieldvoice.sync.api.TileLayers
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OfflineMapRepositoryTest {
    @get:Rule val tmp = TemporaryFolder()

    private class BasemapCall(val ifNoneMatch: String?, val resumeFrom: Long, val ifRange: String?)

    private class FakeApi : OfflineMapApi {
        var online = true
        var archive: ByteArray? = archive(1)
        val etag get() = archive?.let { "\"" + it.contentHashCode() + "\"" }
        /** Break the next basemap download after this many bytes. */
        var breakAfter: Int? = null
        val basemapCalls = mutableListOf<BasemapCall>()
        var assetCalls = 0
        var zones = listOf(zone("North"))
        var pages = listOf(
            AssetPage(listOf(pole("P1"), pole("P2"), pole("OLD", retired = true)), next = "a2", attributions = listOf("© OSM (ODbL)")),
            AssetPage(listOf(pole("P3")), next = null),
        )

        override fun layers(): ApiResult<TileLayers> {
            if (!online) return ApiFailure.Network(IOException("offline"))
            return ApiResult.Ok(TileLayers(archive?.let { BasemapInfo("/api/v1/basemap.pmtiles", "© OpenStreetMap", it.size.toLong()) }), 200)
        }

        override fun basemap(ifNoneMatch: String?, resumeFrom: Long, ifRange: String?, sink: (InputStream, BasemapBody) -> Unit): ApiResult<BasemapBody?> {
            basemapCalls += BasemapCall(ifNoneMatch, resumeFrom, ifRange)
            if (!online) return ApiFailure.Network(IOException("offline"))
            val bytes = archive ?: return ApiFailure.Http(404, null)
            if (ifNoneMatch == etag) return ApiResult.Ok(null, 304)
            val partial = resumeFrom > 0 && ifRange == etag
            val body = BasemapBody(etag, append = partial)
            val send = if (partial) bytes.copyOfRange(resumeFrom.toInt(), bytes.size) else bytes
            val cut = breakAfter.also { breakAfter = null }
            return try {
                sink(if (cut == null) send.inputStream() else Breaking(send, cut), body)
                ApiResult.Ok(body, if (partial) 206 else 200)
            } catch (e: IOException) {
                ApiFailure.Network(e)
            }
        }

        override fun assets(box: Bounds, after: String?, limit: Int): ApiResult<AssetPage> {
            assetCalls++
            if (!online) return ApiFailure.Network(IOException("offline"))
            assertEquals(-105.3, box.minLon, 1e-6)
            return ApiResult.Ok(if (after == null) pages[0] else pages[1], 200)
        }

        override fun zones(): ApiResult<PatrolZoneList> =
            if (!online) ApiFailure.Network(IOException("offline")) else ApiResult.Ok(PatrolZoneList(zones), 200)
    }

    /** A stream that fails after [cut] bytes, like a dropped Wi-Fi connection. */
    private class Breaking(private val bytes: ByteArray, private val cut: Int) : InputStream() {
        private var at = 0
        override fun read(): Int {
            if (at >= cut) throw IOException("connection reset")
            return if (at < bytes.size) bytes[at++].toInt() and 0xff else -1
        }
    }

    private val api = FakeApi()
    private var wifi = true
    private var now = 1_000L
    private var free = 10L * 1024 * 1024 * 1024
    private fun repo(budget: Long = 10_000, maxAssets: Int = 1000) =
        OfflineMapRepository(tmp.root, { api }, { wifi }, { now }, budgetBytes = budget, reserveBytes = 100,
            maxAssets = maxAssets, assetRefreshMs = 3_600_000, freeBytes = { free })

    private fun File.features() = FieldVoiceJson.parseToJsonElement(readText()).jsonObject.getValue("features").jsonArray

    @Test fun `on mobile data only the zones come, the basemap waits for Wi-Fi`() = runTest {
        wifi = false
        val r = assertIs<OfflineMapSync.Synced>(repo().sync())
        assertEquals(Waiting.WIFI, r.map.waiting)
        assertNull(r.map.basemap)
        assertNull(r.map.territoryStyle(dark = false))
        assertEquals(listOf("North"), r.map.zoneNames)
        assertEquals(1, r.map.zones!!.features().size)
        assertTrue(api.basemapCalls.isEmpty())
        assertEquals(0, api.assetCalls)
    }

    @Test fun `on Wi-Fi the basemap and the territory's assets download, and the map then works with no signal`() = runTest {
        val r = assertIs<OfflineMapSync.Synced>(repo().sync())
        assertTrue(r.basemapDownloaded)
        assertNull(r.map.waiting)
        assertContentEquals(api.archive, r.map.basemap!!.readBytes())
        assertEquals(3, r.map.assetCount, "the retired pole is left out")
        assertTrue(r.map.assetsComplete)
        assertEquals(listOf("© OSM (ODbL)"), r.map.assetAttributions)
        val ids = r.map.assets!!.features().map { it.jsonObject.getValue("properties").jsonObject.getValue("id").jsonPrimitive.content }
        assertEquals(listOf("P1", "P2", "P3"), ids)

        // Airplane mode: nothing answers, and a new start of the app still has the whole map.
        api.online = false
        assertIs<OfflineMapSync.Failed>(repo().sync())
        val offline = repo().load()
        assertNotNull(offline.basemap)
        assertEquals(-105.3, offline.info!!.bounds.minLon, 1e-6)
        assertEquals(3, offline.assetCount)
        val style = assertNotNull(offline.territoryStyle(dark = true))
        assertTrue("pmtiles://file://${offline.basemap!!.path}" in style)
        assertTrue("file://${offline.assets!!.path}" in style)
        assertTrue("file://${offline.zones!!.path}" in style)
        assertFalse("http" in style)
        assertNotNull(offline.basemapStyle(dark = false))
    }

    @Test fun `an unchanged archive isn't downloaded again, and assets refresh at most every so often`() = runTest {
        repo().sync()
        now += 60_000
        val again = assertIs<OfflineMapSync.Synced>(repo().sync())
        assertFalse(again.basemapDownloaded)
        assertEquals(api.etag, api.basemapCalls.last().ifNoneMatch)
        assertEquals(2, api.assetCalls, "two pages the first time, none within the hour")
        now += 3_600_000
        repo().sync()
        assertEquals(4, api.assetCalls)
        // A new archive on the server: downloaded, and the assets with it.
        api.archive = archive(2)
        val changed = assertIs<OfflineMapSync.Synced>(repo().sync())
        assertTrue(changed.basemapDownloaded)
        assertContentEquals(api.archive, changed.map.basemap!!.readBytes())
    }

    @Test fun `a basemap over the budget, or one there is no room for, isn't fetched`() = runTest {
        val big = assertIs<OfflineMapSync.Synced>(repo(budget = 100).sync())
        assertEquals(Waiting.TOO_BIG, big.map.waiting)
        free = 200
        val full = assertIs<OfflineMapSync.Synced>(repo().sync())
        assertEquals(Waiting.NO_SPACE, full.map.waiting)
        assertTrue(api.basemapCalls.isEmpty())
        assertNull(full.map.basemap)
    }

    @Test fun `a broken download resumes where it stopped`() = runTest {
        api.breakAfter = 150
        assertIs<OfflineMapSync.Failed>(repo().sync())
        assertNull(repo().load().basemap, "half an archive is never the map")
        val r = assertIs<OfflineMapSync.Synced>(repo().sync())
        api.basemapCalls.last().let {
            assertEquals(150L, it.resumeFrom)
            assertEquals(api.etag, it.ifRange)
        }
        assertContentEquals(api.archive, r.map.basemap!!.readBytes())
    }

    @Test fun `a resume after the archive changed starts over`() = runTest {
        api.breakAfter = 150
        repo().sync()
        api.archive = archive(3)
        val r = assertIs<OfflineMapSync.Synced>(repo().sync())
        assertContentEquals(api.archive, r.map.basemap!!.readBytes())
    }

    @Test fun `something that isn't a PMTiles archive is refused and the old map kept`() = runTest {
        repo().sync()
        val good = api.archive!!
        api.archive = ByteArray(500) { 7 }
        assertIs<OfflineMapSync.Failed>(repo().sync())
        assertContentEquals(good, repo().load().basemap!!.readBytes())
    }

    @Test fun `a register larger than the phone keeps is cut and says so`() = runTest {
        val r = assertIs<OfflineMapSync.Synced>(repo(maxAssets = 2).sync())
        assertEquals(2, r.map.assetCount)
        assertFalse(r.map.assetsComplete)
        assertEquals(2, api.assetCalls, "the second page holds the third live pole, past the cap")
    }

    @Test fun `the assets near the scouter come nearest first, within the radius, with no signal (T8_5)`() = runTest {
        val m = 1.0 / 111_195.0
        api.pages = listOf(
            AssetPage(listOf(pole("P1", lat = 40.0 + 80 * m), pole("P2", lat = 40.0 + 20 * m), pole("P3", lat = 40.0 + 500 * m)), next = "a2"),
            AssetPage(listOf(pole("TX\t9", lat = 40.0 + 50 * m, type = "transformer"), pole("GONE", lat = 40.0, retired = true)), next = null),
        )
        val r = repo()
        assertTrue(r.assetsNear(40.0, -105.0, 150.0, 10).isEmpty(), "nothing before the first download")
        assertIs<OfflineMapSync.Synced>(r.sync())
        api.online = false
        val near = repo().assetsNear(40.0, -105.0, 150.0, 10)
        assertEquals(listOf("P2" to "pole", "TX 9" to "transformer", "P1" to "pole"), near.map { it.id to it.type })
        assertEquals(20.0, near[0].distanceM, 0.5)
        assertEquals(listOf("P2"), repo().assetsNear(40.0, -105.0, 150.0, 1).map { it.id })
    }

    @Test fun `the map search finds an asset as written or said, exact ids first, nearest first (T8_5)`() = runTest {
        val m = 1.0 / 111_195.0
        api.pages = listOf(
            AssetPage(listOf(pole("P-4417", lat = 40.0 + 900 * m), pole("P-4417", lat = 40.0 + 100 * m), pole("P-44170")), next = "a2"),
            AssetPage(listOf(pole("TX-404", type = "transformer"), pole("P-1001")), next = null),
        )
        val r = repo()
        assertIs<OfflineMapSync.Synced>(r.sync())
        fun find(q: String, lat: Double? = 40.0) = r.findAssets(q, lat, -105.0).map { it.id to it.distanceM?.let(Math::round) }
        val pole = listOf("P-4417" to 100L, "P-4417" to 900L, "P-44170" to 0L)
        assertEquals(pole, find("P-4417"))
        assertEquals(pole, find("pole p four four one seven"))
        assertEquals(listOf("P-4417", "P-4417", "P-44170"), find("4417", lat = null).map { it.first })
        assertEquals(listOf("TX-404" to 0L), find("transformer t x four oh four"))
        assertTrue(find("pole").isEmpty() && find("").isEmpty() && find("P-9999").isEmpty())
    }

    companion object {
        /** A PMTiles v3 header for a box around Boulder, then [seed]-dependent tile bytes. */
        fun archive(seed: Int): ByteArray {
            val b = ByteBuffer.allocate(Pmtiles.HEADER_BYTES + 300).order(ByteOrder.LITTLE_ENDIAN)
            b.put("PMTiles".toByteArray()); b.put(3.toByte())
            b.put(99, 1); b.put(101, 14)
            b.putInt(102, -1_053_000_000); b.putInt(106, 399_000_000); b.putInt(110, -1_046_000_000); b.putInt(114, 402_000_000)
            for (i in Pmtiles.HEADER_BYTES until b.capacity()) b.put(i, (i * seed).toByte())
            return b.array()
        }

        fun pole(id: String, retired: Boolean = false, lat: Double = 40.0, type: String = "pole") = AssetFeature(
            "ast_$id",
            FieldVoiceJson.parseToJsonElement("""{"type":"Point","coordinates":[-105.0,$lat]}""").jsonObject,
            AssetProperties("gis", id, type, retired = retired),
        )

        fun zone(name: String) = PatrolZone(
            "pz_$name", 1, "stm_1", name,
            FieldVoiceJson.parseToJsonElement("""{"type":"MultiPolygon","coordinates":[[[[-105,40],[-104.9,40],[-104.9,40.1],[-105,40]]]]}""").jsonObject as JsonObject,
            "crw_1", "assigned",
        )
    }
}
