package fieldvoice.ui.review

import fieldvoice.core.model.session.LocationProvider
import fieldvoice.core.model.session.TrailPoint
import fieldvoice.core.model.session.TrailTier
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReviewModelMovementTest {
    private val lat0 = 39.7392
    private val lon0 = -104.9903
    private val mPerDegLat = 111_195.0

    private fun pt(i: Int, northM: Double, acc: Double? = 10.0) = TrailPoint(
        tMonoNs = i * 1_000_000_000L, boot = 1, tier = TrailTier.RAW,
        lat = lat0 + northM / mPerDegLat, lon = lon0, provider = LocationProvider.FUSED, accM = acc,
    )

    @Test fun `a phone that sits still is not reported as moving`() {
        // GPS jitter: fixes wander ±8 m around one spot, each 10 m accurate.
        val wobble = listOf(0.0, 8.0, -6.0, 7.0, -8.0, 5.0, -7.0, 8.0, -5.0, 6.0, -8.0, 7.0)
        val (meters, _) = assertNotNull(ReviewModel.movement(wobble.mapIndexed { i, n -> pt(i, n) }))
        assertTrue(meters < 15.0, "jitter counted as $meters m")
    }

    @Test fun `real movement is counted in full`() {
        // Walking north 2 m/s for 60 s, fixes every second, 5 m accurate.
        val (meters, speed) = assertNotNull(ReviewModel.movement((0..60).map { pt(it, it * 2.0, acc = 5.0) }))
        assertEquals(120.0, meters, 6.0)
        assertEquals(2.0, assertNotNull(speed), 0.1)
    }

    @Test fun `fixes without accuracy still count`() {
        val (meters, _) = assertNotNull(ReviewModel.movement((0..10).map { pt(it, it * 20.0, acc = null) }))
        assertEquals(200.0, meters, 1.0)
    }

    @Test fun `one fix is no movement`() {
        assertNull(ReviewModel.movement(listOf(pt(0, 0.0))))
    }
}
