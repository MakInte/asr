package fieldvoice.sync.trail

import fieldvoice.core.model.session.TrailPoint
import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.ApiResult
import fieldvoice.sync.api.ReadClient
import fieldvoice.sync.api.UploadClient
import fieldvoice.sync.api.UploadResult
import fieldvoice.sync.trust.ConfigVerdict
import fieldvoice.sync.trust.UploadTrust
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * The org's verified `shift_trail_upload` (SEC-29, X5): whether the trail goes to the server during a shift,
 * not only with reports. Off until a `getConfig` answer verified by the pinned receipt key, for this device,
 * says on; off again when a later one says off or the server refuses a shift batch. Not stored: each process
 * asks again, and until it has an answer nothing leaves the phone.
 *
 * The answer is bound to the device, not the user: the server resolves `device_id` from the DPoP key, while
 * its `user_id` is the server's own user id, not the sign-in subject the phone knows.
 */
class ShiftTrailPolicy(
    private val read: () -> ReadClient?,
    private val trust: () -> UploadTrust?,
    /** The enrolled device, or null before enrolment. */
    private val deviceId: () -> String?,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
) {
    @Volatile var enabled: Boolean = false
        private set
    @Volatile private var checkedMs: Long? = null

    /** Asks the server when the last answer is older than [REFRESH_MS] (or [force]). Blocking. */
    @Synchronized
    fun refresh(force: Boolean = false) {
        val last = checkedMs
        if (!force && last != null && nowMs() - last < REFRESH_MS) return
        val client = read() ?: return
        val signer = trust() ?: return
        val device = deviceId() ?: return
        when (val r = client.getConfig()) {
            is ApiResult.Ok -> {
                checkedMs = nowMs()
                when (val v = signer.verifyConfig(r.value.jws)) {
                    is ConfigVerdict.Rejected -> { enabled = false; log("config not trusted: ${v.reason}") }
                    is ConfigVerdict.Verified -> {
                        val c = v.config
                        val on = c.settings["shift_trail_upload"]?.jsonPrimitive?.booleanOrNull == true
                        enabled = if (c.deviceId != device) {
                            log("config is for device ${c.deviceId}, not this one"); false
                        } else on
                    }
                }
            }
            is ApiFailure -> log("config fetch failed: $r") // keep the last verified answer; ask again next time
        }
    }

    /** The server refused a shift batch (`trail_upload_off`): off until the next verified answer says on. */
    fun refused() {
        enabled = false
        checkedMs = nowMs()
    }

    companion object {
        const val REFRESH_MS = 30 * 60_000L
    }
}

/**
 * Sends the shift's trail every few minutes when [ShiftTrailPolicy] is on (SEC-29, X5): the points after the
 * last stored one, as a batch with a fresh ULID. A batch that failed for a transient reason is sent again with
 * the same id and points (the server dedupes), so nothing is lost or stored twice. Not thread-safe: one caller.
 */
class ShiftTrailUploader(
    private val api: () -> UploadClient?,
    private val deviceId: () -> String?,
    private val policy: ShiftTrailPolicy,
    /** The phone's trail now (this shift's points, in time order). */
    private val points: () -> List<TrailPoint>,
    private val newBatchId: () -> String,
    private val log: (String) -> Unit = {},
) {
    private data class Batch(val id: String, val points: List<TrailPoint>)

    private var cursor: Pair<Int, Long>? = null
    private var pending: Batch? = null

    sealed interface Outcome {
        data object Off : Outcome
        data object Nothing : Outcome
        data class Sent(val points: Int) : Outcome
        data class Retry(val reason: String) : Outcome
        data object Refused : Outcome
    }

    /** One pass. Blocking. */
    fun tick(): Outcome {
        if (!policy.enabled) {
            pending = null
            return Outcome.Off
        }
        val client = api() ?: return Outcome.Retry("no upload client")
        val device = deviceId() ?: return Outcome.Retry("not enrolled")
        val batch = pending ?: next()?.also { pending = it } ?: return Outcome.Nothing
        return when (val r = client.putTrailBatch(device, batch.id, batch.points)) {
            is UploadResult.Stored<*>, is UploadResult.Duplicate<*> -> done(batch).let { Outcome.Sent(batch.points.size) }
            is UploadResult.Conflict -> { log("shift trail batch ${batch.id}: 409 ${r.problem?.code}"); done(batch); Outcome.Retry("conflict") }
            is ApiFailure.Http -> when {
                r.status == 403 && r.problem?.code == TRAIL_UPLOAD_OFF -> {
                    pending = null
                    policy.refused()
                    log("the server takes the trail only with reports; shift upload off")
                    Outcome.Refused
                }
                r.retryable -> Outcome.Retry("${r.status}")
                else -> { log("shift trail batch ${batch.id}: ${r.status} ${r.problem?.code}; dropped"); done(batch); Outcome.Retry("${r.status}") }
            }
            is ApiFailure -> Outcome.Retry(r.toString())
        }
    }

    private fun next(): Batch? {
        val c = cursor
        val fresh = points().filter { c == null || it.boot > c.first || (it.boot == c.first && it.tMonoNs > c.second) }
        if (fresh.isEmpty()) return null
        return Batch(newBatchId(), fresh.take(MAX_POINTS))
    }

    private fun done(batch: Batch) {
        val last = batch.points.last()
        cursor = last.boot to last.tMonoNs
        pending = null
    }

    companion object {
        const val TRAIL_UPLOAD_OFF = "trail_upload_off"
        /** Every 5 minutes during a shift (X5 coverage needs minutes, not seconds). */
        const val PERIOD_MS = 5 * 60_000L
        const val MAX_POINTS = 2_000
    }
}
