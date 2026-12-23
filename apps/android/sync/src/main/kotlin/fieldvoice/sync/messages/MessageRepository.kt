package fieldvoice.sync.messages

import fieldvoice.storage.db.DispatchMessageDao
import fieldvoice.storage.db.DispatchMessageEntity
import fieldvoice.sync.api.AckVia
import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.ApiResult
import fieldvoice.sync.api.InboxMessage
import fieldvoice.sync.api.InboxPage
import fieldvoice.sync.api.MessagePriority
import fieldvoice.sync.api.MessageReceiptPost
import fieldvoice.sync.api.MessageReceiptResult
import fieldvoice.sync.api.ReadClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.time.OffsetDateTime

/** The message operations the repository needs; [ReadClient] in the app, a fake in tests. */
interface MessageApi {
    fun inbox(deviceId: String, after: String?): ApiResult<InboxPage>
    fun receipt(messageId: String, request: MessageReceiptPost): ApiResult<MessageReceiptResult>

    companion object {
        fun of(client: ReadClient): MessageApi = object : MessageApi {
            override fun inbox(deviceId: String, after: String?) = client.listDeviceMessages(deviceId, after)
            override fun receipt(messageId: String, request: MessageReceiptPost) = client.postMessageReceipt(messageId, request)
        }
    }
}

/** A message the phone stored on this refresh and should speak: not acknowledged, not spoken, not expired. */
/** One inbox row as the app shows it (T7.17). */
data class InboxMessageView(
    val id: String,
    val fromName: String?,
    val crewName: String?,
    val createdUtcMs: Long,
    val text: String,
    val urgent: Boolean,
    val acknowledged: Boolean,
    val expired: Boolean,
    val reply: String?,
    /** A step taken on this phone hasn't reached the server yet. */
    val sending: Boolean,
)

data class NewMessage(val id: String, val fromName: String?, val text: String, val urgent: Boolean)

sealed interface RefreshOutcome {
    data class Fetched(val fresh: List<NewMessage>) : RefreshOutcome
    data class Failed(val failure: ApiFailure) : RefreshOutcome
}

sealed interface ReplyOutcome {
    /** Stored; it goes up with the next receipt. */
    data object Queued : ReplyOutcome

    /** Not acknowledged yet, already answered, blank or too long. */
    data object Refused : ReplyOutcome
}

/**
 * Dispatch messages on the phone (plan T7.17): the inbox, kept in Room, and this scouter's receipts.
 *
 * [refresh] reads the inbox after the newest message held (the server's 24 h default on a phone with none), stores
 * what is new and marks it delivered. Each step (delivered, spoken, acknowledged, the one reply) is written to the
 * row first and flags it; [sendReceipts] posts the whole receipt of each flagged row, so a retry after a lost answer
 * carries the same times and the server (which sets each step once) takes it as a repeat. A step taken offline goes
 * up on the next send. The server's own receipt (another phone of the same scouter acknowledged it) fills the steps
 * this phone lacks.
 */
