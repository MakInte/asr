package fieldvoice.core.workorders

import kotlin.math.abs

/** A work order's ETR (estimated time of restoration) to watch; [label] names it aloud ("Wire down, unguarded"). */
data class EtrTimer(val workOrderId: String, val etrUtcMs: Long, val label: String)

enum class EtrCue { WARNING, EXPIRED }

/** Say [spoken] with the warning earcon first. */
data class EtrReminder(val workOrderId: String, val cue: EtrCue, val spoken: String)

/**
 * The audible ETR reminders (plan 14 T6.19, 15 APP-GDE-2): one [EtrCue.WARNING] when the ETR is
 * [warnBeforeMs] away (15 minutes), one [EtrCue.EXPIRED] when it passes. Each once per ETR value: setting a
 * new ETR arms both again. A timer first seen inside the warning window warns at once; one first seen past
 * its ETR says only that it passed. One instance per shift. Not thread-safe: called on one thread.
 */
class EtrReminders(private val warnBeforeMs: Long = WARN_BEFORE_MS) {
    private val said = HashSet<Triple<String, Long, EtrCue>>()

    fun due(timers: List<EtrTimer>, nowUtcMs: Long): List<EtrReminder> = timers.mapNotNull { t ->
        val left = t.etrUtcMs - nowUtcMs
        val cue = when {
            left <= 0 -> EtrCue.EXPIRED
            left <= warnBeforeMs -> EtrCue.WARNING
            else -> return@mapNotNull null
        }
        if (!said.add(Triple(t.workOrderId, t.etrUtcMs, cue))) return@mapNotNull null
        if (cue == EtrCue.EXPIRED) said += Triple(t.workOrderId, t.etrUtcMs, EtrCue.WARNING)
        EtrReminder(t.workOrderId, cue, spoken(t, cue, left))
    }

    companion object {
        const val WARN_BEFORE_MS = 15 * 60_000L

        fun spoken(t: EtrTimer, cue: EtrCue, leftMs: Long): String = when (cue) {
            EtrCue.WARNING -> "ETR in ${EtrCountdown.spoken(leftMs)} for ${t.label}"
            EtrCue.EXPIRED -> "ETR reached for ${t.label}. Update it if the work isn't done"
        }
    }
}

/** How an ETR reads on screen and aloud. Minutes round up while time is left, so "1 min" shows until it passes. */
object EtrCountdown {
    private fun minutes(ms: Long): Long = if (ms > 0) (ms + 59_999) / 60_000 else abs(ms) / 60_000

    /** "1 h 25 min left", "12 min left", "5 min over". */
    fun short(leftMs: Long): String {
        val m = minutes(leftMs)
        val text = if (m >= 60) "${m / 60} h ${m % 60} min" else "$m min"
        return if (leftMs > 0) "$text left" else "$text over"
    }

    /** "1 hour 25 minutes", "15 minutes", "1 minute". */
    fun spoken(leftMs: Long): String {
        val m = minutes(leftMs)
        val h = m / 60
        val min = m % 60
        val hours = if (h == 0L) null else if (h == 1L) "1 hour" else "$h hours"
        val mins = if (min == 0L && h > 0) null else if (min == 1L) "1 minute" else "$min minutes"
        return listOfNotNull(hours, mins).joinToString(" ")
    }
}
