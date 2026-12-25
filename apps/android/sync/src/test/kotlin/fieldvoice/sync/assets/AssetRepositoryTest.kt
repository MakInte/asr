package fieldvoice.sync.assets

import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.ApiResult
import fieldvoice.sync.api.AssetFeature
import fieldvoice.sync.api.AssetPage
import fieldvoice.sync.api.AssetProperties
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AssetRepositoryTest {
    private val lat = 41.9
    private val lon = -87.6

    private fun point(dNorthM: Double) = Json.parseToJsonElement(
        """{"type":"Point","coordinates":[$lon,${lat + dNorthM / 111_195.0}]}""",
    ).jsonObject

    private fun asset(id: String, dNorthM: Double, type: String = "pole", retired: Boolean = false) =
        AssetFeature("ast_$id", point(dNorthM), AssetProperties("gis", id, type, retired = retired))

    private class FakeApi(var page: ApiResult<AssetPage>) : AssetApi {
        val boxes = mutableListOf<List<Double>>()
        override fun list(minLon: Double, minLat: Double, maxLon: Double, maxLat: Double, limit: Int): ApiResult<AssetPage> {
            boxes += listOf(minLon, minLat, maxLon, maxLat)
            return page
        }
    }

    @Test fun `nearest first, the report's type ahead, retired and far ones left out`() = runBlocking {
        val api = FakeApi(ApiResult.Ok(AssetPage(listOf(
            asset("P-2", 300.0), asset("P-1", 50.0), asset("X-1", 10.0, type = "transformer"),
            asset("P-9", 20.0, retired = true), asset("P-far", 900.0),
        ), attributions = listOf("© OpenStreetMap contributors")), 200))
        val r = AssetRepository({ api }).nearby(lat, lon, preferType = "pole")
        assertEquals(listOf("P-1", "P-2", "X-1"), r.assets.map { it.externalId })
        assertEquals(50.0, r.assets.first().distanceM, 1.0)
        assertTrue(r.fresh)
        assertEquals(listOf("© OpenStreetMap contributors"), r.attributions)
        val (minLon, minLat, maxLon, maxLat) = api.boxes.single()
        assertTrue(minLon < lon && maxLon > lon && minLat < lat && maxLat > lat)
        assertEquals(1600.0, (maxLat - minLat) * 111_195.0, 5.0, "the box is the verifier's 800 m each way")
    }

    @Test fun `the same spot soon after is not asked again`() = runBlocking {
        var now = 0L
        val api = FakeApi(ApiResult.Ok(AssetPage(listOf(asset("P-1", 50.0))), 200))
        val repo = AssetRepository({ api }, nowMs = { now })
        repo.nearby(lat, lon)
        now += 60_000
        repo.nearby(lat + 0.0001, lon)
        assertEquals(1, api.boxes.size)
        now += AssetRepository.REUSE_MS
        repo.nearby(lat, lon)
        assertEquals(2, api.boxes.size)
    }

    @Test fun `offline keeps the last list, marked not fresh`() = runBlocking {
        var now = 0L
        val api = FakeApi(ApiResult.Ok(AssetPage(listOf(asset("P-1", 50.0))), 200))
        val repo = AssetRepository({ api }, nowMs = { now })
        repo.nearby(lat, lon)
        api.page = ApiFailure.Network(java.io.IOException("down"))
        now += AssetRepository.REUSE_MS
        val r = repo.nearby(lat, lon)
        assertFalse(r.fresh)
        assertEquals(listOf("P-1"), r.assets.map { it.externalId })
        val none = AssetRepository({ null }).nearby(lat, lon)
        assertFalse(none.fresh)
        assertTrue(none.assets.isEmpty())
    }

    @Test fun `a span is as near as its nearest corner`() {
        val line = Json.parseToJsonElement("""{"type":"LineString","coordinates":[[$lon,${lat + 0.01}],[$lon,${lat + 0.001}]]}""").jsonObject
        assertEquals(111.2, AssetRepository.nearestVertexM(line, lat, lon)!!, 0.5)
        assertNull(AssetRepository.nearestVertexM(null, lat, lon))
        assertNull(AssetRepository.nearestVertexM(Json.parseToJsonElement("""{"type":"Point"}""").jsonObject, lat, lon))
    }

    @Test fun `typing narrows the list`() {
        val list = listOf("P-4417", "P-4418", "P-5001").map { NearbyAsset(it, "pole", null, 1.0, null) }
        assertEquals(listOf("P-4417"), AssetRepository.filter(list, "pole four four one seven").map { it.externalId })
        assertEquals(listOf("P-4417", "P-4418"), AssetRepository.filter(list, "44").map { it.externalId })
        assertEquals(3, AssetRepository.filter(list, "").size)
    }
}
