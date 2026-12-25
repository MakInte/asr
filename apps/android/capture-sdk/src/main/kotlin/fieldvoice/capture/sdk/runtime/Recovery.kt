package fieldvoice.capture.sdk.runtime

import fieldvoice.capture.sdk.state.CaptureModel
import fieldvoice.capture.sdk.state.CaptureState
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.ShiftId
import fieldvoice.storage.SealResult

/**
 * What survives a process death about the capture state machine (08 §2.6): written by the
 * `PersistSnapshot` effect on every change of state class, and by the 60 s heartbeat. No content, no
 * location: the state's wire name, the shift and the open Session's ids, and when it was written.
 *
 * [boot]/[heartbeatMonoNs] tell a reboot apart from a kill: a new boot count, or a monotonic clock that
 * went backwards.
 */
data class RecoverySnapshot(
    val state: String,
    val shiftId: String?,
    val sessionId: String? = null,
    /** Paused only: the pause would have ended on its own (08 §2.6 "user pause with auto-resume"). */
    val autoResume: Boolean = false,
    val pauseReason: String? = null,
    val boot: Int,
    val savedUtcMs: Long,
    val savedMonoNs: Long,
    val heartbeatUtcMs: Long = savedUtcMs,
    val heartbeatMonoNs: Long = savedMonoNs,
) {
    val active: Boolean get() = state != OFF

    companion object {
        const val OFF = "off"

        fun of(model: CaptureModel, boot: Int, utcMs: Long, monoNs: Long): RecoverySnapshot {
            val s = model.state
            val session = when (s) {
                is CaptureState.Recording -> s.session.value
                is CaptureState.Closing -> s.rec.session.value
                is CaptureState.Finalizing -> s.session.value
                else -> null
            }
            val paused = s as? CaptureState.Paused
            return RecoverySnapshot(
                state = s.wire, shiftId = model.shift?.id?.value, sessionId = session,
                autoResume = paused?.autoResume == true, pauseReason = paused?.reason?.wire,
                boot = boot, savedUtcMs = utcMs, savedMonoNs = monoNs,
            )
        }
    }
}

/** Where the snapshot lives (SharedPreferences on the device, written with `commit()`). */
interface SnapshotStore {
    fun load(): RecoverySnapshot?
    fun save(s: RecoverySnapshot)
    /** Updates the stored snapshot's heartbeat, if there is one. */
    fun heartbeat(utcMs: Long, monoNs: Long)
    fun clear()
    /** Clears only if the stored snapshot is still [expected]'s save (a newer shift's snapshot stays). */
    fun clearIf(expected: RecoverySnapshot): Boolean

    /** The newest `ApplicationExitInfo` timestamp already handled, so one exit is handled once. */
    var lastExitHandledUtcMs: Long

    object None : SnapshotStore {
        override fun load(): RecoverySnapshot? = null
        override fun save(s: RecoverySnapshot) {}
        override fun heartbeat(utcMs: Long, monoNs: Long) {}
        override fun clear() {}
        override fun clearIf(expected: RecoverySnapshot) = false
        override var lastExitHandledUtcMs: Long = 0
    }
}

class MemorySnapshotStore : SnapshotStore {
    @Volatile private var s: RecoverySnapshot? = null
    override var lastExitHandledUtcMs: Long = 0
    override fun load() = s
    override fun save(s: RecoverySnapshot) { this.s = s }
    @Synchronized override fun heartbeat(utcMs: Long, monoNs: Long) { s = s?.copy(heartbeatUtcMs = utcMs, heartbeatMonoNs = monoNs) }
    override fun clear() { s = null }
    @Synchronized override fun clearIf(expected: RecoverySnapshot): Boolean {
        val cur = s ?: return true
        if (cur.shiftId != expected.shiftId || cur.savedUtcMs != expected.savedUtcMs || cur.state != expected.state) return false
        s = null
        return true
    }
}

/** How the previous process ended (`ApplicationExitInfo`, API 30+; 08 §2.6 step 1). */
enum class ExitKind {
    /** No record (API 29, or nothing new since the last check). */
    UNKNOWN,
    /** Task Manager "Stop" / force stop (F8): the user ended the shift. */
    USER_STOP,
    /** A runtime permission was revoked (E11). */
    PERMISSION_CHANGE,
    /** Low memory, signalled, OEM battery killer, other (E7). */
    KILLED,
    CRASHED,
    /** The app was updated (E15). */
    UPDATED,
}

enum class RecoveryAlert {
    /** "Listening stopped — tap to resume" (E7). The tap opens the visible trampoline (F11). */
    TAP_TO_RESUME,
    /** "Recording interrupted — saved 0:42 of audio", tap to resume. */
    RECORDING_INTERRUPTED,
    /** "Microphone permission was removed. Open the app to restore." (E11) */
    PERMISSION_LOST,
    /** "Shift interrupted by restart — tap to start" (E15, F12). */
    RESTART,
}

/** Where an interrupted shift's row ends up and what the worker is told. */
data class RecoveryPlan(val shiftInterrupted: Boolean?, val alert: RecoveryAlert?) {
    companion object {
        val NOTHING = RecoveryPlan(null, null)
    }
}

