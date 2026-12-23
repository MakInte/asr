package fieldvoice.sync.messages

import fieldvoice.storage.db.DispatchMessageDao
import fieldvoice.storage.db.DispatchMessageEntity
import fieldvoice.sync.api.AckVia
import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.ApiResult
import fieldvoice.sync.api.InboxCursor
import fieldvoice.sync.api.InboxMessage
import fieldvoice.sync.api.InboxPage
import fieldvoice.sync.api.MessagePriority
import fieldvoice.sync.api.MessageReceiptPost
import fieldvoice.sync.api.MessageReceiptResult
import fieldvoice.sync.api.MessageReceiptTimes
import fieldvoice.sync.api.MessageRefs
import fieldvoice.sync.api.Problem
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.io.IOException
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MessageRepositoryTest {
    /** The DAO's SQL, in memory. */
    private class MemoryDao : DispatchMessageDao {
        val rows = MutableStateFlow<Map<String, DispatchMessageEntity>>(emptyMap())
        private fun edit(id: String, f: (DispatchMessageEntity) -> DispatchMessageEntity?): Int {
            val r = rows.value[id] ?: return 0
            val n = f(r) ?: return 0
            rows.value = rows.value + (id to n)
            return 1
        }
        private fun sorted() = rows.value.values.sortedWith(compareByDescending<DispatchMessageEntity> { it.createdUtcMs }.thenByDescending { it.id })

        override suspend fun insert(row: DispatchMessageEntity): Long {
            if (row.id in rows.value) return -1
            rows.value = rows.value + (row.id to row); return rows.value.size.toLong()
        }
        override suspend fun get(id: String) = rows.value[id]
        /** A snapshot: each test reads it once per call. */
        override fun observeAll(): Flow<List<DispatchMessageEntity>> = MutableStateFlow(sorted())
        override suspend fun all() = sorted()
        override suspend fun newestId() = sorted().firstOrNull()?.id
        override suspend fun dirty() = rows.value.values.filter { it.receiptDirty }.sortedBy { it.createdUtcMs }
        override suspend fun delivered(id: String, at: Long) = edit(id) { r ->
            r.takeIf { it.deliveredUtcMs == null }?.copy(deliveredUtcMs = at, receiptDirty = true, rev = r.rev + 1)
        }
        override suspend fun spoken(id: String, at: Long) = edit(id) { r ->
            r.takeIf { it.spokenUtcMs == null }?.copy(spokenUtcMs = at, receiptDirty = true, rev = r.rev + 1)
        }
        override suspend fun acknowledged(id: String, at: Long, via: String) = edit(id) { r ->
            r.takeIf { it.ackedUtcMs == null }
                ?.copy(ackedUtcMs = at, ackVia = via, deliveredUtcMs = r.deliveredUtcMs ?: at, receiptDirty = true, rev = r.rev + 1)
        }
        override suspend fun replied(id: String, reply: String) = edit(id) { r ->
            r.takeIf { it.reply == null && it.ackedUtcMs != null }?.copy(reply = reply, receiptDirty = true, rev = r.rev + 1)
        }
        override suspend fun merge(id: String, delivered: Long?, spoken: Long?, acked: Long?, via: String?, reply: String?) = edit(id) { r ->
            r.copy(
                deliveredUtcMs = r.deliveredUtcMs ?: delivered, spokenUtcMs = r.spokenUtcMs ?: spoken,
                ackVia = if (r.ackedUtcMs == null) via else r.ackVia, ackedUtcMs = r.ackedUtcMs ?: acked, reply = r.reply ?: reply,
            )
        }
        override suspend fun sent(id: String, rev: Int) = edit(id) { r ->
            r.takeIf { it.rev == rev }?.copy(receiptDirty = false, attempts = 0, lastError = null)
        }
        override suspend fun retryLater(id: String, error: String?) = edit(id) { it.copy(attempts = it.attempts + 1, lastError = error) }
        override suspend fun giveUp(id: String, error: String) = edit(id) { it.copy(receiptDirty = false, lastError = error) }
        override suspend fun prune(beforeUtcMs: Long): Int {
            val gone = rows.value.values.filter {
                !it.receiptDirty && ((it.ackedUtcMs ?: Long.MAX_VALUE) < beforeUtcMs ||
                    (it.expiresUtcMs ?: Long.MAX_VALUE) < beforeUtcMs || it.createdUtcMs < beforeUtcMs)
            }
            rows.value = rows.value - gone.map { it.id }.toSet()
            return gone.size
        }
        override suspend fun clear() { rows.value = emptyMap() }
    }

    private class FakeApi : MessageApi {
        val pages = mutableMapOf<String?, ApiResult<InboxPage>>()
        val asked = mutableListOf<Pair<String, String?>>()
        val posted = mutableListOf<Pair<String, MessageReceiptPost>>()
        var receiptAnswer: (String) -> ApiResult<MessageReceiptResult> =
            { ApiResult.Ok(MessageReceiptResult(it, true, MessageReceiptTimes()), 200) }

        override fun inbox(deviceId: String, after: String?): ApiResult<InboxPage> {
            asked += deviceId to after
            return pages[after] ?: ApiResult.Ok(InboxPage(emptyList()), 200)
        }
        override fun receipt(messageId: String, request: MessageReceiptPost): ApiResult<MessageReceiptResult> {
            posted += messageId to request
            return receiptAnswer(messageId)
        }
    }

    private val dao = MemoryDao()
    private val api = FakeApi()
    private var now = Instant.parse("2026-12-23T12:00:00Z").toEpochMilli()
    private val repo = MessageRepository({ dao }, { api }, { DEVICE }, { now })

    @Test fun `a refresh pages through the inbox, stores each message once, and marks it delivered`(): Unit = runBlocking {
        api.pages[null] = ok(listOf(msg("msg_01"), msg("msg_02", urgent = true)), next = "msg_02")
        api.pages["msg_02"] = ok(listOf(msg("msg_03")))
        val first = repo.refresh()
        assertIs<RefreshOutcome.Fetched>(first)
        assertEquals(listOf("msg_01", "msg_02", "msg_03"), first.fresh.map { it.id })
        assertTrue(first.fresh[1].urgent)
        assertEquals(listOf<Pair<String, String?>>(DEVICE to null, DEVICE to "msg_02"), api.asked)
        assertTrue(dao.rows.value.values.all { it.deliveredUtcMs == now && it.receiptDirty })

        api.asked.clear()
        api.pages["msg_03"] = ok(listOf(msg("msg_03")))
        assertEquals(emptyList<NewMessage>(), (repo.refresh() as RefreshOutcome.Fetched).fresh, "one already held isn't new")
        assertEquals(listOf<Pair<String, String?>>(DEVICE to "msg_03"), api.asked, "the cursor is the newest message held")
    }

    @Test fun `a message already acknowledged on another phone, or expired, is stored but not spoken`(): Unit = runBlocking {
        api.pages[null] = ok(
            listOf(
                msg("msg_01", receipt = MessageReceiptTimes(deliveredAt = "2026-12-23T11:50:00Z", acknowledgedAt = "2026-12-23T11:51:00Z", ackVia = AckVia.BUTTON)),
                msg("msg_02", expires = "2026-12-23T11:59:00Z"),
            ),
        )
        assertEquals(emptyList<NewMessage>(), (repo.refresh() as RefreshOutcome.Fetched).fresh)
        val acked = dao.rows.value.getValue("msg_01")
        assertEquals(Instant.parse("2026-12-23T11:51:00Z").toEpochMilli(), acked.ackedUtcMs)
        assertEquals("button", acked.ackVia)
        assertEquals(Instant.parse("2026-12-23T11:50:00Z").toEpochMilli(), acked.deliveredUtcMs, "the server's time wins over now")
        assertEquals(0, repo.unread().first())
    }

    @Test fun `the inbox view says which messages are acknowledged, expired or still sending`(): Unit = runBlocking {
        api.pages[null] = ok(listOf(msg("msg_01"), msg("msg_02", expires = "2026-12-23T11:59:00Z"), msg("msg_03", urgent = true)))
        repo.refresh()
        repo.acknowledge("msg_01", AckVia.BUTTON)
        repo.sendReceipts()
        val view = repo.inbox().first().associateBy { it.id }
        assertTrue(view.getValue("msg_01").acknowledged)
        assertEquals(false, view.getValue("msg_01").sending, "the receipt went up")
        assertTrue(view.getValue("msg_02").expired)
        assertTrue(view.getValue("msg_03").urgent && !view.getValue("msg_03").acknowledged && !view.getValue("msg_03").expired)
        assertEquals(1, repo.unread().first())
    }
    @Test fun `offline a refresh fails and nothing changes`(): Unit = runBlocking {
        api.pages[null] = ApiFailure.Network(IOException("no signal"))
        assertIs<RefreshOutcome.Failed>(repo.refresh())
        assertIs<RefreshOutcome.Failed>(MessageRepository({ dao }, { null }, { DEVICE }).refresh())
        assertIs<RefreshOutcome.Failed>(MessageRepository({ dao }, { api }, { null }).refresh())
        assertTrue(dao.rows.value.isEmpty())
    }

    @Test fun `each step goes up as the whole receipt, and a step taken while sending keeps the flag`(): Unit = runBlocking {
        api.pages[null] = ok(listOf(msg("msg_01")))
        repo.refresh()
        assertEquals(0, repo.sendReceipts())
        val delivered = api.posted.single().second
        assertEquals(MessageReceiptPost(DEVICE, deliveredAt = "2026-12-23T12:00:00Z"), delivered)
        assertTrue(dao.dirty().isEmpty())

        now += 5_000; assertTrue(repo.spoken("msg_01"))
        now += 3_000; assertTrue(repo.acknowledge("msg_01", AckVia.VOICE))
        assertEquals(false, repo.acknowledge("msg_01", AckVia.BUTTON), "only the first ack counts")
        api.receiptAnswer = { id -> runBlocking { dao.replied(id, "on my way") }; ApiResult.Ok(MessageReceiptResult(id, true, MessageReceiptTimes()), 200) }
        repo.sendReceipts()
        assertEquals(
            MessageReceiptPost(DEVICE, "2026-12-23T12:00:00Z", "2026-12-23T12:00:05Z", "2026-12-23T12:00:08Z", AckVia.VOICE),
            api.posted[1].second,
        )
        assertEquals(1, dao.dirty().size, "the reply came while the post was out")
        api.receiptAnswer = { ApiResult.Ok(MessageReceiptResult(it, true, MessageReceiptTimes()), 200) }
        repo.sendReceipts()
        assertEquals("on my way", api.posted[2].second.reply)
        assertTrue(dao.dirty().isEmpty())
    }

    @Test fun `a failed post is retried, a refused one is dropped`(): Unit = runBlocking {
        api.pages[null] = ok(listOf(msg("msg_01"), msg("msg_02")))
        repo.refresh()
        api.receiptAnswer = { id ->
            if (id == "msg_01") ApiFailure.Network(IOException("no signal"))
            else ApiFailure.Http(404, Problem("t", "t", 404, "message_not_found"), null)
        }
        assertEquals(1, repo.sendReceipts())
        assertEquals(listOf("msg_01"), dao.dirty().map { it.id })
        assertEquals(1, dao.rows.value.getValue("msg_01").attempts)
        assertEquals("message_not_found", dao.rows.value.getValue("msg_02").lastError)

        api.receiptAnswer = { ApiFailure.Http(503, null, null) }
        assertEquals(1, repo.sendReceipts())
        assertEquals(2, dao.rows.value.getValue("msg_01").attempts)
        assertEquals(1, MessageRepository({ dao }, { null }, { DEVICE }).sendReceipts(), "no client: still waiting")
    }

    @Test fun `a reply needs the acknowledgment and comes once`(): Unit = runBlocking {
        api.pages[null] = ok(listOf(msg("msg_01")))
        repo.refresh()
        assertEquals(ReplyOutcome.Refused, repo.reply("msg_01", "ok"), "not acknowledged yet")
        repo.acknowledge("msg_01", AckVia.BUTTON)
        assertEquals(ReplyOutcome.Refused, repo.reply("msg_01", "   "))
        assertEquals(ReplyOutcome.Refused, repo.reply("msg_01", "x".repeat(501)))
        assertEquals(ReplyOutcome.Queued, repo.reply("msg_01", "  on my way "))
        assertEquals("on my way", dao.rows.value.getValue("msg_01").reply)
        assertEquals(ReplyOutcome.Refused, repo.reply("msg_01", "again"))
    }

    @Test fun `unread counts messages not acknowledged and not expired`(): Unit = runBlocking {
        api.pages[null] = ok(listOf(msg("msg_01"), msg("msg_02"), msg("msg_03", expires = "2026-12-23T13:00:00Z")))
        repo.refresh()
        assertEquals(3, repo.unread().first())
        repo.acknowledge("msg_01", AckVia.BUTTON)
        assertEquals(2, repo.unread().first())
        now = Instant.parse("2026-12-23T13:00:00Z").toEpochMilli()
        assertEquals(1, repo.unread().first())
    }

    @Test fun `prune drops week-old messages once their receipts are sent`(): Unit = runBlocking {
        api.pages[null] = ok(listOf(msg("msg_01", created = "2026-12-15T12:00:00Z"), msg("msg_02")))
        repo.refresh()
        assertEquals(0, repo.prune(), "receipts not sent yet")
        repo.sendReceipts()
        assertEquals(1, repo.prune())
        assertNull(dao.rows.value["msg_01"])
    }

    companion object {
        const val DEVICE = "dev-1"

        fun ok(messages: List<InboxMessage>, next: String? = null): ApiResult<InboxPage> =
            ApiResult.Ok(InboxPage(messages, next?.let(::InboxCursor)), 200)

        fun msg(
            id: String, urgent: Boolean = false, created: String = "2026-12-23T11:58:00+00:00", expires: String? = null,
            receipt: MessageReceiptTimes? = null,
        ) = InboxMessage(
            id = id, createdAt = created, fromName = "Dana Ruiz", crewName = "North", text = "Check the switch at Elm",
            priority = if (urgent) MessagePriority.URGENT else MessagePriority.NORMAL, refs = MessageRefs(flagId = "flg_1"),
            expiresAt = expires, receipt = receipt,
        )
    }
}
