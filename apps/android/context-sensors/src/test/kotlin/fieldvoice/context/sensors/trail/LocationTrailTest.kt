package fieldvoice.context.sensors.trail

import fieldvoice.context.sensors.location.LocationRequestSpec
import fieldvoice.context.sensors.trail.TrailConfig.Companion.MINUTE
import fieldvoice.context.sensors.trail.TrailConfig.Companion.SECOND
import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.session.LocationMode
import fieldvoice.core.model.session.TrailPoint
import fieldvoice.core.model.session.TrailTier
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 08 §9.1 trail math: thinning keeps cum distance exact, boot-safe slicing, retention max(90 min, 50 km). */
class LocationTrailTest {
    private val mPerDegLat = Geo.EARTH_RADIUS_M * PI / 180

    private fun fix(tNs: Long, northM: Double, eastM: Double = 0.0, boot: Int = 1, acc: Double? = 5.0, utc: Long? = null) =
        LocationFix(
            tMono = MonoNanos(tNs), boot = boot,
            lat = 40.0 + northM / mPerDegLat,
            lon = -105.0 + eastM / (mPerDegLat * kotlin.math.cos(Math.toRadians(40.0))),
            accM = acc, fixUtcMs = utc,
        )

    /** Straight north at [speed] m/s, one fix every [stepS] seconds, for [durationS] seconds. */
    private fun LocationTrail.drive(speed: Double, stepS: Long, durationS: Long, boot: Int = 1, t0: Long = 0) {
        var t = 0L
        while (t <= durationS) {
            assertTrue(append(fix(t0 + t * SECOND, speed * t, boot = boot)) != null)
            t += stepS
        }
    }

    private val noThinning = TrailConfig(rawWindowNs = Long.MAX_VALUE)

    // ---- odometer -----------------------------------------------------------------------------

    @Test fun `odometer is haversine over raw fixes`() {
        val trail = LocationTrail()
        trail.drive(speed = 10.0, stepS = 1, durationS = 100)
        val pts = trail.snapshot()
        assertEquals(0.0, pts.first().cumDistM)
        var expected = 0.0
        for (i in 1 until pts.size) expected += Geo.haversineM(pts[i - 1].lat, pts[i - 1].lon, pts[i].lat, pts[i].lon)
        assertEquals(expected, pts.last().cumDistM!!, 1e-9)
        assertEquals(1000.0, trail.odometerM, 0.01)
    }

    @Test fun `inaccurate and impossible fixes are stored but add no distance`() {
        val trail = LocationTrail()
        trail.append(fix(0, 0.0))
        trail.append(fix(10 * SECOND, 100.0))
        val bad = trail.append(fix(20 * SECOND, 600.0, acc = 200.0))!! // acc > max(25, 2·5)
        assertEquals(100.0, bad.cumDistM!!, 0.01)
        val jump = trail.append(fix(21 * SECOND, 5_000.0))!! // 4.4 km in 11 s from the last counted fix
        assertEquals(100.0, jump.cumDistM!!, 0.01)
        // Next good fix counts from the last counted fix (100 m), not from the outliers.
        val good = trail.append(fix(30 * SECOND, 200.0))!!
        assertEquals(200.0, good.cumDistM!!, 0.01)
        assertEquals(5, trail.size)
    }

    @Test fun `stale and unusable fixes are dropped`() {
        val trail = LocationTrail()
        trail.append(fix(10 * SECOND, 0.0, boot = 2))
        assertNull(trail.append(fix(10 * SECOND, 1.0, boot = 2)))  // same time
        assertNull(trail.append(fix(5 * SECOND, 1.0, boot = 2)))   // older
        assertNull(trail.append(fix(99 * SECOND, 1.0, boot = 1)))  // older boot
        assertNull(trail.append(fix(20 * SECOND, 0.0).copy(boot = 2, lat = Double.NaN)))
        assertNull(trail.append(fix(20 * SECOND, 0.0).copy(boot = 2, lon = 181.0)))
        assertEquals(1, trail.size)
    }

    // ---- thinning ----------------------------------------------------------------------------

