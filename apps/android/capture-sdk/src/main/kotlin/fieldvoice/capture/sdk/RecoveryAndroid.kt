package fieldvoice.capture.sdk

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import fieldvoice.capture.sdk.runtime.ExitKind
import fieldvoice.capture.sdk.runtime.RecoverySnapshot
import fieldvoice.capture.sdk.runtime.SnapshotStore

/**
 * The recovery snapshot (08 §2.6) in private SharedPreferences, written with `commit()` on the capture
 * thread (a few hundred bytes, once per change of state class and once a minute). Excluded from backup
 * with the rest of the app's data (10 §4.6). Replaces T2.7's boot-count `ShiftMarker`.
 *
 * Deviation from 08: SharedPreferences, not DataStore (no new dependency; `commit()` is synchronous and
 * atomic per file, which is all a snapshot needs).
 */
internal class PrefsSnapshotStore(context: Context) : SnapshotStore {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    override fun load(): RecoverySnapshot? {
        val state = prefs.getString(K_STATE, null) ?: return null
        return RecoverySnapshot(
            state = state,
            shiftId = prefs.getString(K_SHIFT, null),
            sessionId = prefs.getString(K_SESSION, null),
            autoResume = prefs.getBoolean(K_AUTO_RESUME, false),
            pauseReason = prefs.getString(K_PAUSE, null),
            boot = prefs.getInt(K_BOOT, -1),
            savedUtcMs = prefs.getLong(K_SAVED_UTC, 0),
            savedMonoNs = prefs.getLong(K_SAVED_MONO, 0),
            heartbeatUtcMs = prefs.getLong(K_HB_UTC, 0),
            heartbeatMonoNs = prefs.getLong(K_HB_MONO, 0),
        )
    }

    @Synchronized
    override fun save(s: RecoverySnapshot) {
        prefs.edit()
            .putString(K_STATE, s.state)
            .putString(K_SHIFT, s.shiftId)
            .putString(K_SESSION, s.sessionId)
            .putBoolean(K_AUTO_RESUME, s.autoResume)
            .putString(K_PAUSE, s.pauseReason)
            .putInt(K_BOOT, s.boot)
            .putLong(K_SAVED_UTC, s.savedUtcMs)
            .putLong(K_SAVED_MONO, s.savedMonoNs)
            .putLong(K_HB_UTC, s.heartbeatUtcMs)
            .putLong(K_HB_MONO, s.heartbeatMonoNs)
            .commit()
    }

    @Synchronized
    override fun heartbeat(utcMs: Long, monoNs: Long) {
        if (!prefs.contains(K_STATE)) return
        prefs.edit().putLong(K_HB_UTC, utcMs).putLong(K_HB_MONO, monoNs).commit()
    }

    @Synchronized
    override fun clear() {
        val e = prefs.edit()
        SNAPSHOT_KEYS.forEach { e.remove(it) }
        e.commit()
    }

    @Synchronized
    override fun clearIf(expected: RecoverySnapshot): Boolean {
        val cur = load() ?: return true
        if (cur.shiftId != expected.shiftId || cur.savedUtcMs != expected.savedUtcMs || cur.state != expected.state) return false
        clear()
        return true
    }

    override var lastExitHandledUtcMs: Long
        get() = prefs.getLong(K_LAST_EXIT, 0)
        set(v) { prefs.edit().putLong(K_LAST_EXIT, v).commit() }

    companion object {
        const val PREFS = "fieldvoice.recovery"
        private const val K_STATE = "state"
        private const val K_SHIFT = "shift"
        private const val K_SESSION = "session"
        private const val K_AUTO_RESUME = "auto_resume"
        private const val K_PAUSE = "pause"
        private const val K_BOOT = "boot"
        private const val K_SAVED_UTC = "saved_utc"
        private const val K_SAVED_MONO = "saved_mono"
        private const val K_HB_UTC = "hb_utc"
        private const val K_HB_MONO = "hb_mono"
        private const val K_LAST_EXIT = "last_exit_utc"
        private val SNAPSHOT_KEYS = listOf(K_STATE, K_SHIFT, K_SESSION, K_AUTO_RESUME, K_PAUSE, K_BOOT, K_SAVED_UTC, K_SAVED_MONO, K_HB_UTC, K_HB_MONO)

        /** `Settings.Global.BOOT_COUNT`, or -1 if the device doesn't report it. */
        fun bootCount(context: Context): Int =
            android.provider.Settings.Global.getInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, -1)
    }
}

/**
 * 08 §2.6 step 1: how the previous process ended, from `ApplicationExitInfo` (API 30+). Each record is
 * handled once ([SnapshotStore.lastExitHandledUtcMs]); API 29 and "nothing new" give [ExitKind.UNKNOWN].
 */
internal object ExitReasons {
    fun lastExit(context: Context, store: SnapshotStore): ExitKind {
        if (Build.VERSION.SDK_INT < 30) return ExitKind.UNKNOWN
        val am = context.getSystemService(ActivityManager::class.java) ?: return ExitKind.UNKNOWN
        val seen = store.lastExitHandledUtcMs
        val last = runCatching { am.getHistoricalProcessExitReasons(context.packageName, 0, 16) }.getOrDefault(emptyList())
            .filter { (it.processName == null || it.processName == context.packageName) && it.timestamp > seen }
            .maxByOrNull { it.timestamp } ?: return ExitKind.UNKNOWN
        store.lastExitHandledUtcMs = last.timestamp
        return classify(last.reason)
    }

    /**
     * [K reason constants]. `USER_REQUESTED` is Task Manager "Stop" (F8); `USER_STOPPED` (force stop from
     * Settings) is treated the same. A self-exit or freezer kill counts as killed: the shift didn't end
     * by the worker's choice.
     */
    fun classify(reason: Int): ExitKind = when (reason) {
        ApplicationExitInfo.REASON_USER_REQUESTED, ApplicationExitInfo.REASON_USER_STOPPED -> ExitKind.USER_STOP
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> ExitKind.PERMISSION_CHANGE
        ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE, ApplicationExitInfo.REASON_ANR -> ExitKind.CRASHED
        REASON_PACKAGE_UPDATED -> ExitKind.UPDATED
        else -> ExitKind.KILLED
    }

    /** `ApplicationExitInfo.REASON_PACKAGE_UPDATED` (API 33). */
    private const val REASON_PACKAGE_UPDATED = 16
}
