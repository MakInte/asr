package fieldvoice.storage

import fieldvoice.core.model.session.EventBody
import fieldvoice.core.model.session.EventSink
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.core.model.session.SessionEvent
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.core.security.AppendSink
import fieldvoice.core.security.FileCipher
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/**
 * An append-only JSONL event log (08 §1.6): a Session's `events.jsonl` or a shift log.
 * [append] assigns `seq` (strictly increasing, from 0, continuing after a restart).
 */
interface EventLogWriter : AutoCloseable {
    /** `seq` the next [append] gets. */
    val nextSeq: Long

    /** What the log holds so far (recovered lines + appends). */
    val index: LogIndex

    /** Stamps [body] with the next seq and writes one line. Durable at once for state-class events. */
    fun append(tMonoNs: Long, boot: Int, body: EventBody, tUtcMs: Long? = null): SessionEvent

    /** `durable = true` → everything appended so far survives a crash when this returns. */
    fun flush(durable: Boolean)

    /** Final durable flush. Idempotent. */
    override fun close()
}

/**
 * 08 §2.6: fsync on every state-class event and at least every 2 s (checked on append; the capture
 * service also calls `flush(true)` on its own timer so a quiet log doesn't sit unsynced).
 */
data class DurabilityPolicy(
    val syncTypes: Set<String> = STATE_CLASS,
    val maxUnsyncedNs: Long = 2_000_000_000L,
) {
    companion object {
        val STATE_CLASS = setOf(
            "session_start", "end", "cancel", "continue", "state", "chunk", "command", "urgent_hint", "clock_change", "error",
        )
    }
}

/**
 * What the sealer needs from a Session log without reading the file back (a streaming-AEAD file can't
 * be read while it is still open for append): the start and end events (a `continue` clears the end),
 * chunk events, the latest `audio_anchor` per epoch, routes per epoch and gaps.
 */
class LogIndex internal constructor() {
    var lines: Int = 0; private set
    var lastSeq: Long? = null; private set
    var sessionStart: SessionEvent? = null; private set
    var end: SessionEvent? = null; private set
    var urgentHint: Boolean = false; private set
    private val chunks = sortedMapOf<Int, EventBody.Chunk>()
    private val anchors = HashMap<Int, SessionEvent>()
    private val routeMap = sortedMapOf<Int, SessionManifest.Route>()
    private val gapEnds = HashMap<Triple<Int, Long, String>, Long?>()
    private val maxMono = HashMap<Int, Long>()

    val chunkSeqs: Set<Int> get() = chunks.keys.toSet()

    /** The first `chunk` event logged per seq, ordered by seq. */
    val chunkEvents: List<EventBody.Chunk> get() = chunks.values.toList()
    val routes: List<SessionManifest.Route> get() = routeMap.values.toList()

    /** Latest `audio_anchor` (by frame) seen for [epoch]. */
    fun anchor(epoch: Int): SessionEvent? = anchors[epoch]

    /** Largest `t_mono_ns` seen on [boot]. */
    fun maxMonoNs(boot: Int): Long? = maxMono[boot]

    /** Closed gaps only (an open `gap` has no end frame; 08 records outages as open + closed pairs). */
    val gapsMsTotal: Long
        get() = gapEnds.entries.sumOf { (k, end) -> if (end == null) 0L else (end - k.second).coerceAtLeast(0) } / 16

    internal fun observe(e: SessionEvent) {
        lines++
        lastSeq = e.seq
        maxMono.merge(e.boot, e.tMonoNs, ::maxOf)
        when (val b = e.body) {
            is EventBody.SessionStart -> if (sessionStart == null) sessionStart = e
            // The first `end` wins (a recovery re-append can't replace it), except after a `continue`:
            // "continue" in the window reopened the Session, so the next `end` is the real one.
            is EventBody.End -> if (end == null) end = e
            is EventBody.Continue -> end = null
            is EventBody.Chunk -> chunks.putIfAbsent(b.chunkSeq, b)
            is EventBody.UrgentHint -> urgentHint = true
            is EventBody.AudioAnchor -> {
                val old = anchors[b.epoch]?.body as EventBody.AudioAnchor?
                if (old == null || b.framePos >= old.framePos) anchors[b.epoch] = e
            }
            is EventBody.AudioEpochStart -> routeMap[b.epoch] = SessionManifest.Route(
                epoch = b.epoch,
                deviceType = FieldVoiceJson.encodeToJsonElement(
                    fieldvoice.core.model.session.DeviceType.serializer(), b.deviceType,
                ).jsonPrimitive.content,
                deviceName = b.deviceName,
            )
            is EventBody.Gap -> {
                val key = Triple(b.epoch, b.startFrame, b.cause.name)
                val prev = gapEnds[key]
                gapEnds[key] = listOfNotNull(prev, b.endFrame).maxOrNull()
            }
            else -> Unit
        }
    }
}

/** Torn-tail recovery report of [JsonlEventLog.open]. */
data class LogRecovery(val keptLines: Int, val droppedBytes: Long)

/**
 * [EventLogWriter] over a [FileCipher] stream. Opening an existing file recovers it: the cipher cuts
 * the torn segment, then any partial or unparsable last line (or a line whose seq doesn't increase) is
 * dropped, and the kept lines are rewritten to a new stream that replaces the file atomically (a
 * cipher stream can't be reopened for append). Appends then continue after the last kept seq.
 */
