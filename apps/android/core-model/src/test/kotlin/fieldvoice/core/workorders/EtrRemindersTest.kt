package fieldvoice.core.workorders

import org.junit.Test
import kotlin.test.assertEquals

class EtrRemindersTest {
    private val min = 60_000L
    private val etr = 1_000_000_000L
    private val timer = EtrTimer("wo1", etr, "Wire down, unguarded")

    /** Ticks every 30 s from [from] to [to] (relative to the ETR), collecting what is said. */
    private fun run(r: EtrReminders, timers: List<EtrTimer>, from: Long, to: Long): List<Pair<Long, EtrReminder>> =
        generateSequence(etr + from) { it + 30_000 }.takeWhile { it <= etr + to }
            .flatMap { now -> r.due(timers, now).map { (now - etr) to it } }.toList()

    @Test fun `a countdown warns once 15 minutes before and once at expiry`() {
        val said = run(EtrReminders(), listOf(timer), -60 * min, 30 * min)
        assertEquals(listOf(-15 * min to EtrCue.WARNING, 0L to EtrCue.EXPIRED), said.map { (t, r) -> t to r.cue })
        assertEquals("ETR in 15 minutes for Wire down, unguarded", said[0].second.spoken)
        assertEquals("ETR reached for Wire down, unguarded. Update it if the work isn't done", said[1].second.spoken)
    }

    @Test fun `a new ETR arms both reminders again`() {
        val r = EtrReminders()
        run(r, listOf(timer), -20 * min, 1 * min)
        val later = timer.copy(etrUtcMs = etr + 60 * min)
        val said = run(r, listOf(later), 1 * min, 61 * min)
        assertEquals(listOf(45 * min to EtrCue.WARNING, 60 * min to EtrCue.EXPIRED), said.map { (t, s) -> t to s.cue })
    }

    @Test fun `first seen inside the window warns at once, first seen past it only says it passed`() {
        val r = EtrReminders()
        assertEquals("ETR in 10 minutes for Wire down, unguarded", r.due(listOf(timer), etr - 10 * min).single().spoken)
        val old = EtrTimer("wo2", etr - 90 * min, "Broken pole")
        assertEquals(listOf(EtrCue.EXPIRED), run(r, listOf(old), 0, 10 * min).map { it.second.cue })
    }

    @Test fun `each work order is its own timer`() {
        val r = EtrReminders()
        val other = EtrTimer("wo2", etr + 5 * min, "Broken pole")
        val said = run(r, listOf(timer, other), -16 * min, 6 * min).map { (t, s) -> Triple(t, s.workOrderId, s.cue) }
        assertEquals(
            listOf(
                Triple(-15 * min, "wo1", EtrCue.WARNING), Triple(-10 * min, "wo2", EtrCue.WARNING),
                Triple(0L, "wo1", EtrCue.EXPIRED), Triple(5 * min, "wo2", EtrCue.EXPIRED),
            ),
            said,
        )
    }

    @Test fun `countdown text`() {
        assertEquals("1 h 25 min left", EtrCountdown.short(85 * min))
        assertEquals("1 min left", EtrCountdown.short(1_000))
        assertEquals("12 min left", EtrCountdown.short(11 * min + 1))
        assertEquals("0 min over", EtrCountdown.short(0))
        assertEquals("5 min over", EtrCountdown.short(-5 * min - 10_000))
        assertEquals("2 h 0 min left", EtrCountdown.short(120 * min))
        assertEquals("1 hour 25 minutes", EtrCountdown.spoken(85 * min))
        assertEquals("2 hours", EtrCountdown.spoken(120 * min))
        assertEquals("1 minute", EtrCountdown.spoken(30_000))
    }
}
