package fieldvoice.capture.sdk.runtime

import fieldvoice.capture.sdk.state.EarconKind
import fieldvoice.capture.sdk.state.Effect
import fieldvoice.core.workorders.EtrTimer
import org.junit.Test
import java.io.IOException
import kotlin.test.assertEquals

class EtrWatcherTest {
    private val min = 60_000L
    private val etr = 10_000_000L
    private var now = etr - 20 * min
    private var refreshes = 0
    private var online = true
    private var timers = listOf(EtrTimer("wo1", etr, "Broken pole"))
    private val cues = mutableListOf<Effect>()
    private var verbose = true

    private fun watcher() = EtrWatcher(
        refresh = { refreshes++; if (!online) throw IOException("no signal") },
        timers = { timers }, cue = { cues += it }, verbose = { verbose }, nowMs = { now },
    )

    private fun ticks(w: EtrWatcher, untilMs: Long) {
        while (now < untilMs) { w.tick(); now += EtrWatcher.TICK_MS }
    }

    private fun lines() = cues.filterIsInstance<Effect.Speak>().map { it.args["line"] }

    @Test fun `ticking through an ETR warns at 15 minutes and at expiry, refreshing only when told`() {
        val w = watcher()
        ticks(w, etr + 5 * min)
        assertEquals(listOf("ETR in 15 minutes for Broken pole", "ETR reached for Broken pole. Update it if the work isn't done"), lines())
        assertEquals(2, cues.count { it == Effect.Earcon(EarconKind.CAP_WARN) })
        assertEquals(1, refreshes, "once at the start")
        w.onChanged()
        w.tick()
        assertEquals(2, refreshes)
    }

    @Test fun `offline the cached ETR still counts down`() {
        online = false
        val w = watcher()
        ticks(w, etr + min)
        assertEquals(2, lines().size)
    }

    @Test fun `quiet mode plays only the earcon`() {
        verbose = false
        ticks(watcher(), etr + min)
        assertEquals(listOf<Effect>(Effect.Earcon(EarconKind.CAP_WARN), Effect.Earcon(EarconKind.CAP_WARN)), cues)
    }
}
