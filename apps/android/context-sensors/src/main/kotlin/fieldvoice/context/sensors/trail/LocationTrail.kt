package fieldvoice.context.sensors.trail

import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.session.TrailPoint
import fieldvoice.core.model.session.TrailTier
import kotlin.math.abs
import kotlin.math.max

/** A mono instant, which only means something together with its boot. */
data class TrailInstant(val boot: Int, val mono: MonoNanos)

/** A closed mono interval `[from, to]` within one boot. */
data class TrailWindow(val boot: Int, val from: MonoNanos, val to: MonoNanos) {
    init { require(from <= to) { "from > to" } }
    operator fun contains(p: TrailPoint) = p.boot == boot && p.tMonoNs in from.value..to.value
}

/**
 * Points of one boot in `[from, to]`. Points from other boots are never mixed in (their mono times
 * are on another clock); [earlierBootPoints] says how many retained points from earlier boots were
 * left out, so the caller can note the hole instead of losing it silently.
 */
data class TrailSlice(
    val boot: Int,
    val from: MonoNanos,
    val to: MonoNanos,
    val points: List<TrailPoint>,
    val earlierBootPoints: Int,
)

/** 08 §5.2 numbers. Every duration is in mono nanoseconds. */
data class TrailConfig(
    /** Fixes this recent stay RAW. */
    val rawWindowNs: Long = 10 * MINUTE,
    val retainNs: Long = 90 * MINUTE,
    val retainDistanceM: Double = 50_000.0,
    /** Hard cap on age, whatever the distance rule says. */
    val retainCapNs: Long = 4 * 60 * MINUTE,
    /** Points next to a gap longer than this are always kept by thinning. */
    val gapNs: Long = 90 * SECOND,
    /** Douglas–Peucker epsilon = max(this, median accuracy / 2). */
    val minEpsilonM: Double = 8.0,
    /** Odometer: a fix adds distance only if `acc ≤ max(this, 2·prev.acc)` ... */
    val accFloorM: Double = 25.0,
    /** ... and the implied speed is at most this. */
    val maxSpeedMps: Double = 70.0,
    /** Per-session slice starts this long before the session (07 §5.3). */
    val sessionLookbackNs: Long = 90 * MINUTE,
) {
    companion object {
        const val SECOND = MonoNanos.PER_SECOND
        const val MINUTE = 60 * SECOND
    }
}

/**
 * The rolling location trail of one shift (08 §5.2): pure and in memory, thread-safe.
 * Persistence (Room, `TrailStore`) wraps this later; the math lives here.
 *
 * - **Odometer first.** [append] computes `cum_dist_m` on RAW fixes with haversine. A fix adds
 *   distance only if its accuracy is at most `max(25 m, 2 × previous fix's accuracy)` and the speed
 *   implied from the last *counted* fix is ≤ 70 m/s; otherwise it is stored with the odometer
 *   unchanged. Thinning never recomputes `cum_dist_m`, so distance along the trail stays exact.
 * - **Boots.** Fixes are kept in arrival order. A fix from a new boot starts a new mono clock; it
 *   adds no distance (the path while the phone was off is unknown). Stale fixes (same boot and not
 *   newer than the last, or an older boot) are dropped.
 * - **[compact]**: retention, then Douglas–Peucker on RAW points older than 10 min.
 */
class LocationTrail(val config: TrailConfig = TrailConfig()) {
    private val lock = Any()
    private val points = ArrayList<TrailPoint>()
    /** Last fix that counted toward the odometer. */
    private var odoRef: TrailPoint? = null
    private var last: TrailPoint? = null

    /** Distance travelled since the shift started, in metres. */
    val odometerM: Double get() = synchronized(lock) { odoRef?.cumDistM ?: 0.0 }

    val size: Int get() = synchronized(lock) { points.size }

    fun snapshot(): List<TrailPoint> = synchronized(lock) { points.toList() }

    /** Adds a RAW point. Returns it, or null when the fix was unusable or stale. */
    fun append(fix: LocationFix): TrailPoint? = synchronized(lock) {
        if (!fix.isUsable) return null
        val prev = last
        if (prev != null && (fix.boot < prev.boot || (fix.boot == prev.boot && fix.tMono.value <= prev.tMonoNs))) return null
        val ref = odoRef
        val counts: Boolean
        val cum: Double
        when {
            ref == null -> { counts = true; cum = 0.0 }
            ref.boot != fix.boot -> { counts = true; cum = ref.cumDistM!! }
            else -> {
                val d = Geo.haversineM(ref.lat, ref.lon, fix.lat, fix.lon)
                val dtS = (fix.tMono.value - ref.tMonoNs).toDouble() / TrailConfig.SECOND
                val prevAcc = prev?.takeIf { it.boot == fix.boot }?.accM
                val accLimit = max(config.accFloorM, 2 * (prevAcc ?: 0.0))
                val accOk = fix.accM == null || fix.accM <= accLimit
                val speedOk = d / dtS <= config.maxSpeedMps
                counts = accOk && speedOk
                cum = if (counts) ref.cumDistM!! + d else ref.cumDistM!!
            }
        }
        val p = fix.toPoint(cum)
        points.add(p)
        last = p
        if (counts) odoRef = p
        p
    }