class MessageRepository(
    private val dao: () -> DispatchMessageDao,
    private val api: () -> MessageApi?,
    private val deviceId: () -> String?,
    private val nowUtcMs: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
) {
    private val sending = Mutex()
    private val fetching = Mutex()

    fun observe(): Flow<List<DispatchMessageEntity>> = dao().observeAll()

    /** The inbox for the app, newest first: Room rows stay inside the SDK. */
    fun inbox(): Flow<List<InboxMessageView>> = observe().map { rows ->
        val now = nowUtcMs()
        rows.map {
            InboxMessageView(
                id = it.id, fromName = it.fromName, crewName = it.crewName, createdUtcMs = it.createdUtcMs,
                text = it.text, urgent = it.urgent, acknowledged = it.ackedUtcMs != null, expired = expired(it, now),
                reply = it.reply, sending = it.receiptDirty,
            )
        }
    }

    /** Messages not acknowledged and not expired: the home screen's badge. */
    fun unread(): Flow<Int> = observe().map { rows -> rows.count { isUnread(it, nowUtcMs()) } }

    suspend fun get(id: String): DispatchMessageEntity? = dao().get(id)

    suspend fun refresh(): RefreshOutcome = fetching.withLock {
        val client = api() ?: return RefreshOutcome.Failed(ApiFailure.NoCredential)
        val device = deviceId() ?: return RefreshOutcome.Failed(ApiFailure.NoCredential)
        val fresh = mutableListOf<NewMessage>()
        var after = dao().newestId()
        repeat(MAX_PAGES) {
            val page = when (val r = runInterruptible(Dispatchers.IO) { client.inbox(device, after) }) {
                is ApiResult.Ok -> r.value
                is ApiFailure -> return if (fresh.isEmpty()) RefreshOutcome.Failed(r) else RefreshOutcome.Fetched(fresh)
            }
            page.messages.forEach { m -> store(m)?.let(fresh::add) }
            after = page.next?.after ?: return RefreshOutcome.Fetched(fresh)
        }
        RefreshOutcome.Fetched(fresh)
    }

    /** Stores [m] (or merges the server's receipt into the row already held); a new one to speak, or null. */
    private suspend fun store(m: InboxMessage): NewMessage? {
        val now = nowUtcMs()
        val created = epochMs(m.createdAt) ?: run { log("message ${m.id}: bad created_at"); return null }
        val row = DispatchMessageEntity(
            id = m.id, createdUtcMs = created, fromName = m.fromName, crewName = m.crewName, text = m.text,
            urgent = m.priority == MessagePriority.URGENT, flagId = m.refs.flagId, reportId = m.refs.reportId,
            workOrderId = m.refs.workOrderId, expiresUtcMs = m.expiresAt?.let(::epochMs), receivedUtcMs = now,
        )
        val inserted = dao().insert(row) != -1L
        m.receipt?.let { r ->
            dao().merge(m.id, r.deliveredAt?.let(::epochMs), r.spokenAt?.let(::epochMs), r.acknowledgedAt?.let(::epochMs), r.ackVia?.wire, r.reply)
        }
        if (!inserted) return null
        dao().delivered(m.id, now)
        val held = dao().get(m.id) ?: return null
        return if (held.ackedUtcMs == null && held.spokenUtcMs == null && !expired(held, now)) {
            NewMessage(held.id, held.fromName, held.text, held.urgent)
        } else {
            null
        }
    }

    /** Spoken to the scouter in full. */
    suspend fun spoken(id: String): Boolean = dao().spoken(id, nowUtcMs()) > 0

    /** The first acknowledgment counts; a later one (the button after a voice ack) is false. */
    suspend fun acknowledge(id: String, via: AckVia): Boolean = dao().acknowledged(id, nowUtcMs(), via.wire) > 0

    /** The one typed reply; needs the acknowledgment first, as the server does. */
    suspend fun reply(id: String, text: String): ReplyOutcome {
        val t = text.trim()
        if (t.isEmpty() || t.length > MAX_REPLY) return ReplyOutcome.Refused
        return if (dao().replied(id, t) > 0) ReplyOutcome.Queued else ReplyOutcome.Refused
    }

    /** Posts every flagged receipt; the number still waiting (to retry later). */
    suspend fun sendReceipts(): Int = sending.withLock {
        val rows = dao().dirty()
        if (rows.isEmpty()) return 0
        val client = api() ?: return rows.size
        val device = deviceId() ?: return rows.size
        var waiting = 0
        for (row in rows) {
            val post = MessageReceiptPost(
                deviceId = device, deliveredAt = row.deliveredUtcMs?.let(::iso), spokenAt = row.spokenUtcMs?.let(::iso),
                acknowledgedAt = row.ackedUtcMs?.let(::iso), ackVia = row.ackVia?.let(::ackVia), reply = row.reply,
            )
            when (val r = runInterruptible(Dispatchers.IO) { client.receipt(row.id, post) }) {
                is ApiResult.Ok -> dao().sent(row.id, row.rev)
                is ApiFailure.Http -> if (r.status in GIVE_UP) {
                    dao().giveUp(row.id, r.problem?.code ?: "http_${r.status}")
                    log("message ${row.id}: receipt refused (${r.status} ${r.problem?.code})")
                } else {
                    dao().retryLater(row.id, "http_${r.status}"); waiting++
                }
                is ApiFailure -> { dao().retryLater(row.id, r::class.simpleName); waiting++ }
            }
        }
        waiting
    }

    /** Drops what the inbox no longer shows: older than a week and nothing left to send. */
    suspend fun prune(): Int = dao().prune(nowUtcMs() - KEEP_MS)

    /** Sign-out. */
    suspend fun clear() = dao().clear()

    companion object {
        const val MAX_PAGES = 10
        const val MAX_REPLY = 500
        const val KEEP_MS = 7L * 24 * 60 * 60 * 1000

        /** 403 (no longer the recipient's phone), 404 (gone), 409 (another reply already), 422 (refused as sent). */
        private val GIVE_UP = setOf(403, 404, 409, 422)

        fun isUnread(row: DispatchMessageEntity, now: Long) = row.ackedUtcMs == null && !expired(row, now)
        fun expired(row: DispatchMessageEntity, now: Long) = row.expiresUtcMs?.let { it <= now } ?: false

        private fun epochMs(s: String): Long? = runCatching { OffsetDateTime.parse(s).toInstant().toEpochMilli() }.getOrNull()
        private fun iso(ms: Long) = Instant.ofEpochMilli(ms).toString()
        private fun ackVia(s: String) = AckVia.entries.firstOrNull { it.wire == s }
    }
}
