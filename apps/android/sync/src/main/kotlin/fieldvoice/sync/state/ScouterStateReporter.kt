package fieldvoice.sync.state

import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.ApiResult
import fieldvoice.sync.api.ReadClient
import fieldvoice.sync.api.ScouterState
import fieldvoice.sync.api.ScouterStateName
import fieldvoice.sync.api.ScouterStateReport
import fieldvoice.sync.api.StatePosition
import fieldvoice.sync.config.VerifiedSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.Instant

/** What the scouter chose on the phone, over what the phone works out. */
sealed interface Availability {
    data object Free : Availability
    data class Unavailable(val reason: String? = null) : Availability
    data class EnRoute(val workOrderId: String) : Availability
}

/** What the phone knows of its scouter now (CaptureSdk's shift state, the check queue, the scouter's choice). */
data class ScouterFacts(
    val onShift: Boolean = false,
    val shiftId: String? = null,
    /** A Session is open (recording, closing). */
    val sessionId: String? = null,
    /** The oldest transcript waiting for the scouter's check on this phone. */
    val checkWaiting: String? = null,
    val availability: Availability = Availability.Free,
)

/**
 * Tells the server where the scouter stands (Rscribe T7.12; `PUT /devices/{id}/state`, T7.11): on every change
 * of [ScouterFacts], and every [HEARTBEAT_MS] during a shift, with the battery level. Only the latest report
 * waits to go: a change while offline replaces what was waiting, so a reconnect sends one report, not a backlog.
 * `off_shift` goes once at the end of a shift and then nothing until the next.
 *
 * The phone's fix goes only when the org's verified `live_positions` is on, from the server's own answer in
 * this process (D1, [VerifiedSettings.Snapshot.boolFetched]); otherwise the server places the scouter at their
 * latest report. The server's answer ([server]) may differ from what was sent: it keeps a waiting check or a
 * job it set over a phone's `available`.
 *
 * [update] from any thread; [tick] on one worker thread (blocking network).
 */
class ScouterStateReporter(
    private val api: () -> ReadClient?,
    private val deviceId: () -> String?,
    private val settings: VerifiedSettings,
    private val battery: () -> Int?,
    /** The latest fix of the shift's trail, or null. */
    private val fix: () -> StatePosition?,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
) {
    private var facts = ScouterFacts()
    private var pending: ScouterStateReport? = null
    private var lastSentMs: Long? = null
    private var lastSentKey: Key? = null
    private var notBeforeMs = 0L

    private val _server = MutableStateFlow<ScouterState?>(null)
    /** The server's last answer; null before one, or after `off_shift`. */
    val server: StateFlow<ScouterState?> = _server.asStateFlow()

    sealed interface Outcome {
        data object Idle : Outcome
        data class Sent(val state: ScouterStateName) : Outcome
        data class Retry(val reason: String) : Outcome
        data class Dropped(val reason: String) : Outcome
    }

    private data class Key(val state: ScouterStateName, val sessionId: String?, val workOrderId: String?, val shiftId: String?)

    /** New facts. A change of what is reported queues a report stamped now. Any thread. */
    @Synchronized
    fun update(next: ScouterFacts): Boolean {
        val wasOn = facts.onShift
        facts = next
        if (!next.onShift && !wasOn) return false   // off and staying off: nothing to say
        val report = derive(next, nowMs())
        if (keyOf(report) == (pending?.let(::keyOf) ?: lastSentKey)) return false
        pending = report
        return true
    }

    /** Sends what waits, or a heartbeat when the last report is [HEARTBEAT_MS] old during a shift. Blocking. */
    fun tick(): Outcome {
        val report = synchronized(this) {
            val now = nowMs()
            if (now < notBeforeMs) return Outcome.Retry("rate limited")
            pending ?: if (facts.onShift && (lastSentMs == null || now - lastSentMs!! >= HEARTBEAT_MS)) {
                derive(facts, now).also { pending = it }
            } else null
        } ?: return Outcome.Idle
        val client = api() ?: return Outcome.Retry("no read client")
        val device = deviceId() ?: return Outcome.Retry("not enrolled")
        val live = settings.refresh().let { it?.boolFetched(LIVE_POSITIONS) == true }
        val sent = report.copy(battery = battery(), position = if (live) fix() else null)
        val r = client.putScouterState(device, sent)
        synchronized(this) {
            return when (r) {
                is ApiResult.Ok -> {
                    done(report)
                    _server.value = r.value.takeIf { report.state != ScouterStateName.OFF_SHIFT }
                    Outcome.Sent(r.value.state)
                }
                is ApiFailure.Http -> when {
                    r.status == 429 -> {
                        notBeforeMs = nowMs() + (r.retryAfterSeconds?.times(1000) ?: RATE_BACKOFF_MS)
                        Outcome.Retry("429")
                    }
                    r.retryable -> Outcome.Retry("${r.status}")
                    else -> {   // 404 (not this device's), 422 (a clock far ahead): this report never goes
                        log("scouter state ${report.state.wire}: ${r.status} ${r.problem?.code}; dropped")
                        done(report)
                        Outcome.Dropped("${r.status} ${r.problem?.code}")
                    }
                }
                is ApiFailure -> Outcome.Retry(r.toString())
            }
        }
    }

    private fun done(report: ScouterStateReport) {
        if (pending === report) pending = null
        lastSentMs = nowMs()
        lastSentKey = keyOf(report)
    }

    private fun keyOf(r: ScouterStateReport) = Key(r.state, r.sessionId, r.workOrderId, r.shiftId)

    companion object {
        const val HEARTBEAT_MS = 60_000L
        const val RATE_BACKOFF_MS = 30_000L
        const val LIVE_POSITIONS = "live_positions"

        /** The state the facts make: a shift's end, then an open Session, then the scouter's choice, then a waiting check. */
        fun derive(f: ScouterFacts, nowMs: Long): ScouterStateReport {
            val at = Instant.ofEpochMilli(nowMs).toString()
            val base = ScouterStateReport(ScouterStateName.AVAILABLE, at, shiftId = f.shiftId)
            val a = f.availability
            return when {
                !f.onShift -> base.copy(state = ScouterStateName.OFF_SHIFT)
                f.sessionId != null -> base.copy(state = ScouterStateName.REPORTING, sessionId = f.sessionId)
                a is Availability.Unavailable -> base.copy(state = ScouterStateName.UNAVAILABLE, reason = a.reason)
                a is Availability.EnRoute -> base.copy(state = ScouterStateName.EN_ROUTE, workOrderId = a.workOrderId)
                f.checkWaiting != null -> base.copy(state = ScouterStateName.VERIFYING, sessionId = f.checkWaiting)
                else -> base
            }
        }
    }
}
