package fieldvoice.sync.crewalerts

import fieldvoice.sync.api.CrewAlertType
import fieldvoice.sync.crewalerts.CrewAlertRepositoryTest.Companion.alert
import org.junit.Test
import java.time.Instant
import kotlin.test.assertEquals

class CrewAlertAnnouncerTest {
    private val noon = Instant.parse("2026-12-21T12:00:00Z").toEpochMilli()

    @Test fun `each alert is spoken once, with its distance and direction`() {
        val announcer = CrewAlertAnnouncer()
        val north = alert("n", 41.90, -87.63)
        val first = announcer.due(listOf(north), 41.88, -87.63, noon)
        assertEquals(listOf("Crew alert: road blocked, about 1.4 miles to the north"), first.map { it.spoken })
        assertEquals(emptyList(), announcer.due(listOf(north), 41.88, -87.63, noon + 60_000))

        val water = alert("w", 41.88, -87.632, CrewAlertType.FLOODING)
        assertEquals(
            listOf("Crew alert: flooding, about 550 feet to the west"),
            announcer.due(listOf(north, water), 41.88, -87.63, noon).map { it.spoken },
        )
    }

    @Test fun `the reporter's own alert and an expired one are not spoken`() {
        val announcer = CrewAlertAnnouncer(mine = { it == "mine" })
        val alerts = listOf(
            alert("mine", 41.881, -87.63),
            alert("old", 41.881, -87.63, expires = "2026-12-21T11:59:59Z"),
            alert("bad", 41.881, -87.63, expires = "soon"),
            alert("here", 41.8801, -87.63),
        )
        assertEquals(listOf("here"), announcer.due(alerts, 41.88, -87.63, noon).map { it.alertId })
        assertEquals("Crew alert: road blocked, right here", CrewAlertAnnouncer.spoken(alerts.last(), 41.88, -87.63))
    }
}
