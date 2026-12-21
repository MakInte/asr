package fieldvoice.sync.crewalerts

import fieldvoice.core.model.review.GeoPoint
import fieldvoice.storage.db.CrewAlertCacheDao
import fieldvoice.storage.db.CrewAlertCacheEntity
import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.ApiResult
import fieldvoice.sync.api.CrewAlert
import fieldvoice.sync.api.CrewAlertCreate
import fieldvoice.sync.api.CrewAlertList
import fieldvoice.sync.api.CrewAlertStatus
import fieldvoice.sync.api.CrewAlertType
import fieldvoice.sync.api.Problem
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.io.IOException
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CrewAlertRepositoryTest {
    private class MemoryDao : CrewAlertCacheDao {
        val rows = LinkedHashMap<String, CrewAlertCacheEntity>()
        override suspend fun all() = rows.values.toList()
        override suspend fun clear() = rows.clear()
        override suspend fun upsert(rows: List<CrewAlertCacheEntity>) = rows.forEach { this.rows[it.id] = it }
        override suspend fun upsert(row: CrewAlertCacheEntity) { rows[row.id] = row }
        override suspend fun delete(id: String) { rows.remove(id) }
    }

    private class FakeApi : CrewAlertApi {
        var online = true
        var alerts = listOf<CrewAlert>()
        var createAnswer: ApiResult<CrewAlert>? = null
        var clearAnswer: ApiResult<CrewAlert>? = null
        val keys = mutableListOf<String>()
        val created = mutableListOf<CrewAlertCreate>()

        override fun list(lat: Double, lon: Double): ApiResult<CrewAlertList> =
            if (online) ApiResult.Ok(CrewAlertList(alerts), 200) else ApiFailure.Network(IOException("no signal"))

        override fun create(request: CrewAlertCreate, idempotencyKey: String): ApiResult<CrewAlert> {
            keys += idempotencyKey; created += request
            return createAnswer!!
        }

        override fun clear(aid: String): ApiResult<CrewAlert> = clearAnswer!!
    }

    private val dao = MemoryDao()
    private val api = FakeApi()
    private var now = Instant.parse("2026-12-21T12:00:00Z").toEpochMilli()
    private val repo = CrewAlertRepository({ dao }, { api }, { now }, { "key-1" })

    @Test fun `online lists keep only active alerts and are cached`(): Unit = runBlocking {
        api.alerts = listOf(
            alert("far", 41.90, -87.63), alert("near", 41.881, -87.63),
            alert("gone", 41.882, -87.63, status = CrewAlertStatus.CLEARED),
        )
        val online = repo.nearby(41.88, -87.63)
        assertTrue(online.fresh)
        assertEquals(listOf("near", "far"), online.alerts.map { it.id })
        assertEquals(111.2, online.alerts.first().distanceM!!, 0.5)
        assertEquals(setOf("near", "far"), dao.rows.keys)
    }

    @Test fun `offline the cache answers until each alert expires`(): Unit = runBlocking {
        api.alerts = listOf(
            alert("road", 41.881, -87.63, expires = "2026-12-22T00:00:00+00:00"),
            alert("water", 41.882, -87.63, CrewAlertType.FLOODING, expires = "2026-12-22T12:00:00Z"),
        )
        repo.nearby(41.88, -87.63)
        api.online = false

        now = Instant.parse("2026-12-21T23:59:00Z").toEpochMilli()
        val before = repo.nearby(41.88, -87.63)
        assertFalse(before.fresh)
        assertEquals(listOf("road", "water"), before.alerts.map { it.id })

        now = Instant.parse("2026-12-22T00:00:00Z").toEpochMilli()
        assertEquals(listOf("water"), repo.nearby(41.88, -87.63).alerts.map { it.id }, "the roadblock expired at midnight")
        now = Instant.parse("2026-12-22T12:00:01Z").toEpochMilli()
        assertEquals(emptyList(), repo.nearby(41.88, -87.63).alerts)
    }

    @Test fun `a report goes up with an idempotency key, is cached, and is marked as this phone's`(): Unit = runBlocking {
        api.createAnswer = ApiResult.Ok(alert("mine", 41.88, -87.63), 201)
        val r = repo.report(CrewAlertType.ROADBLOCK, 41.88, -87.63, note = " ")
        assertIs<ReportOutcome.Reported>(r)
        assertEquals(listOf("key-1"), api.keys)
        assertEquals(null, api.created.single().note, "a blank note isn't sent")
        assertEquals(listOf(-87.63, 41.88), api.created.single().point.coordinates)
        assertTrue(repo.reportedHere("mine"))
        assertEquals(setOf("mine"), dao.rows.keys)
    }

    @Test fun `without a connection a report fails`(): Unit = runBlocking {
        api.createAnswer = ApiFailure.Network(IOException("no signal"))
        assertIs<ReportOutcome.Failed>(repo.report(CrewAlertType.FLOODING, 41.88, -87.63))
        assertIs<ReportOutcome.Failed>(CrewAlertRepository({ dao }, { null }).report(CrewAlertType.FLOODING, 41.88, -87.63))
    }

    @Test fun `clearing removes the alert, and so does finding someone cleared it first`(): Unit = runBlocking {
        api.alerts = listOf(alert("a", 41.881, -87.63), alert("b", 41.882, -87.63))
        val (a, b) = repo.nearby(41.88, -87.63).alerts
        api.clearAnswer = ApiResult.Ok(a.copy(status = CrewAlertStatus.CLEARED), 200)
        assertIs<ClearOutcome.Cleared>(repo.clear(a))
        api.clearAnswer = ApiFailure.Http(409, Problem("t", "t", 409, "already_cleared"), null)
        assertEquals(ClearOutcome.Gone("already_cleared"), repo.clear(b))
        assertEquals(emptySet(), dao.rows.keys)
    }

    @Test fun `a server error on clearing keeps the alert`(): Unit = runBlocking {
        api.alerts = listOf(alert("a", 41.881, -87.63))
        val a = repo.nearby(41.88, -87.63).alerts.single()
        api.clearAnswer = ApiFailure.Http(503, null, null)
        assertIs<ClearOutcome.Failed>(repo.clear(a))
        assertEquals(setOf("a"), dao.rows.keys)
    }

    companion object {
        fun alert(
            id: String, lat: Double, lon: Double, type: CrewAlertType = CrewAlertType.ROADBLOCK,
            status: CrewAlertStatus = CrewAlertStatus.ACTIVE, expires: String = "2026-12-22T00:00:00+00:00",
        ) = CrewAlert(
            id = id, version = 1, alertType = type, status = status, point = GeoPoint("Point", listOf(lon, lat)),
            createdBy = "u-2", createdAt = "2026-12-21T11:00:00+00:00", expiresAt = expires,
        )
    }
}
