package fieldvoice.capture.sdk.runtime

import fieldvoice.capture.sdk.state.Effect
import fieldvoice.sync.api.Briefing
import fieldvoice.sync.briefing.DayBriefing
import org.junit.Test
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BriefingWatcherTest {
    private var now = 1_000_000_000L
    private val asked = mutableListOf<Pair<Double?, Double?>>()
    private val cues = mutableListOf<Effect>()
    private var verbose = true
    private val b = Briefing(generatedAt = "2026-12-21T12:00:00Z", radiusM = 100.0)
    private var answer: () -> DayBriefing = { DayBriefing(b, fresh = true, fetchedUtcMs = now) }

    private fun watcher() = BriefingWatcher(
        load = { lat, lon -> asked += lat to lon; answer() }, cue = { cues += it }, verbose = { verbose }, nowMs = { now },
    )

    private fun lines() = cues.filterIsInstance<Effect.Speak>().map { it.args["line"] }

    @Test fun `the first point briefs once, said line by line`() {
        val w = watcher()
        w.tick()
        assertEquals(emptyList(), asked, "waits for a fix first")
        w.onPoint(41.9, -87.6)
        w.onPoint(41.9, -87.6)
        now += BriefingWatcher.NO_FIX_WAIT_MS
        w.tick()
        assertEquals(listOf<Pair<Double?, Double?>>(41.9 to -87.6), asked)
        assertEquals(listOf("Today's briefing.", "Your crew has no open work orders.", "No open faults near your work."), lines())
        assertTrue(cues.filterIsInstance<Effect.Speak>().all { it.verboseOnly && it.key == BriefingWatcher.SPEAK_KEY })
    }

    @Test fun `without a fix it briefs around the work alone`() {
        val w = watcher()
        now += BriefingWatcher.NO_FIX_WAIT_MS
        w.tick()
        assertEquals(listOf<Pair<Double?, Double?>>(null to null), asked)
    }

    @Test fun `quiet mode, an old kept briefing or a failure says nothing`() {
        verbose = false
        watcher().onPoint(1.0, 2.0)
        verbose = true
        answer = { DayBriefing(b, fresh = false, fetchedUtcMs = now - BriefingWatcher.STALE_MS - 1) }
        watcher().onPoint(1.0, 2.0)
        answer = { throw IOException("db") }
        watcher().onPoint(1.0, 2.0)
        assertEquals(3, asked.size)
        assertEquals(emptyList(), cues)
    }
}
