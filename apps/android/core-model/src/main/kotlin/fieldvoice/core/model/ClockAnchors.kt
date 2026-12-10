package fieldvoice.core.model

import fieldvoice.core.model.session.AnchorReason
import fieldvoice.core.model.session.EventBody
import fieldvoice.core.model.session.SessionEvent

/** The latest GPS-provider fix: `Location.getTime()` and `Location.getElapsedRealtimeNanos()`. */
data class GnssFix(val utcMs: Long, val fixMono: MonoNanos)

/**
 * Decides when to write `clock_anchor` events and builds them (08 §4.6).
 *
 * Rule:
 * - [poll] returns a `periodic` anchor when at least [periodNs] (60 s) of *mono* time has passed
 *   since the last anchor of any reason; otherwise null. Call it from any regular tick.
 * - [anchor] always returns one, for `session_open`, `session_close`, `clock_change` (time set or
 *   time zone change) and `state` (entering Starting). Each anchor restarts the periodic timer.
 * - The first [poll] with no anchor yet emits immediately.
 * - `gnss_utc_ms`/`gnss_fix_mono_ns` are included only if the fix is under [gnssMaxAgeNs] (10 s) old.
 *
 * The schedule runs on mono time only, so a wall-clock jump never shifts or skips it.
 * `seq` belongs to whoever appends to events.jsonl, so callers pass it in. Not thread-safe:
 * drive it from the one thread that writes events.
 */
class ClockAnchorPolicy(
    private val clock: MonoClock,
    private val zoneId: () -> String,
    private val latestGnss: () -> GnssFix? = { null },
    val periodNs: Long = 60 * MonoNanos.PER_SECOND,
    val gnssMaxAgeNs: Long = 10 * MonoNanos.PER_SECOND,
) {
    var lastAnchorAt: MonoNanos? = null
        private set

    /** When the next periodic anchor is due (mono); null means now. */
    fun nextDue(): MonoNanos? = lastAnchorAt?.plus(periodNs)

    fun poll(seq: Long): SessionEvent? {
        val due = nextDue()
        return if (due == null || clock.mono() >= due) anchor(AnchorReason.PERIODIC, seq) else null
    }

    fun anchor(reason: AnchorReason, seq: Long): SessionEvent {
        val now = clock.mono()
        val gnss = latestGnss()?.takeIf { now - it.fixMono in 0..<gnssMaxAgeNs }
        val wall = clock.wallMillis()
        lastAnchorAt = now
        return SessionEvent(
            seq = seq,
            tMonoNs = now.value,
            boot = clock.bootCount(),
            tUtcMs = wall,
            body = EventBody.ClockAnchor(
                utcMs = wall,
                tz = zoneId(),
                reason = reason,
                gnssUtcMs = gnss?.utcMs,
                gnssFixMonoNs = gnss?.fixMono?.value,
            ),
        )
    }
}

/**
 * Maps mono time to UTC from `clock_anchor` events; the server mirrors this rule.
 *
 * Rule (latest anchor):
 * - Only anchors from the same boot are used; mono time from another boot has no mapping (null).
 * - Each anchor gives one point (mono, utc). If it has a GNSS fix the point is
 *   (`gnss_fix_mono_ns`, `gnss_utc_ms`), since GNSS time does not depend on the phone's clock
 *   setting; otherwise (`t_mono_ns`, `utc_ms`).
 * - `utc(t) = point.utc + (t − point.mono) / 1e6` (floor) using the latest point at or before t;
 *   for t before the first point, the first point.
 *
 * So after a clock jump (followed by a `clock_change` anchor) times before the jump keep the
 * old mapping and times after it take the new one. Mono timestamps themselves never change.
 */
class MonoUtcMapper(anchors: Iterable<SessionEvent>) {
    private data class Point(val mono: Long, val utc: Long)

    private val byBoot: Map<Int, List<Point>> = anchors
        .mapNotNull { e ->
            val b = e.body as? EventBody.ClockAnchor ?: return@mapNotNull null
            val p = if (b.gnssUtcMs != null && b.gnssFixMonoNs != null) Point(b.gnssFixMonoNs, b.gnssUtcMs)
            else Point(e.tMonoNs, b.utcMs)
            e.boot to p
        }
        .groupBy({ it.first }, { it.second })
        .mapValues { (_, ps) -> ps.sortedBy { it.mono } }

    fun utcMillis(boot: Int, mono: MonoNanos): Long? {
        val points = byBoot[boot] ?: return null
        val t = mono.value
        // Binary search for the last point with point.mono <= t.
        var lo = 0
        var hi = points.size - 1
        var best = 0
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (points[mid].mono <= t) { best = mid; lo = mid + 1 } else hi = mid - 1
        }
        val p = points[best]
        return p.utc + Math.floorDiv(t - p.mono, MonoNanos.PER_MS)
    }
}
