package fieldvoice.sync.workorders

import fieldvoice.core.model.review.GeoPoint
import fieldvoice.storage.db.WorkOrderCacheDao
import fieldvoice.storage.db.WorkOrderCacheEntity
import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.ApiResult
import fieldvoice.sync.api.Problem
import fieldvoice.sync.api.WorkOrder
import fieldvoice.sync.api.WorkOrderFlag
import fieldvoice.sync.api.WorkOrderList
import fieldvoice.sync.api.WorkOrderPatch
import fieldvoice.sync.api.WorkOrderStatus
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.io.IOException
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class WorkOrderRepositoryTest {
    private class MemoryDao : WorkOrderCacheDao {
        val rows = LinkedHashMap<String, WorkOrderCacheEntity>()
        override suspend fun all() = rows.values.toList()
        override suspend fun clear() = rows.clear()
        override suspend fun upsert(rows: List<WorkOrderCacheEntity>) = rows.forEach { this.rows[it.id] = it }
        override suspend fun upsert(row: WorkOrderCacheEntity) { rows[row.id] = row }
    }

    private class FakeApi : WorkOrderApi {
        var online = true
        var orders = listOf<WorkOrder>()
        var updateAnswer: ApiResult<WorkOrder>? = null
        val updates = mutableListOf<Triple<String, String, WorkOrderPatch>>()

        override fun list(): ApiResult<WorkOrderList> =
            if (online) ApiResult.Ok(WorkOrderList(orders), 200) else ApiFailure.Network(IOException("no signal"))

        override fun update(woId: String, ifMatch: String, patch: WorkOrderPatch): ApiResult<WorkOrder> {
            updates += Triple(woId, ifMatch, patch)
            return updateAnswer!!
        }
    }

    private fun wo(id: String, priority: Int = 3, etr: String? = null, status: WorkOrderStatus = WorkOrderStatus.ASSIGNED, version: Int = 1,
                   flags: List<String> = listOf("wire_down_unguarded")) = WorkOrder(
        id = id, version = version, status = status, priority = priority, etr = etr, createdBy = "u-9",
        createdAt = "2026-12-21T10:00:00Z", updatedAt = "2026-12-21T10:00:00Z",
        flags = flags.mapIndexed { i, t -> WorkOrderFlag("flt_$i", t, "high", "assigned", GeoPoint("Point", listOf(-87.6, 41.9))) },
    )

    private val dao = MemoryDao()
    private val api = FakeApi()
    private var now = 5_000L
    private val repo = WorkOrderRepository({ dao }, { api }, { now })

    @Test fun `online the open work orders are cached, and offline the cache answers in priority order`(): Unit = runBlocking {
        api.orders = listOf(wo("a", 1), wo("done", 1, status = WorkOrderStatus.COMPLETE), wo("b", 4), wo("c", 2))
        val online = repo.mine()
        assertTrue(online.fresh)
        assertEquals(listOf("a", "b", "c"), online.orders.map { it.id }, "the server's order, closed ones dropped")
        api.online = false
        val offline = repo.mine()
        assertFalse(offline.fresh)
        assertEquals(5_000L, offline.fetchedUtcMs)
        assertEquals(listOf("a", "c", "b"), offline.orders.map { it.id })
    }

    @Test fun `timers come from the cache with a spoken label`(): Unit = runBlocking {
        api.orders = listOf(
            wo("a", etr = "2026-12-21T22:00:00+00:00", flags = listOf("broken_pole", "crossarm", "transformer")),
            wo("none"),
        )
        repo.mine()
        api.online = false
        val t = repo.timers().single()
        assertEquals("a", t.workOrderId)
        assertEquals(Instant.parse("2026-12-21T22:00:00Z").toEpochMilli(), t.etrUtcMs)
        assertEquals("Broken pole and 2 more", t.label)
    }

    @Test fun `setting the ETR sends it to the minute with the work order's version, and caches the answer`(): Unit = runBlocking {
        val order = wo("a", version = 3)
        val etr = Instant.parse("2026-12-21T23:30:42.500Z").toEpochMilli()
        api.updateAnswer = ApiResult.Ok(wo("a", etr = "2026-12-21T23:30:00+00:00", version = 4), 200)
        assertIs<EtrOutcome.Set>(repo.setEtr(order, etr))
        assertEquals(Triple("a", "\"3\"", WorkOrderPatch(etr = "2026-12-21T23:30:00Z")), api.updates.single())
        assertEquals(Instant.parse("2026-12-21T23:30:00Z").toEpochMilli(), dao.rows.getValue("a").etrUtcMs)

        api.updateAnswer = ApiResult.Ok(wo("a", version = 5), 200)
        repo.setEtr(order.copy(version = 4), null)
        assertEquals(WorkOrderPatch(clearEtr = true), api.updates.last().third)
        assertEquals(null, dao.rows.getValue("a").etrUtcMs)
    }

    @Test fun `a status move sends the status with the version, and a closed order drops out of the cached list (T8_5)`(): Unit = runBlocking {
        api.orders = listOf(wo("a", version = 2))
        repo.mine()
        api.updateAnswer = ApiResult.Ok(wo("a", version = 3, status = WorkOrderStatus.IN_PROGRESS), 200)
        assertIs<EtrOutcome.Set>(repo.setStatus(wo("a", version = 2), WorkOrderStatus.IN_PROGRESS))
        assertEquals(Triple("a", "\"2\"", WorkOrderPatch(status = WorkOrderStatus.IN_PROGRESS)), api.updates.single())
        api.updateAnswer = ApiResult.Ok(wo("a", version = 4, status = WorkOrderStatus.COMPLETE), 200)
        repo.setStatus(wo("a", version = 3), WorkOrderStatus.COMPLETE, reason = "voice")
        assertEquals(WorkOrderPatch(status = WorkOrderStatus.COMPLETE, reason = "voice"), api.updates.last().third)
        api.online = false
        assertTrue(repo.mine().orders.isEmpty())
        api.updateAnswer = ApiFailure.Http(409, Problem("t", "t", 409, "invalid_transition"))
        assertEquals(EtrOutcome.Refused("invalid_transition"), repo.setStatus(wo("a"), WorkOrderStatus.COMPLETE))
    }

    @Test fun `refusals and conflicts are told apart`(): Unit = runBlocking {
        api.updateAnswer = ApiFailure.Http(412, null)
        assertEquals(EtrOutcome.Changed, repo.setEtr(wo("a"), 1L))
        api.updateAnswer = ApiFailure.Http(409, Problem("t", "t", 409, "invalid_transition"))
        assertEquals(EtrOutcome.Refused("invalid_transition"), repo.setEtr(wo("a"), 1L))
        api.updateAnswer = ApiFailure.Network(IOException("no signal"))
        assertIs<EtrOutcome.Failed>(repo.setEtr(wo("a"), 1L))
        assertIs<EtrOutcome.Failed>(WorkOrderRepository({ dao }, { null }).setEtr(wo("a"), 1L))
    }
}
