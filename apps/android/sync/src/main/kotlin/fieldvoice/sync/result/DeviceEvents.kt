package fieldvoice.sync.result

import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.ApiResult
import fieldvoice.sync.api.ReadClient
import fieldvoice.sync.api.SseEvent
import fieldvoice.sync.trust.WipeOrder
import kotlinx.serialization.Serializable
import okhttp3.Call
import kotlin.random.Random

/** What the device event stream asks for. Calls come on the listener's thread: enqueue work, don't block. */
interface DeviceEventSink {
    /** Fetch everything: a fresh stream, or one the server couldn't replay. */
    fun resync()

    /** Something of [type] changed for this device (`session_result`, `report`, `hazard_flag`, ...); [high]: review now. */
    fun changed(type: String, high: Boolean)
}

/**
 * What the phone does with the stream: results are fetched (expedited when the server says a review waits)
 * for a fresh stream, a reset, and `session_result`, `report` or `transcript_ready` (whose fetch stores the
 * transcript to check, T7.6); every kind goes to [changes] for screens
 * that list faults, alerts or orders ([RESYNC] for "anything"). Nothing here can start capture (10 §0 item 2).
 */
class ResultEventSink(
    private val results: () -> ResultFetchScheduler?,
    private val changes: (String) -> Unit = {},
) : DeviceEventSink {
    override fun resync() {
        results()?.syncAll(expedited = false, includeReviewing = true)
        changes(RESYNC)
    }

    override fun changed(type: String, high: Boolean) {
        // transcript_ready (Rscribe T7.6): a transcript waits for its scouter's check; the fetch stores it.
        if (type == "session_result" || type == "report" || type == "transcript_ready") results()?.syncAll(expedited = high, includeReviewing = true)
        changes(type)
    }

    companion object {
        const val RESYNC = "resync"
    }
}

/**
 * Keeps the read slot's `GET /events/device` stream open (plan 0.4) while [start]ed: the appliance's way to tell
 * the phone to fetch, in place of FCM, with no outside service. A stream resumes from the last event id it
 * saw (kept in memory: a new process does a full fetch anyway). Network failures and server restarts back off
 * exponentially with jitter, from the server's `retry` (5 s) to [MAX_BACKOFF_MS]. It stops by itself when the
 * slot has no credential, the server refuses it, or the device is revoked; [onCredentialsChanged] starts it again.
 */
