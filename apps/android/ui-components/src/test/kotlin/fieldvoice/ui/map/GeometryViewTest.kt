package fieldvoice.ui.map

import fieldvoice.core.model.review.GeoPoint
import fieldvoice.core.model.review.GeoPolygon
import fieldvoice.core.model.review.GeoVerdict
import fieldvoice.core.model.review.ReportLocation
import fieldvoice.core.model.review.ReviewBundle
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.core.model.session.LocationProvider
import fieldvoice.core.model.session.TrailPoint
import fieldvoice.core.model.session.TrailTier
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 04 §3.3's rules on each geometry fixture, and the projection the drawing and the basemap share. */
class GeometryViewTest {
    private fun loc(name: String) = FieldVoiceJson.decodeFromString(
        ReviewBundle.serializer(),
        File(System.getProperty("fieldvoice.schemasDir"), "fixtures/review-bundle/$name.json").readText(),
    ).reports.single().location

    private val track = listOf(41.0 to -87.0, 41.001 to -87.001).mapIndexed { i, (lat, lon) ->
        TrailPoint(i.toLong(), 1, TrailTier.RAW, lat, lon, LocationProvider.FUSED)
    }

    @Test fun `a precise pin is solid with its radius printed and two fuzzy fills`() {
        val v = GeometryView.of(loc("hazard-pin"), emptyList(), userSet = false)
        assertEquals(MarkerStyle.SOLID, v.markerStyle)
        assertEquals("±20 ft", v.radiusLabel)
        assertEquals(listOf(95, 68), v.fuzzy.map { it.level })
        assertTrue(v.accessibility.startsWith("Within about 20 ft of the pin."))
    }

    @Test fun `a cloud has no marker, only its area and the number`() {
        val v = GeometryView.of(loc("cloud"), emptyList(), userSet = false)
        assertNull(v.marker)
        assertEquals(MarkerStyle.NONE, v.markerStyle)
        assertEquals("±490 ft", v.radiusLabel)
        assertTrue("centre of the area" in v.accessibility)
    }

    @Test fun `a cloud is drawn from the server's regions, holes and all, and circles only without them`() {
        fun square(d: Double) = listOf(listOf(-87.0 - d, 41.0 - d), listOf(-87.0 + d, 41.0 - d),
            listOf(-87.0 + d, 41.0 + d), listOf(-87.0 - d, 41.0 + d), listOf(-87.0 - d, 41.0 - d))
        val ring = ReportLocation(
            GeoVerdict.CLOUD, point = GeoPoint("Point", listOf(-87.0, 41.0)), radius68M = 40.0, radius95M = 70.0,
            region68 = GeoPolygon("Polygon", listOf(square(0.001), square(0.0005).reversed())),
            region95 = GeoPolygon("Polygon", listOf(square(0.002), square(0.0002).reversed())),
        )
        val v = GeometryView.of(ring, emptyList(), userSet = false)
        assertTrue(v.fuzzy.isEmpty())
        assertEquals(listOf(95 to 2, 68 to 2), v.regions.map { it.level to it.rings.size })
        assertEquals(10, v.extent().size)                      // each region's outside frames the view
        assertNull(v.marker)
        assertEquals("±130 ft", v.radiusLabel)

        val bare = GeometryView.of(ring.copy(region68 = null, region95 = GeoPolygon("Polygon", emptyList())), emptyList(), false)
        assertTrue(bare.regions.isEmpty())
        assertEquals(listOf(95, 68), bare.fuzzy.map { it.level })
    }

    @Test fun `a corridor is the road with an approx marker, candidates are lettered ghost pins`() {
        val c = GeometryView.of(loc("corridor"), emptyList(), userSet = false)
        assertEquals(5, c.corridor!!.line.size)
        assertEquals(MarkerStyle.APPROX, c.markerStyle)
        val k = GeometryView.of(loc("candidates"), emptyList(), userSet = false)
        assertEquals(listOf("A", "B"), k.candidates.map { it.label })
        assertNull(k.marker)
        assertEquals(GeoVerdict.CANDIDATES, k.verdict)
    }

    @Test fun `unresolved is a cloud around the worker, never a pin, and asks to be set`() {
        val v = GeometryView.of(loc("unresolved"), track, userSet = false)
        assertTrue(v.needsLocation)
        assertNull(v.marker)
        assertEquals(GeometryView.UNRESOLVED_RADIUS_M, v.fuzzy.single().radiusM)
        assertEquals(LatLon(41.001, -87.001), v.anchor)
        assertTrue(GeometryView.of(loc("unresolved"), emptyList(), userSet = false).extent().isEmpty())
    }

    @Test fun `a user-set pin is solid with no radius`() {
        val v = GeometryView.of(loc("cloud")!!.copy(verdict = GeoVerdict.PIN, radius68M = 0.0), emptyList(), userSet = true)
        assertEquals(MarkerStyle.SOLID, v.markerStyle)
        assertNull(v.radiusLabel)
        assertTrue(v.fuzzy.isEmpty())
    }

    @Test fun `distances are in US units`() {
        assertEquals("5 ft", GeometryView.distance(0.5))
        assertEquals("330 ft", GeometryView.distance(100.0))
        assertEquals("0.6 mi", GeometryView.distance(1000.0))
        assertEquals("12 mi", GeometryView.distance(20_000.0))
    }

    @Test fun `the fitted view holds every point inside the padding and maps back`() {
        val v = GeometryView.of(loc("corridor"), emptyList(), userSet = false)
        val p = assertNotNull(MapProjection.fit(v.extent(), 360f, 220f, 28f))
        for ((pt, _) in v.extent()) {
            val (x, y) = p.toDp(pt)
            assertTrue(x in 27f..333f && y in 27f..193f, "$pt at $x,$y")
            val back = p.fromDp(x, y)
            assertTrue(abs(back.lat - pt.lat) < 1e-7 && abs(back.lon - pt.lon) < 1e-7)
        }
        // A 6 m pin is not zoomed past street level.
        val pin = assertNotNull(MapProjection.fit(listOf(LatLon(41.0, -87.0) to 6.0), 360f, 220f, 28f))
        assertTrue(pin.metersToDp(MapProjection.MIN_SPAN_M, 41.0) <= 220f)
    }
}
