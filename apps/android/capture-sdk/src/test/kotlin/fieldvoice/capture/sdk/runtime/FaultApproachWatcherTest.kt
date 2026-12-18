package fieldvoice.capture.sdk.runtime

import fieldvoice.capture.sdk.state.EarconKind
import fieldvoice.capture.sdk.state.Effect
import fieldvoice.core.faults.WatchedFault
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FaultApproachWatcherTest {
    private val lat0 = 41.88
    private val lon0 = -87.63
    private fun north(m: Double) = lat0 + m / 111_195.0

    private var now = 0L
    private var loads = 0
    private val cues = mutableListOf<Effect>()
    private var verbose = true
    private val fault = WatchedFault("f1", north(300.0), lon0, "Downed wire")

    private fun watcher() = FaultApproachWatcher(
        openFaults = { _, _ -> loads++; listOf(fault) }, cue = { cues += it }, verbose = { verbose }, nowMs = { now }, reloadMs = 60_000,
    )

    @Test fun `driving toward a fault plays the earcon and says the line once`() {
        val w = watcher()
        for (m in 0..300 step 10) { now += 1_000; w.onPoint(north(m.toDouble()), lon0) }
        assertEquals(EarconKind.CAP_WARN, (cues[0] as Effect.Earcon).kind)
        val say = cues[1] as Effect.Speak
        assertEquals(FaultApproachWatcher.SPEAK_KEY, say.key)
        assertEquals("Downed wire, about 500 feet ahead", say.args["line"])
        assertTrue(say.verboseOnly)
        assertEquals(2, cues.size, "once per fault per shift")
        assertEquals(1, loads, "31 s of driving: one load")
        now += 60_000; w.onPoint(north(300.0), lon0)
        assertEquals(2, loads, "reloaded after a minute")
    }

    @Test fun `quiet mode says nothing`() {
        verbose = false
        val w = watcher()
        for (m in 0..300 step 10) { now += 1_000; w.onPoint(north(m.toDouble()), lon0) }
        assertTrue(cues.isEmpty())
    }
}