    @Test fun `douglas-peucker keeps cumulative distance exact`() {
        val trail = LocationTrail()
        // 30 min at 1 Hz, walking north and weaving ±20 m east-west.
        for (t in 0L..1800L) trail.append(fix(t * SECOND, 1.4 * t, eastM = 20 * sin(t / 60.0)))
        val before = trail.snapshot().associateBy { it.tMonoNs }
        val odo = trail.odometerM

        val now = TrailInstant(1, MonoNanos(1800 * SECOND))
        trail.compact(now)
        val after = trail.snapshot()

        assertEquals(odo, trail.odometerM)
        after.forEach { p -> assertEquals(before.getValue(p.tMonoNs).copy(tier = p.tier), p, "point changed except tier") }
        assertEquals(before.getValue(0).cumDistM, after.first().cumDistM)
        // The last 10 min stay raw and complete; older survivors are thinned.
        val cutoff = 1800 * SECOND - 10 * MINUTE
        assertEquals(before.keys.count { it >= cutoff }, after.count { it.tMonoNs >= cutoff })
        assertTrue(after.filter { it.tMonoNs >= cutoff }.all { it.tier == TrailTier.RAW })
        val old = after.filter { it.tMonoNs < cutoff }
        assertTrue(old.all { it.tier == TrailTier.THINNED })
        assertTrue(old.size < before.keys.count { it < cutoff } / 10, "thinned to ${old.size}")
        assertEquals(0L, after.first().tMonoNs)

        // A second compaction later is stable: survivors keep their values.
        trail.compact(TrailInstant(1, MonoNanos(1800 * SECOND + 5 * MINUTE)))
        trail.snapshot().forEach { p -> assertEquals(before.getValue(p.tMonoNs).cumDistM, p.cumDistM) }
    }

    @Test fun `straight line collapses to its ends and a corner survives`() {
        val trail = LocationTrail()
        for (t in 0L..100L) trail.append(fix(t * SECOND, 5.0 * t))                 // north 500 m
        for (t in 1L..100L) trail.append(fix((100 + t) * SECOND, 500.0, eastM = 5.0 * t)) // then east 500 m
        trail.compact(TrailInstant(1, MonoNanos(200 * SECOND + 11 * MINUTE)))
        assertEquals(listOf(0L, 100 * SECOND, 200 * SECOND), trail.snapshot().map { it.tMonoNs })
        assertEquals(1000.0, trail.snapshot().last().cumDistM!!, 0.1)
    }

    @Test fun `points beside a time gap, session boundaries and the open session survive`() {
        val trail = LocationTrail()
        for (t in 0L..100L) trail.append(fix(t * SECOND, 5.0 * t))
        for (t in 300L..400L) trail.append(fix(t * SECOND, 5.0 * t)) // 200 s gap
        val now = TrailInstant(1, MonoNanos(400 * SECOND + 11 * MINUTE))
        trail.compact(
            now,
            rawWindows = listOf(TrailWindow(1, MonoNanos(350 * SECOND), MonoNanos(360 * SECOND))),
            keepNear = listOf(TrailInstant(1, MonoNanos(40 * SECOND + 200_000_000))),
        )
        val kept = trail.snapshot()
        val times = kept.map { it.tMonoNs / SECOND }
        assertTrue(times.containsAll(listOf(0L, 40L, 100L, 300L, 400L)), "$times")
        assertTrue(times.containsAll((350L..360L).toList()), "$times")
        assertTrue(kept.filter { it.tMonoNs / SECOND in 350..360 }.all { it.tier == TrailTier.RAW })
        assertTrue(kept.filter { it.tMonoNs / SECOND !in 350..360 }.all { it.tier == TrailTier.THINNED })
    }

    @Test fun `epsilon follows median accuracy`() {
        // Zig-zag ±10 m: kept with good fixes (ε = 8 m), flattened when the median accuracy is 60 m (ε = 30 m).
        fun run(acc: Double): Int {
            val trail = LocationTrail(TrailConfig(accFloorM = 1000.0))
            for (t in 0L..200L) trail.append(fix(t * SECOND, 5.0 * t, eastM = if (t % 20 < 10) 10.0 else -10.0, acc = acc))
            trail.compact(TrailInstant(1, MonoNanos(200 * SECOND + 11 * MINUTE)))
            return trail.size
        }
        assertTrue(run(5.0) > 10)
        assertEquals(2, run(60.0))
    }

    // ---- retention ---------------------------------------------------------------------------

    @Test fun `retention by time when 50 km is closer than 90 min`() {
        val trail = LocationTrail(noThinning)
        trail.drive(speed = 25.0, stepS = 30, durationS = 3 * 3600) // 270 km; 50 km ≈ 33 min
        val now = 3 * 3600 * SECOND
        trail.compact(TrailInstant(1, MonoNanos(now)))
        assertEquals(now - 90 * MINUTE, trail.snapshot().first().tMonoNs) // boundary inclusive
        assertEquals(181, trail.size)
    }

    @Test fun `retention by distance when 50 km reaches back further than 90 min`() {
        val trail = LocationTrail(noThinning)
        trail.drive(speed = 5.0, stepS = 30, durationS = 3 * 3600) // 54 km; 50 km ≈ 167 min
        val before = trail.snapshot()
        val odo = trail.odometerM
        trail.compact(TrailInstant(1, MonoNanos(3 * 3600 * SECOND)))
        val first = trail.snapshot().first()
        assertTrue(first.cumDistM!! >= odo - 50_000)
        val dropped = before[before.indexOfFirst { it.tMonoNs == first.tMonoNs } - 1]
        assertTrue(dropped.cumDistM!! < odo - 50_000)
        assertTrue(3 * 3600 * SECOND - first.tMonoNs > 160 * MINUTE)
    }

