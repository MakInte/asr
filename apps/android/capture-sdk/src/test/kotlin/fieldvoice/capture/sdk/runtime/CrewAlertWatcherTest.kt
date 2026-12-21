package fieldvoice.capture.sdk.runtime

import fieldvoice.capture.sdk.state.EarconKind
import fieldvoice.capture.sdk.state.Effect
import fieldvoice.core.model.review.GeoPoint
import fieldvoice.sync.api.CrewAlert
import fieldvoice.sync.api.CrewAlertStatus
import fieldvoice.sync.api.CrewAlertType
import org.junit.Test
import java.io.IOException
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CrewAlertWatcherTest {
    private val lat0 = 41.88
    private val lon0 = -87.63
    private val now = Instant.parse("2026-12-21T12:00:00Z").toEpochMilli()
    private var alerts = listOf<CrewAlert>()
    private var online = true
    private var loads = 0
    private val cues = mutableListOf<Effect>()
    private var verbose = true

    private fun alert(id: String, northM: Double, type: CrewAlertType = CrewAlertType.ROADBLOCK) = CrewAlert(
        id = id, version = 1, alertType = type, status = CrewAlertStatus.ACTIVE,
        point = GeoPoint("Point", listOf(lon0, lat0 + northM / 111_195.0)), createdBy = "u-2",
        createdAt = "2026-12-21T11:00:00Z", expiresAt = "2026-12-21T23:00:00Z",
    )

    private fun watcher(mine: (String) -> Boolean = { false }) = CrewAlertWatcher(
        load = { _, _ -> loads++; if (online) alerts else throw IOException("no signal") },
        cue = { cues += it }, verbose = { verbose }, mine = mine, nowMs = { now },
    )

    private fun lines() = cues.filterIsInstance<Effect.Speak>().map { it.args["line"] }

    @Test fun `alerts standing at the start are said at the first point, then only new ones on an event`() {
        alerts = listOf(alert("a", 1_000.0))
        val w = watcher()
        w.onChanged() // the stream started before the first fix: nothing to measure from yet
        assertEquals(0, loads)
        w.onPoint(lat0, lon0)
        assertEquals(EarconKind.CAP_WARN, (cues[0] as Effect.Earcon).kind)
        assertEquals(listOf("Crew alert: road blocked, about 0.6 miles to the north"), lines())
        w.onPoint(lat0, lon0)
        assertEquals(1, loads, "trail points alone don't fetch again")

        alerts = alerts + alert("b", -200.0, CrewAlertType.FLOODING)
        w.onChanged()
        assertEquals(2, loads)
        assertEquals("Crew alert: flooding, about 650 feet to the south", lines().last())
        assertEquals(4, cues.size, "earcon and line for each alert, once")
        w.onChanged()
        assertEquals(4, cues.size)
    }

    @Test fun `quiet mode plays the earcon without the line`() {
        verbose = false
        alerts = listOf(alert("a", 1_000.0), alert("b", 2_000.0))
        watcher().onPoint(lat0, lon0)
        assertEquals(listOf<Effect>(Effect.Earcon(EarconKind.CAP_WARN)), cues)
    }

    @Test fun `the worker's own alert and a failed fetch say nothing`() {
        alerts = listOf(alert("mine", 500.0))
        val w = watcher(mine = { it == "mine" })
        w.onPoint(lat0, lon0)
        online = false
        w.onChanged()
        assertTrue(cues.isEmpty())
        assertEquals(2, loads)
    }
}
