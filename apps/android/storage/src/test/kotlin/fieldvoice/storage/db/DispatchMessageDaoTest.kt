package fieldvoice.storage.db

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The dispatch message rows (Rscribe T7.17): each step noted once, the receipt flag, merging, pruning. */
@RunWith(AndroidJUnit4::class)
class DispatchMessageDaoTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var db: FieldVoiceDatabase
    private val dao get() = db.messages()

    @Before fun setUp() {
        db = DbTestSupport.open(tmp.newFile("fv.db").also { it.delete() })
    }

    @After fun tearDown() = db.close()

    private fun msg(id: String, created: Long, expires: Long? = null) =
        DispatchMessageEntity(id, created, "Dana", null, "Check the feeder on Elm", urgent = false, expiresUtcMs = expires, receivedUtcMs = created + 1)

    @Test fun `a stored message keeps its own steps when the inbox brings it again`() = runBlocking {
        assertTrue(dao.insert(msg("m1", 1_000)) > 0)
        assertEquals(1, dao.delivered("m1", 1_100))
        assertEquals(-1L, dao.insert(msg("m1", 1_000)))
        assertEquals(1_100L, dao.get("m1")!!.deliveredUtcMs)
        assertEquals("m1", dao.newestId())
        dao.insert(msg("m2", 2_000))
        assertEquals("m2", dao.newestId())
        assertEquals(listOf("m2", "m1"), dao.observeAll().first().map { it.id })
    }

    @Test fun `each step is noted once and marks the receipt to send`() = runBlocking {
        dao.insert(msg("m1", 1_000))
        assertTrue(dao.dirty().isEmpty())
        assertEquals(1, dao.delivered("m1", 1_100))
        assertEquals(0, dao.delivered("m1", 1_200))
        assertEquals(1, dao.spoken("m1", 1_300))
        assertEquals(0, dao.replied("m1", "on it"), "a reply needs the acknowledgment")
        assertEquals(1, dao.acknowledged("m1", 1_400, "voice"))
        assertEquals(0, dao.acknowledged("m1", 1_500, "button"))
        assertEquals(1, dao.replied("m1", "on it"))
        assertEquals(0, dao.replied("m1", "other"))
        dao.get("m1")!!.run {
            assertEquals(1_100L, deliveredUtcMs)
            assertEquals(1_300L, spokenUtcMs)
            assertEquals(1_400L, ackedUtcMs)
            assertEquals("voice", ackVia)
            assertEquals("on it", reply)
            assertTrue(receiptDirty)
            assertEquals(4, rev)
        }
        assertEquals(listOf("m1"), dao.dirty().map { it.id })
    }

    @Test fun `an acknowledgment without a delivery marks it delivered too`() = runBlocking {
        dao.insert(msg("m1", 1_000))
        dao.acknowledged("m1", 1_400, "button")
        assertEquals(1_400L, dao.get("m1")!!.deliveredUtcMs)
    }

    @Test fun `a send that raced a newer step keeps the flag`() = runBlocking {
        dao.insert(msg("m1", 1_000))
        dao.delivered("m1", 1_100)
        val sending = dao.get("m1")!!
        dao.spoken("m1", 1_200)
        assertEquals(0, dao.sent("m1", sending.rev))
        assertTrue(dao.get("m1")!!.receiptDirty)
        dao.retryLater("m1", "network")
        dao.get("m1")!!.run {
            assertEquals(1, attempts)
            assertEquals("network", lastError)
        }
        assertEquals(1, dao.sent("m1", dao.get("m1")!!.rev))
        dao.get("m1")!!.run {
            assertFalse(receiptDirty)
            assertEquals(0, attempts)
            assertNull(lastError)
        }
        dao.delivered("m1", 9)
        assertEquals(1, dao.giveUp("m1", "not_found"))
        assertFalse(dao.get("m1")!!.receiptDirty)
    }

    @Test fun `the server's steps fill only the ones the phone lacks`() = runBlocking {
        dao.insert(msg("m1", 1_000))
        dao.delivered("m1", 1_100)
        dao.merge("m1", delivered = 900, spoken = 950, acked = 960, via = "button", reply = "done")
        dao.get("m1")!!.run {
            assertEquals(1_100L, deliveredUtcMs)
            assertEquals(950L, spokenUtcMs)
            assertEquals(960L, ackedUtcMs)
            assertEquals("button", ackVia)
            assertEquals("done", reply)
        }
        dao.merge("m1", null, null, 5, "voice", null)
        assertEquals("button", dao.get("m1")!!.ackVia, "an acknowledgment already held is kept")
    }

    @Test fun `old settled messages are pruned, unsent receipts never`() = runBlocking {
        dao.insert(msg("acked", 1_000)); dao.acknowledged("acked", 2_000, "voice"); dao.sent("acked", dao.get("acked")!!.rev)
        dao.insert(msg("expired", 1_000, expires = 3_000))
        dao.insert(msg("old", 1_000))
        dao.insert(msg("dirty", 1_000)); dao.acknowledged("dirty", 2_000, "voice")
        dao.insert(msg("fresh", 9_000))
        assertEquals(3, dao.prune(5_000))
        assertEquals(setOf("dirty", "fresh"), dao.all().map { it.id }.toSet())
    }
}