    @Test fun `retention is capped at 4 h`() {
        val trail = LocationTrail(noThinning)
        trail.drive(speed = 2.0, stepS = 60, durationS = 5 * 3600) // 36 km, all within 50 km
        val now = 5 * 3600 * SECOND
        trail.compact(TrailInstant(1, MonoNanos(now)))
        assertEquals(now - 240 * MINUTE, trail.snapshot().first().tMonoNs)
    }

    @Test fun `earlier boots are aged by utc or dropped`() {
        val trail = LocationTrail(noThinning)
        trail.append(fix(1_000 * SECOND, 0.0, boot = 1, utc = 1_000_000))   // 2 h before now by UTC
        trail.append(fix(2_000 * SECOND, 10.0, boot = 1))                   // no UTC: age unknown
        trail.append(fix(5 * SECOND, 20.0, boot = 2))
        trail.compact(TrailInstant(2, MonoNanos(10 * SECOND)), nowUtcMs = 1_000_000 + 2 * 3600 * 1000)
        assertEquals(listOf(1, 2), trail.snapshot().map { it.boot })
        trail.compact(TrailInstant(2, MonoNanos(10 * SECOND)), nowUtcMs = 1_000_000 + 5 * 3600 * 1000)
        assertEquals(listOf(2), trail.snapshot().map { it.boot })
    }

    // ---- boots and slicing -------------------------------------------------------------------

    @Test fun `a reboot adds no distance and slices never mix boots`() {
        val trail = LocationTrail()
        trail.drive(speed = 10.0, stepS = 10, durationS = 600, boot = 1, t0 = 50_000 * SECOND) // mono far ahead
        val odo1 = trail.odometerM
        trail.append(fix(30 * SECOND, 10_000.0, boot = 2)) // after reboot, 4 km away, small mono
        assertEquals(odo1, trail.odometerM)
        trail.append(fix(40 * SECOND, 10_010.0, boot = 2))
        assertEquals(odo1 + 10.0, trail.odometerM, 0.01)

        // A window on boot 2's clock that numerically overlaps nothing in boot 1 still never returns boot-1 points.
        val s2 = trail.slice(2, MonoNanos(0), MonoNanos(Long.MAX_VALUE))
        assertEquals(listOf(2, 2), s2.points.map { it.boot })
        assertEquals(61, s2.earlierBootPoints)
        val s1 = trail.slice(1, MonoNanos(0), MonoNanos(Long.MAX_VALUE))
        assertEquals(61, s1.points.size)
        assertEquals(0, s1.earlierBootPoints)
    }

    @Test fun `session slice is t_start minus 90 min to t_end inclusive`() {
        val trail = LocationTrail(noThinning)
        trail.drive(speed = 1.0, stepS = 30, durationS = 3 * 3600)
        val tStart = MonoNanos(150 * MINUTE)
        val tEnd = MonoNanos(152 * MINUTE)
        val s = trail.sessionSlice(1, tStart, tEnd)
        assertEquals(60 * MINUTE, s.points.first().tMonoNs)
        assertEquals(152 * MINUTE, s.points.last().tMonoNs)
        assertEquals(92 * 2 + 1, s.points.size)
        // Early sessions clamp the window at 0.
        assertEquals(0L, trail.sessionSlice(1, MonoNanos(10 * MINUTE), MonoNanos(11 * MINUTE)).from.value)
    }

    @Test fun `slice keeps thinned and raw points with their distance`() {
        val trail = LocationTrail()
        for (t in 0L..1800L) trail.append(fix(t * SECOND, 1.4 * t, eastM = 20 * sin(t / 60.0)))
        trail.compact(TrailInstant(1, MonoNanos(1800 * SECOND)))
        val s = trail.sessionSlice(1, MonoNanos(1700 * SECOND), MonoNanos(1800 * SECOND))
        assertEquals(setOf(TrailTier.RAW, TrailTier.THINNED), s.points.map(TrailPoint::tier).toSet())
        assertTrue(s.points.zipWithNext().all { (a, b) -> a.cumDistM!! <= b.cumDistM!! && a.tMonoNs < b.tMonoNs })
    }

    // ---- request table -----------------------------------------------------------------------

    @Test fun `request specs match 08 section 5_1`() {
        val idle = LocationRequestSpec.forMode(LocationMode.IDLE)
        assertTrue(!idle.highAccuracy && idle.intervalMs in 30_000..60_000 && idle.maxUpdateDelayMs > 0)
        val rec = LocationRequestSpec.forMode(LocationMode.RECORDING)
        assertTrue(rec.highAccuracy && rec.intervalMs == 1_000L && rec.minUpdateIntervalMs == 1_000L && rec.maxUpdateDelayMs == 0L)
    }
}