class JsonlEventLog private constructor(
    private val file: File,
    private var sink: AppendSink?,
    override val index: LogIndex,
    val recovery: LogRecovery,
    private val policy: DurabilityPolicy,
    private val nanoTime: () -> Long,
) : EventLogWriter {
    private val lock = Any()
    private var next: Long = (index.lastSeq ?: -1L) + 1
    private var lastSyncNs = nanoTime()
    private var dirty = false

    override val nextSeq: Long get() = synchronized(lock) { next }

    override fun append(tMonoNs: Long, boot: Int, body: EventBody, tUtcMs: Long?): SessionEvent = synchronized(lock) {
        val s = checkNotNull(sink) { "event log ${file.name} is closed" }
        val e = SessionEvent(seq = next, tMonoNs = tMonoNs, boot = boot, body = body, tUtcMs = tUtcMs)
        val line = (FieldVoiceJson.encodeToString(SessionEvent.serializer(), e) + "\n").toByteArray()
        s.write(line, 0, line.size)
        next++
        index.observe(e)
        dirty = true
        if (e.type in policy.syncTypes || nanoTime() - lastSyncNs >= policy.maxUnsyncedNs) syncLocked(s)
        e
    }

    override fun flush(durable: Boolean) = synchronized(lock) {
        val s = sink ?: return
        if (durable && dirty) syncLocked(s)
    }

    override fun close() = synchronized(lock) {
        sink?.close()
        sink = null
    }

    private fun syncLocked(s: AppendSink) {
        s.sync()
        dirty = false
        lastSyncNs = nanoTime()
    }

    companion object {
        fun open(
            file: File,
            aad: ByteArray,
            cipher: FileCipher,
            policy: DurabilityPolicy = DurabilityPolicy(),
            nanoTime: () -> Long = System::nanoTime,
        ): JsonlEventLog {
            file.parentFile?.mkdirs()
            val index = LogIndex()
            if (!file.exists()) {
                return JsonlEventLog(file, cipher.openAppend(file, aad), index, LogRecovery(0, 0), policy, nanoTime)
            }
            cipher.recoverTruncated(file, aad)
            val bytes = PackageIo.readPlain(cipher, file, aad)
            var keep = 0
            var pos = 0
            while (pos < bytes.size) {
                val nl = bytes.indexOf('\n'.code.toByte(), pos)
                if (nl < 0) break
                val e = runCatching {
                    FieldVoiceJson.decodeFromString(SessionEvent.serializer(), String(bytes, pos, nl - pos, Charsets.UTF_8))
                }.getOrNull() ?: break
                if (index.lastSeq != null && e.seq <= index.lastSeq!!) break
                index.observe(e)
                pos = nl + 1
                keep = pos
            }
            val tmp = File(file.parentFile, file.name + ".tmp")
            val sink = cipher.openAppend(tmp, aad)
            try {
                sink.write(bytes, 0, keep)
                sink.sync()
                PackageIo.replace(tmp, file)
            } catch (t: Throwable) {
                sink.close()
                throw t
            }
            return JsonlEventLog(file, sink, index, LogRecovery(index.lines, (bytes.size - keep).toLong()), policy, nanoTime)
        }

        private fun ByteArray.indexOf(b: Byte, from: Int): Int {
            for (i in from until size) if (this[i] == b) return i
            return -1
        }
    }
}

/**
 * The service's [EventSink] (08 §1.5): every event goes to the shift log; while a Session records,
 * also to its log. Each log numbers its own lines.
 */
class EventRouter(private val shiftLog: EventLogWriter?) : EventSink {
    private val lock = Any()
    private var session: EventLogWriter? = null

    /** Starts teeing into [log]; returns the previous session log, if one was attached. */
    fun attachSession(log: EventLogWriter): EventLogWriter? = synchronized(lock) { session.also { session = log } }

    /** Stops teeing; returns the detached log (the caller seals/closes it). */
    fun detachSession(): EventLogWriter? = synchronized(lock) { session.also { session = null } }

    val sessionLog: EventLogWriter? get() = synchronized(lock) { session }

    override fun emit(tMonoNs: Long, boot: Int, body: EventBody, tUtcMs: Long?) {
        synchronized(lock) {
            shiftLog?.append(tMonoNs, boot, body, tUtcMs)
            session?.append(tMonoNs, boot, body, tUtcMs)
        }
    }

    fun emit(tMonoNs: Long, boot: Int, body: EventBody) = emit(tMonoNs, boot, body, null)

    fun flush(durable: Boolean) = synchronized(lock) {
        shiftLog?.flush(durable)
        session?.flush(durable)
    }
}

/**
 * A Session log that also keeps its lines in memory, so an urgent Session's events can upload while it is
 * still recording (T3.6, 08 §3.5 hazard fast path). The file is encrypted in segments and can't be read
 * back until closed; this copy can. Lines are encoded exactly as [inner] writes them. Holds at most
 * [maxBytes]: past that, [snapshot] keeps the first lines (the start and the urgent hint) and drops the rest.
 */
class LiveEventCopy(private val inner: EventLogWriter, private val maxBytes: Int = DEFAULT_MAX_BYTES) : EventLogWriter by inner {
    private val lock = Any()
    private val buf = java.io.ByteArrayOutputStream()

    override fun append(tMonoNs: Long, boot: Int, body: EventBody, tUtcMs: Long?): SessionEvent {
        val e = inner.append(tMonoNs, boot, body, tUtcMs)
        val line = (FieldVoiceJson.encodeToString(SessionEvent.serializer(), e) + "\n").toByteArray()
        synchronized(lock) { if (buf.size() + line.size <= maxBytes) buf.write(line, 0, line.size) }
        return e
    }

    /** Every complete line appended so far (any thread). */
    fun snapshot(): ByteArray = synchronized(lock) { buf.toByteArray() }

    companion object {
        const val DEFAULT_MAX_BYTES = 1 shl 20
    }
}
