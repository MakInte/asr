package fieldvoice.core.map

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PmtilesTest {
    private fun header(minLon: Double = -105.3, minLat: Double = 39.9, maxLon: Double = -104.6, maxLat: Double = 40.2, version: Int = 3): ByteArray {
        val b = ByteBuffer.allocate(Pmtiles.HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        b.put("PMTiles".toByteArray()); b.put(version.toByte())
        b.put(99, 1); b.put(100, 0); b.put(101, 14)
        b.putInt(102, (minLon * 1e7).toInt()); b.putInt(106, (minLat * 1e7).toInt())
        b.putInt(110, (maxLon * 1e7).toInt()); b.putInt(114, (maxLat * 1e7).toInt())
        b.put(118, 10)
        return b.array()
    }

    @Test fun `the header gives the territory's box and zooms`() {
        val info = assertNotNull(Pmtiles.parse(header()))
        assertEquals(-105.3, info.bounds.minLon, 1e-6)
        assertEquals(40.2, info.bounds.maxLat, 1e-6)
        assertEquals(0 to 14, info.minZoom to info.maxZoom)
        assertEquals(10, info.centerZoom)
        assertTrue(info.vector)
        assertTrue(info.bounds.contains(40.0, -105.0))
        assertFalse(info.bounds.contains(41.0, -105.0))
    }

    @Test fun `anything else is not a basemap`() {
        assertNull(Pmtiles.parse(header().copyOf(100)))
        assertNull(Pmtiles.parse(header(version = 2)))
        assertNull(Pmtiles.parse(header().also { it[0] = 'X'.code.toByte() }))
        assertNull(Pmtiles.parse(header(minLon = 10.0, maxLon = 10.0)))
        assertNull(Pmtiles.parse(ByteArray(Pmtiles.HEADER_BYTES)))
    }
}

class OfflineStyleTest {
    private fun parse(s: String) = Json.parseToJsonElement(s).jsonObject
    private fun JsonObject.layers() = getValue("layers").jsonArray.map { it.jsonObject }
    private fun JsonObject.str(k: String) = get(k)?.jsonPrimitive?.content

    @Test fun `the basemap style reads the local archive and nothing from outside`() {
        val s = OfflineStyle.basemap("/data/user/0/app/no_backup/map/basemap.pmtiles", "© OpenStreetMap")
        val style = parse(s)
        val src = style.getValue("sources").jsonObject
        assertEquals(setOf(OfflineStyle.SOURCE_BASEMAP), src.keys)
        assertEquals("pmtiles://file:///data/user/0/app/no_backup/map/basemap.pmtiles", src.getValue("basemap").jsonObject.str("url"))
        assertEquals("© OpenStreetMap", src.getValue("basemap").jsonObject.str("attribution"))
        assertFalse("http" in s, "no network URL anywhere")
        assertNull(style["glyphs"]); assertNull(style["sprite"])
        assertTrue(style.layers().none { it.str("type") == "symbol" }, "no labels: no glyphs offline")
        // Only Protomaps basemap layers.
        val known = setOf("earth", "landuse", "water", "buildings", "boundaries", "roads")
        assertTrue(style.layers().mapNotNull { it.str("source-layer") }.all { it in known })
    }

    @Test fun `the territory style adds zones, assets and the live sources, and every layer's source exists`() {
        val style = parse(OfflineStyle.territory("/m/basemap.pmtiles", "© OSM", "/m/assets.geojson", "/m/zones.geojson", listOf("ODbL OSM"), OfflineStyle.DARK))
        val src = style.getValue("sources").jsonObject
        assertEquals(setOf("basemap", "zones", "assets", "faults", "alerts", "me"), src.keys)
        assertEquals("file:///m/assets.geojson", src.getValue("assets").jsonObject.str("data"))
        assertEquals("ODbL OSM", src.getValue("assets").jsonObject.str("attribution"))
        val layers = style.layers()
        assertEquals(layers.size, layers.map { it.str("id") }.toSet().size, "layer ids are unique")
        layers.mapNotNull { it.str("source") }.forEach { assertTrue(it in src.keys, it) }
        assertEquals(OfflineStyle.ASSET_MIN_ZOOM, layers.first { it.str("id") == "asset-points" }["minzoom"]!!.jsonPrimitive.content.toInt())
        assertEquals("me", layers.last().str("id"), "the scouter is drawn on top")
        assertEquals("#101418", layers.first().getValue("paint").jsonObject.str("background-color"))
    }

    @Test fun `no assets or zones yet leaves their layers out`() {
        val style = parse(OfflineStyle.territory("/m/b.pmtiles", "a", assetsPath = null, zonesPath = null))
        assertEquals(setOf("basemap", "faults", "alerts", "me"), style.getValue("sources").jsonObject.keys)
        assertTrue(style.layers().none { it.str("source") == "assets" || it.str("source") == "zones" })
    }

    @Test fun `markers are GeoJSON points, longitude first, with their icon`() {
        val fc = parse(MapFeatures.points(listOf(MapMarker("hf_1", 40.1, -105.2, OfflineStyle.ICON_FAULT_OPEN))))
        val f = fc.getValue("features").jsonArray.single().jsonObject
        assertEquals(listOf("-105.2", "40.1"), f.getValue("geometry").jsonObject.getValue("coordinates").jsonArray.map { it.jsonPrimitive.content })
        assertEquals("fault-open", f.getValue("properties").jsonObject.str("icon"))
    }
}