    /**
     * Retention then thinning, run every few minutes (08 §5.2).
     *
     * @param now the current instant; points of other boots are aged by [nowUtcMs] − `fix_utc_ms`
     *   when both are known, and are otherwise treated as older than the cap (dropped).
     * @param rawWindows intervals whose points stay RAW (the open recording session).
     * @param keepNear instants (session starts and ends) whose closest point (same boot) survives thinning.
     */
    fun compact(
        now: TrailInstant,
        nowUtcMs: Long? = null,
        rawWindows: List<TrailWindow> = emptyList(),
        keepNear: List<TrailInstant> = emptyList(),
    ): Unit = synchronized(lock) {
        retain(now, nowUtcMs)
        thin(now, nowUtcMs, rawWindows, keepNear)
    }

    /** All points of [boot] in `[from, to]`, in time order. */
    fun slice(boot: Int, from: MonoNanos, to: MonoNanos): TrailSlice = synchronized(lock) {
        require(from <= to) { "from > to" }
        TrailSlice(
            boot = boot, from = from, to = to,
            points = points.filter { it.boot == boot && it.tMonoNs in from.value..to.value },
            earlierBootPoints = points.count { it.boot < boot },
        )
    }

    /** The `trail.jsonl` slice for a session: `[t_start − 90 min, t_end]` (07 §5.3). */
    fun sessionSlice(boot: Int, tStart: MonoNanos, tEnd: MonoNanos): TrailSlice =
        slice(boot, MonoNanos(max(0L, tStart.value - config.sessionLookbackNs)), tEnd)

    /** Drops everything (shift end, purge). */
    fun clear(): Unit = synchronized(lock) {
        points.clear()
        odoRef = null
        last = null
    }

    // ---- internals --------------------------------------------------------------------------

    private fun ageNs(p: TrailPoint, now: TrailInstant, nowUtcMs: Long?): Long = when {
        p.boot == now.boot -> now.mono.value - p.tMonoNs
        nowUtcMs != null && p.fixUtcMs != null -> (nowUtcMs - p.fixUtcMs!!) * MonoNanos.PER_MS
        else -> Long.MAX_VALUE
    }

    /** Keeps points younger than 90 min or within the last 50 km, whichever reaches further back; never older than 4 h. */
    private fun retain(now: TrailInstant, nowUtcMs: Long?) {
        val distFloor = (odoRef?.cumDistM ?: 0.0) - config.retainDistanceM
        points.retainAll { p ->
            val age = ageNs(p, now, nowUtcMs)
            age <= config.retainCapNs && (age <= config.retainNs || p.cumDistM!! >= distFloor)
        }
    }

    private fun thin(now: TrailInstant, nowUtcMs: Long?, rawWindows: List<TrailWindow>, keepNear: List<TrailInstant>) {
        val n = points.size
        if (n == 0) return
        val candidate = BooleanArray(n) { i ->
            val p = points[i]
            p.tier == TrailTier.RAW &&
                ageNs(p, now, nowUtcMs) > config.rawWindowNs &&
                rawWindows.none { p in it }
        }
        if (candidate.none { it }) return

        // The closest point to each session boundary must survive. Runs also end at every time gap
        // and boot change (below), and a run's ends are always kept, so points beside a gap survive.
        val forced = BooleanArray(n)
        keepNear.forEach { t ->
            points.indices.filter { points[it].boot == t.boot }
                .minByOrNull { abs(points[it].tMonoNs - t.mono.value) }
                ?.let { forced[it] = true }
        }

        val accs = points.indices.filter { candidate[it] }.mapNotNull { points[it].accM }.sorted()
        val median = if (accs.isEmpty()) 0.0 else if (accs.size % 2 == 1) accs[accs.size / 2] else (accs[accs.size / 2 - 1] + accs[accs.size / 2]) / 2
        val epsilon = max(config.minEpsilonM, median / 2)

        val keep = BooleanArray(n) { !candidate[it] }
        var i = 0
        while (i < n) {
            if (!candidate[i]) { i++; continue }
            // A run of candidates within one boot and without a gap; it is split again at forced points.
            var start = i
            var j = i
            while (j + 1 < n && candidate[j + 1] && continuous(points[j], points[j + 1])) j++
            // Anchor on an already-thinned neighbour, so a new batch joins the old line smoothly.
            if (start > 0 && points[start - 1].tier == TrailTier.THINNED && continuous(points[start - 1], points[start])) start -= 1
            var segStart = start
            for (k in start..j) {
                if (k == j || (k > segStart && forced[k])) {
                    simplify(segStart, k, epsilon, keep)
                    segStart = k
                }
            }
            i = j + 1
        }

        val out = ArrayList<TrailPoint>(n)
        for (k in 0 until n) {
            if (!keep[k]) continue
            out.add(if (candidate[k]) points[k].copy(tier = TrailTier.THINNED) else points[k])
        }
        points.clear()
        points.addAll(out)
    }

    private fun continuous(a: TrailPoint, b: TrailPoint) = a.boot == b.boot && b.tMonoNs - a.tMonoNs <= config.gapNs

    private fun simplify(a: Int, b: Int, epsilon: Double, keep: BooleanArray) {
        val seg = points.subList(a, b + 1)
        val kept = douglasPeucker(
            DoubleArray(seg.size) { seg[it].lat },
            DoubleArray(seg.size) { seg[it].lon },
            epsilon,
        )
        kept.forEachIndexed { idx, k -> if (k) keep[a + idx] = true }
    }
}
