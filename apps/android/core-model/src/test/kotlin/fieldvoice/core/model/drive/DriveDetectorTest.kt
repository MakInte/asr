package fieldvoice.core.model.drive

import org.junit.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DriveDetectorTest {
    private fun s(seconds: Int) = seconds * 1_000_000_000L

    @Test fun `parked until one fix at driving speed`() {
        val d = DriveDetector()
        assertFalse(d.fix(s(0), 0.4))
        assertFalse(d.fix(s(1), 4.4), "below 10 mph is still parked (GPS jitter, walking, creeping)")
        assertTrue(d.fix(s(2), 4.5))
    }

    @Test fun `a red light keeps it moving, thirty slow seconds park it`() {
        val d = DriveDetector()
        d.fix(s(0), 12.0)
        for (t in 1..29) assertTrue(d.fix(s(t), 0.0), "stopped for ${t}s")
        assertFalse(d.fix(s(30), 0.0))
        assertFalse(d.fix(s(31), 2.0), "faster than walking but not driving: stays parked")
        assertTrue(d.fix(s(32), 6.0))
    }

    @Test fun `slow but not stopped keeps it moving`() {
        val d = DriveDetector()
        d.fix(s(0), 12.0)
        for (t in 1..60) assertTrue(d.fix(s(t), 2.0), "crawling in traffic at ${t}s")
    }

    @Test fun `no fix for two minutes reads as parked, fixes without speed don't count`() {
        val d = DriveDetector(DriveDetector.Params(stopMs = 600_000))
        d.fix(s(0), 12.0)
        assertTrue(d.fix(s(60), null))
        assertTrue(d.tick(s(119)))
        assertFalse(d.tick(s(120)))
        assertFalse(d.fix(s(121), Double.NaN))
    }
}