class DeviceEventListener(
    private val client: () -> ReadClient?,
    private val sink: DeviceEventSink,
    private val log: (String) -> Unit = {},
    private val sleep: (Long) -> Unit = Thread::sleep,
    private val random: Random = Random.Default,
    private val onWipe: (WipeOrder) -> Unit = {},
) {
    @Volatile var lastEventId: String? = null
        private set

    /** The app wants the stream (between [start] and [stop]), whether or not one is open now. */
    private var wanted = false
    private var run: Run? = null

    /** One connection loop on its own thread. A stopped one finishes alone; a new [start] never reuses it. */
    internal class Run {
        @Volatile var active = true
        @Volatile var call: Call? = null
        var thread: Thread? = null
    }

    /** Opens the stream if it isn't open (also after it stopped itself: a new credential may change the answer). */
    @Synchronized
    fun start() {
        wanted = true
        if (run?.active == true) return
        val r = Run()
        run = r
        r.thread = Thread({ loop(r) }, "fv-device-events").also {
            it.isDaemon = true
            it.start()
        }
    }

    /** Closes the stream (the app left the foreground and no shift runs). */
    @Synchronized
    fun stop() {
        wanted = false
        run?.let {
            it.active = false
            it.call?.cancel()
            it.thread?.interrupt()
        }
        run = null
    }

    /** Signed in, out, or as someone else: the old position means nothing now. Reopens a wanted stream. */
    @Synchronized
    fun onCredentialsChanged() {
        val was = wanted
        stop()
        lastEventId = null
        if (was) start()
    }

    private fun loop(r: Run) {
        var failures = 0
        try {
            while (r.active) {
                when (val step = connectOnce(r)) {
                    Step.Now -> failures = 0
                    is Step.Backoff -> {
                        failures = if (step.reset) 1 else failures + 1
                        sleep(backoffMs(failures, step.floorMs))
                    }
                    Step.Stop -> r.active = false
                }
            }
        } catch (_: InterruptedException) {
            // stop()
        }
    }

    /** One connection, start to end. Visible for tests. */
    internal fun connectOnce(r: Run = Run()): Step {
        val api = client() ?: return Step.Stop.also { log("no read client: stream stopped") }
        var ended: String? = null
        var ready = false
        val result = api.streamDeviceEvents(lastEventId, started = { r.call = it }) { e ->
            if (!r.active) return@streamDeviceEvents false
            when (e.type) {
                "ready" -> {
                    ready = true
                    // A fresh stream names the head: fetch everything now that nothing can fall between.
                    if (e.id != null) {
                        lastEventId = e.id
                        sink.resync()
                    }
                }
                "reset" -> {
                    ready = true
                    lastEventId = e.id
                    sink.resync()
                }
                "end" -> {
                    val w = runCatching { FieldVoiceJson.decodeFromString(Wire.serializer(), e.data) }.getOrNull()
                    ended = w?.reason ?: "unknown"
                    // A revoked device's last frame carries the wipe, if one was ordered (T8.19): verified by onWipe.
                    if (w?.reason == "device_revoked" && w.wipe != null) onWipe(WipeOrder(w.wipe, w.endorsements.orEmpty()))
                    return@streamDeviceEvents false
                }
                "message" -> message(e)
            }
            true
        }
        r.call = null
        if (!r.active) return Step.Stop
        return when (result) {
            is ApiResult.Ok -> when (ended) {
                null -> Step.Backoff(result.value.retryMs ?: DEFAULT_RETRY_MS, reset = ready) // the server went away
                "device_revoked" -> Step.Stop.also { log("device revoked: stream stopped") }
                else -> Step.Now // token_expired, or the server closing: reconnect with a fresh token
            }
            ApiFailure.NoCredential, is ApiFailure.AuthRequired -> Step.Stop.also { log("no credential: stream stopped") }
            is ApiFailure.Http -> when {
                result.status == 400 && lastEventId != null -> Step.Now.also { lastEventId = null } // an id this server never sent
                result.status == 403 -> Step.Stop.also { log("stream refused: http 403 ${result.problem?.code.orEmpty()}") }
                else -> Step.Backoff((result.retryAfterSeconds ?: 0L) * 1000).also { log("stream failed: http ${result.status}") }
            }
            is ApiFailure.Network -> Step.Backoff(DEFAULT_RETRY_MS, reset = ready)
            is ApiFailure.BadResponse -> Step.Backoff(DEFAULT_RETRY_MS).also { log("stream failed: ${result.message}") }
        }
    }

    private fun message(e: SseEvent) {
        // One this phone can't read is passed over: replaying it would not make it readable.
        val w = runCatching { FieldVoiceJson.decodeFromString(Wire.serializer(), e.data) }.getOrNull()
        if (w?.t == "sync" && w.type != null) sink.changed(w.type, w.high)
        if (e.id != null) lastEventId = e.id
    }

    /** Half to all of an exponential ceiling, never under [floorMs]. */
    internal fun backoffMs(failures: Int, floorMs: Long): Long {
        val ceiling = (BASE_BACKOFF_MS shl (failures - 1).coerceIn(0, 16)).coerceAtMost(MAX_BACKOFF_MS)
        val jittered = ceiling / 2 + random.nextLong(ceiling / 2 + 1)
        return maxOf(floorMs, jittered).coerceAtMost(MAX_BACKOFF_MS)
    }

    internal sealed interface Step {
        data object Now : Step
        data class Backoff(val floorMs: Long, val reset: Boolean = false) : Step
        data object Stop : Step
    }

    @Serializable
    private data class Wire(
        val t: String? = null,
        val type: String? = null,
        val high: Boolean = false,
        val reason: String? = null,
        val wipe: String? = null,
        val endorsements: List<String>? = null,
    )

    companion object {
        const val DEFAULT_RETRY_MS = 5_000L
        const val BASE_BACKOFF_MS = 2_000L
        const val MAX_BACKOFF_MS = 5 * 60_000L
    }
}
