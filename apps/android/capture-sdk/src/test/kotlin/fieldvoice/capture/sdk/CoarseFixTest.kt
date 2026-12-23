package fieldvoice.capture.sdk

import fieldvoice.core.model.session.LocationProvider
import fieldvoice.core.model.session.TrailPoint
import fieldvoice.core.model.session.TrailTier
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Rscribe T7.12: the live position is coarsened before it leaves the phone. */
class CoarseFixTest {
    private fun point(accM: Double?, fixUtcMs: Long?) = TrailPoint(
        tMonoNs = 1, boot = 1, tier = TrailTier.RAW, lat = 39.7392358, lon = -104.990251,
        provider = LocationProvider.FUSED, accM = accM, fixUtcMs = fixUtcMs,
    )

    @Test fun `four decimals and never finer than eleven metres`() {
        val c = coarse(point(accM = 3.0, fixUtcMs = 1_798_000_000_000))
        assertEquals(39.7392, c.lat)
        assertEquals(-104.9903, c.lon)
        assertEquals(11.0, c.accM)
        assertEquals("2026-12-23T04:26:40Z", c.fixAt)
    }

    @Test fun `a worse accuracy is kept and missing fields stay missing`() {
        val c = coarse(point(accM = 40.0, fixUtcMs = null))
        assertEquals(40.0, c.accM)
        assertNull(c.fixAt)
        assertNull(coarse(point(accM = null, fixUtcMs = null)).accM)
    }
}
