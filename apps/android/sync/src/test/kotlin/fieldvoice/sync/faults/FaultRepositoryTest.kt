package fieldvoice.sync.faults

import fieldvoice.core.model.review.GeoPoint
import fieldvoice.core.model.review.Severity
import fieldvoice.storage.db.FaultCacheDao
import fieldvoice.storage.db.FaultCacheEntity
import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.ApiResult
import fieldvoice.sync.api.FaultStatus
import fieldvoice.sync.api.HazardFlag
import fieldvoice.sync.api.HazardFlagCreate
import fieldvoice.sync.api.HazardFlagList
import fieldvoice.sync.api.HazardFlagTransition
import fieldvoice.sync.api.Problem
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class FaultRepositoryTest {
    private class MemoryDao : FaultCacheDao {
        val rows = LinkedHashMap<String, FaultCacheEntity>()
        override suspend fun all() = rows.values.toList()
        override suspend fun clear() = rows.clear()
        override suspend fun upsert(rows: List<FaultCacheEntity>) = rows.forEach { this.rows[it.id] = it }
        override suspend fun upsert(row: FaultCacheEntity) { rows[row.id] = row }
    }

    private class FakeApi : FaultApi {
        var online = true
        var flags = listOf<HazardFlag>()
        var createAnswer: ApiResult<HazardFlag>? = null
        var moveAnswer: ApiResult<HazardFlag>? = null
        val keys = mutableListOf<String>()
        val created = mutableListOf<HazardFlagCreate>()
        val moves = mutableListOf<Pair<String, HazardFlagTransition>>()

        override fun list(lat: Double, lon: Double): ApiResult<HazardFlagList> =
            if (online) ApiResult.Ok(HazardFlagList(flags), 200) else ApiFailure.Network(IOException("no signal"))

        override fun create(request: HazardFlagCreate, idempotencyKey: String): ApiResult<HazardFlag> {
            keys += idempotencyKey; created += request
            return createAnswer!!
        }

        override fun move(fid: String, ifMatch: String, request: HazardFlagTransition, idempotencyKey: String): ApiResult<HazardFlag> {
            moves += ifMatch to request
            return moveAnswer!!
        }
    }

    private fun flag(id: String, lat: Double, lon: Double, status: FaultStatus = FaultStatus.REPORTED, version: Int = 1, mine: Boolean = false) =
        HazardFlag(
            id = id, version = version, hazardType = "wire_down_unguarded", severity = Severity.HIGH, status = status,
            point = GeoPoint("Point", listOf(lon, lat)), identifiedBy = "u", identifiedByMe = mine,
            createdAt = "2026-12-17T10:00:00Z", updatedAt = "2026-12-17T10:00:00Z",
        )

    private val dao = MemoryDao()
    private val api = FakeApi()
    private var now = 1_000L
    private val repo = FaultRepository({ dao }, { api }, { now })

    @Test fun `online lists are cached, and offline the cache answers with fresh distances`(): Unit = runBlocking {
        api.flags = listOf(flag("far", 41.90, -87.63), flag("near", 41.881, -87.63), flag("fixed", 41.882, -87.63, FaultStatus.REMEDIATED))
        val online = repo.nearby(41.88, -87.63)
        assertTrue(online.fresh)
        assertEquals(listOf("near", "fixed", "far"), online.faults.map { it.id })
        assertEquals(111.2, online.faults.first().distanceM!!, 0.5)

        api.online = false
        now = 9_000L
        val offline = repo.nearby(41.90, -87.63)
        assertFalse(offline.fresh)
        assertEquals(1_000L, offline.fetchedUtcMs)
        assertEquals(listOf("far", "fixed", "near"), offline.faults.map { it.id }, "nearest to where the worker is now")
        assertEquals(0.0, offline.faults.first().distanceM!!, 0.5)
    }

    @Test fun `a refresh replaces the cache, so closed faults drop out`(): Unit = runBlocking {
        api.flags = listOf(flag("a", 41.88, -87.63), flag("b", 41.881, -87.63))
        repo.nearby(41.88, -87.63)
        api.flags = listOf(flag("b", 41.881, -87.63))
        repo.nearby(41.88, -87.63)
        assertEquals(setOf("b"), dao.rows.keys)
    }

    @Test fun `filing asks first when a fault of the same type is close, and saying no files a new one`(): Unit = runBlocking {
        val existing = flag("old", 41.88, -87.63)
        api.createAnswer = ApiFailure.Http(409, Problem("t", "t", 409, "possible_duplicate", existing = listOf(existing)))
        val first = repo.file("wire_down_unguarded", Severity.CRITICAL, 41.8801, -87.63)
        assertEquals(FileOutcome.PossibleDuplicate(listOf(existing)), first)
        assertEquals(null, api.created.last().confirmNew)

        api.createAnswer = ApiResult.Ok(flag("new", 41.8801, -87.63, mine = true), 201)
        val second = repo.file("wire_down_unguarded", Severity.CRITICAL, 41.8801, -87.63, confirmNew = true)
        assertIs<FileOutcome.Filed>(second)
        assertEquals(true, api.created.last().confirmNew)
        assertEquals(listOf(-87.63, 41.8801), api.created.last().point.coordinates, "GeoJSON order: lon, lat")
        assertEquals(2, api.keys.toSet().size, "each filing has its own Idempotency-Key")
        assertTrue("new" in dao.rows, "a fault filed here shows offline at once")
    }

    @Test fun `moves send the version, and a stale version brings back the current fault`(): Unit = runBlocking {
        val f = flag("f", 41.88, -87.63, version = 3)
        api.moveAnswer = ApiResult.Ok(f.copy(status = FaultStatus.REMEDIATED, version = 4), 200)
        val moved = repo.move(f, FaultStatus.REMEDIATED, 41.88, -87.63)
        assertEquals(FaultStatus.REMEDIATED, (moved as MoveOutcome.Moved).flag.status)
        assertEquals("\"3\"", api.moves.last().first)
        assertEquals(FaultStatus.REMEDIATED, api.moves.last().second.to)

        val current = f.copy(status = FaultStatus.IN_PROGRESS, version = 5)
        api.moveAnswer = ApiFailure.Http(412, Problem("t", "t", 412, "version_conflict", flag = current))
        assertEquals(MoveOutcome.Changed(current), repo.move(f, FaultStatus.REMEDIATED))
        assertTrue(dao.rows.getValue("f").json.contains("in_progress"), "the cache takes the current fault")

        api.moveAnswer = ApiFailure.Http(403, Problem("t", "t", 403, "forbidden"))
        assertEquals(MoveOutcome.Refused("forbidden"), repo.move(f, FaultStatus.VERIFIED))
    }

    @Test fun `a worker is offered the moves a field crew makes, and cancel only on a fault they filed`() {
        val theirs = flag("x", 0.0, 0.0)
        assertEquals(listOf(FaultStatus.IN_PROGRESS, FaultStatus.REMEDIATED), FaultCatalog.moves(theirs))
        assertEquals(listOf(FaultStatus.IN_PROGRESS, FaultStatus.REMEDIATED, FaultStatus.CANCELLED), FaultCatalog.moves(theirs.copy(identifiedByMe = true)))
        assertEquals(listOf(FaultStatus.REMEDIATED), FaultCatalog.moves(theirs.copy(status = FaultStatus.IN_PROGRESS)))
        assertTrue(FaultCatalog.moves(theirs.copy(status = FaultStatus.REMEDIATED)).isEmpty())
        assertEquals("Wire down, unguarded", FaultCatalog.label("wire_down_unguarded"))
        assertEquals("Tree or vegetation", FaultCatalog.label("vegetation_contact"))
        assertEquals("Gas smell", FaultCatalog.label("gas_smell"))
    }
}