/**
 * 08 §2.6's table as data. **Never** an auto-restart: every outcome is at most a notification whose tap
 * opens a visible screen (step 5, F11).
 *
 * | State at death | Shift row | Alert |
 * |---|---|---|
 * | Off / none | – | – |
 * | any, Task Manager stop (F8) | ENDED | – |
 * | Stopping | ENDED | – |
 * | any, after a reboot or an update | INTERRUPTED | RESTART (Recording: RECORDING_INTERRUPTED) |
 * | any, mic permission revoked | INTERRUPTED | PERMISSION_LOST |
 * | Recording | INTERRUPTED | RECORDING_INTERRUPTED |
 * | Paused, manual (no auto-resume) | INTERRUPTED | – |
 * | Starting, Idle, Closing, Finalizing, Paused with auto-resume | INTERRUPTED | TAP_TO_RESUME |
 */
object RecoveryRules {
    fun plan(snap: RecoverySnapshot?, exit: ExitKind, rebooted: Boolean, micGranted: Boolean): RecoveryPlan {
        if (snap == null || !snap.active) return RecoveryPlan.NOTHING
        if (exit == ExitKind.USER_STOP || snap.state == WIRE_STOPPING) return RecoveryPlan(false, null)
        val alert = when {
            !micGranted -> RecoveryAlert.PERMISSION_LOST
            snap.state == WIRE_RECORDING -> RecoveryAlert.RECORDING_INTERRUPTED
            rebooted || exit == ExitKind.UPDATED -> RecoveryAlert.RESTART
            snap.state == WIRE_PAUSED && !snap.autoResume -> null
            else -> RecoveryAlert.TAP_TO_RESUME
        }
        return RecoveryPlan(true, alert)
    }

    private const val WIRE_RECORDING = "recording"
    private const val WIRE_PAUSED = "paused"
    private const val WIRE_STOPPING = "stopping"
}

/** Posts the recovery notification; false if it couldn't be shown (notifications off, E12). */
fun interface RecoveryAlerts {
    fun post(alert: RecoveryAlert, savedAudioMs: Long?): Boolean
}

/** What one recovery did (for logs, tests and the app's banner). */
data class RecoveryOutcome(
    val exit: ExitKind,
    val snapshot: RecoverySnapshot?,
    val rebooted: Boolean,
    val plan: RecoveryPlan,
    val sealed: Map<SessionId, SealResult>,
    val alertPosted: Boolean,
    val savedAudioMs: Long?,
) {
    /** Sessions this recovery sealed or found unrecoverable (for apps that don't see storage types). */
    val recoveredSessionIds: List<String> get() = sealed.keys.map { it.value }
}

/**
 * `StartupRecovery` (08 §2.6): runs at every process start (`CaptureSdk.configure`, which boot and
 * package-replaced broadcasts also cause) and from `SweepWorker` when a shift died without its process.
 *
 * 1. [exit] is the classified `ApplicationExitInfo` (the caller reads it).
 * 2. Every unsealed package is sealed ([recoverPackages]: `Sealer.recover`, stored closing reason or
 *    `process_death`; parts released once sealed).
 * 3. Room catches up ([index] `reconcile`) and every pending Session gets upload work ([kickUploads]).
 * 4. The snapshot's shift row becomes INTERRUPTED (ENDED for a user stop or Stopping) and the alert of
 *    [RecoveryRules] is posted.
 * 5. The snapshot is reset to Off (only if no newer shift wrote one meanwhile). Nothing here starts the
 *    capture service.
 */
class StartupRecovery(
    private val snapshots: SnapshotStore,
    private val recoverPackages: () -> Map<SessionId, SealResult>,
    private val index: SessionIndex,
    private val kickUploads: () -> Unit,
    private val alerts: RecoveryAlerts,
    private val bootCount: () -> Int,
    private val monoNowNs: () -> Long,
    private val micGranted: () -> Boolean,
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
) {
    fun run(snapshot: RecoverySnapshot?, exit: ExitKind): RecoveryOutcome {
        val sealed = try {
            recoverPackages()
        } catch (e: Exception) {
            log("recovery: sealing failed", e)
            emptyMap()
        }
        index.reconcile(sealed)
        runCatching(kickUploads).onFailure { log("recovery: upload kick failed", it) }

        val rebooted = snapshot != null && snapshot.active && rebootedSince(snapshot)
        val plan = RecoveryRules.plan(snapshot, exit, rebooted, micGranted())
        snapshot?.shiftId?.let { id -> plan.shiftInterrupted?.let { index.shiftClosed(ShiftId(id), interrupted = it) } }
        val saved = snapshot?.sessionId?.let { (sealed[SessionId(it)] as? SealResult.Sealed)?.manifest?.durationMs }
        val posted = plan.alert?.let { a ->
            try {
                alerts.post(a, saved)
            } catch (e: Exception) {
                log("recovery: alert failed", e)
                false
            }
        } ?: false
        snapshot?.let { snapshots.clearIf(it) }
        return RecoveryOutcome(exit, snapshot, rebooted, plan, sealed, posted, saved)
    }

    private fun rebootedSince(s: RecoverySnapshot): Boolean {
        val boot = bootCount()
        if (boot > 0 && s.boot > 0 && boot != s.boot) return true
        return monoNowNs() < s.heartbeatMonoNs
    }
}
