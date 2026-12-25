package fieldvoice.core.faults

import org.junit.Test
import kotlin.math.cos
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ApproachAlerterTest {
    private val lat0 = 41.88
    private val lon0 = -87.63

    /** A point [north] and [east] metres from the origin. */
    private fun at(north: Double, east: Double = 0.0, t: Long = 0) = Position(
        lat0 + north / 111_195.0,
        lon0 + east / (111_195.0 * cos(Math.toRadians(lat0))),
        t,
    )

    private fun fault(id: String, north: Double, east: Double = 0.0, label: String = "Downed wire") =
        at(north, east).let { WatchedFault(id, it.lat, it.lon, label) }

    /** Driving north from [from] to [to] metres, a fix every [step] metres. */
    private fun drive(from: Int, to: Int, step: Int = 10) = (from..to step step).mapIndexed { i, n -> at(n.toDouble(), t = i * 1000L) }

    @Test fun `a fault ahead alerts once, within 500 ft, with its distance`() {
        val alerter = ApproachAlerter()
        val faults = listOf(fault("f1", 400.0))
        val heard = mutableListOf<ApproachAlert>()
        val track = drive(0, 400)
        for (n in 2..track.size) heard += alerter.check(track.take(n), faults)
        assertEquals(1, heard.size, "once per fault per shift")
        val a = heard.single()
        assertEquals("f1", a.faultId)
        assertTrue(a.distanceM in 140.0..152.4, "first alert just inside 500 ft: ${a.distanceM}")
        assertEquals("Downed wire, about 500 feet ahead", a.spoken)
    }

    @Test fun `a fault behind or off to the side does not alert, one close by does`() {
        val alerter = ApproachAlerter()
        val track = drive(0, 100)
        val faults = listOf(
            fault("behind", -40.0),
            fault("side", 100.0, east = 120.0),
            fault("close", 100.0, east = 20.0),
        )
        assertEquals(listOf("close"), alerter.check(track, faults).map { it.faultId })
    }

    @Test fun `standing still, only a fault within 100 ft alerts, and a new shift alerts again`() {
        val alerter = ApproachAlerter()
        val still = listOf(at(0.0, t = 0), at(1.0, t = 5_000))
        val faults = listOf(fault("near", 25.0), fault("mid", 120.0))
        val first = alerter.check(still, faults)
        assertEquals(listOf("near"), first.map { it.faultId })
        assertEquals("Downed wire, about 100 feet away", first.single().spoken)
        assertTrue(alerter.check(still, faults).isEmpty())
        alerter.reset()
        assertEquals(listOf("near"), alerter.check(still, faults).map { it.faultId })
    }

    @Test fun `distances are spoken in feet, then miles`() {
        assertEquals("about 50 feet", FaultGeo.spokenDistance(3.0))
        assertEquals("about 500 feet", FaultGeo.spokenDistance(150.0))
        assertEquals("about 1.2 miles", FaultGeo.spokenDistance(1_950.0))
    }

    @Test fun `bearings and the angle between them`() {
        assertEquals(0.0, FaultGeo.bearingDeg(lat0, lon0, at(100.0).lat, lon0), 0.01)
        assertEquals(90.0, at(0.0, 100.0).let { FaultGeo.bearingDeg(lat0, lon0, it.lat, it.lon) }, 0.01)
        assertEquals(20.0, FaultGeo.angleBetween(350.0, 10.0), 1e-9)
        assertEquals(180.0, FaultGeo.angleBetween(0.0, 180.0), 1e-9)
    }
}
