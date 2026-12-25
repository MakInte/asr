package fieldvoice.sync.briefing

import fieldvoice.core.model.review.GeoPoint
import fieldvoice.storage.db.BriefingCacheDao
import fieldvoice.storage.db.BriefingCacheEntity
import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.ApiResult
import fieldvoice.sync.api.Briefing
import fieldvoice.sync.api.BriefingAlert
import fieldvoice.sync.api.BriefingHazard
import fieldvoice.sync.api.BriefingLoad
import fieldvoice.sync.api.BriefingStorm
import fieldvoice.sync.api.BriefingWorkOrder
import fieldvoice.sync.api.Problem
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.io.IOException
import java.time.ZoneId
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BriefingRepositoryTest {
    private class MemoryDao : BriefingCacheDao {
        var row: BriefingCacheEntity? = null
        override suspend fun get() = row
        override suspend fun put(row: BriefingCacheEntity) { this.row = row }
        override suspend fun clear() { row = null }
    }

    private val pt = GeoPoint("Point", listOf(-87.6, 41.9))
    private fun briefing(hazards: List<BriefingHazard> = emptyList()) = Briefing(
        generatedAt = "2026-12-21T12:00:00Z", radiusM = 8046.7,
        stormEvents = listOf(BriefingStorm("stm_1", "December ice storm")),
        accessEndsAt = "2026-12-24T23:00:00Z",
        workOrders = listOf(BriefingWorkOrder("wo_1", "assigned", 1)),
        hazards = hazards,
        criticalLoads = listOf(BriefingLoad("cl_1", "hospital", "Mercy Hospital", pt, 965.6)),
        crewAlerts = listOf(BriefingAlert("ca_1", "roadblock", "2026-12-21T16:00:00Z", pt, 10.0)),
    )

    private val dao = MemoryDao()
    private var answer: ApiResult<Briefing> = ApiFailure.Network(IOException("no signal"))
    private val asked = mutableListOf<Pair<Double?, Double?>>()
    private val repo = BriefingRepository({ dao }, { BriefingApi { lat, lon -> asked += lat to lon; answer } }, { 7_000L })

    @Test fun `online the briefing is kept, offline the kept one answers`(): Unit = runBlocking {
        assertNull(repo.today(41.9, -87.6).briefing, "nothing kept yet")
        answer = ApiResult.Ok(briefing(), 200)
        val got = repo.today(41.9, -87.6)
        assertTrue(got.fresh)
        assertEquals(7_000L, got.fetchedUtcMs)
        assertEquals(41.9 to -87.6, asked.last())

        answer = ApiFailure.Network(IOException("no signal"))
        val offline = repo.today()
        assertFalse(offline.fresh)
        assertEquals("Mercy Hospital", offline.briefing!!.criticalLoads.single().name)
        assertEquals(7_000L, offline.fetchedUtcMs)
        assertEquals(offline, repo.cached())
    }

    @Test fun `no work orders and no position is said as such`(): Unit = runBlocking {
        answer = ApiFailure.Http(422, Problem("t", "no_work_area", 422, code = "no_work_area"))
        val got = repo.today()
        assertTrue(got.noWorkArea)
        assertNull(got.briefing)
    }

    @Test fun `the spoken briefing puts the most severe faults first and stays short`() {
        val h = listOf(
            BriefingHazard("h1", "crossarm", "medium", "reported", pt, 50.0),
            BriefingHazard("h2", "wire_down_unguarded", "critical", "assigned", pt, 2_000.0),
            BriefingHazard("h3", "broken_pole", "high", "reported", pt, 20.0),
            BriefingHazard("h4", "vegetation_contact", "low", "reported", pt, 10.0),
        )
        val lines = BriefingSpeech.lines(briefing(h), ZoneId.of("America/Chicago"))
        assertEquals(
            listOf(
                "Today's briefing.",
                "Storm: December ice storm.",
                "Your access ends Thursday at 5:00 PM.",
                "Your crew has 1 open work order.",
                "4 open faults near your work.",
                "Critical: Wire down, unguarded, about 1.2 miles away.",
                "High: Broken pole, at your work.",
                "Medium: Crossarm, about 150 feet away.",
                "1 critical load near your work.",
                "Mercy Hospital, hospital, about 0.6 miles away.",
                "Crew alert: road blocked, at your work.",
            ),
            lines,
        )
        val quiet = BriefingSpeech.lines(briefing().copy(stormEvents = listOf(BriefingStorm("d", "Spring drill", exercise = true)),
            accessEndsAt = null, workOrders = emptyList(), criticalLoads = emptyList(), crewAlerts = emptyList()))
        assertEquals(
            listOf("Today's briefing.", "Storm drill: Spring drill. This is an exercise.", "Your crew has no open work orders.", "No open faults near your work."),
            quiet,
        )
    }
}
