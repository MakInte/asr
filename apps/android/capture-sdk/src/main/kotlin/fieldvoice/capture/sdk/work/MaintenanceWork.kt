package fieldvoice.capture.sdk.work

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import fieldvoice.capture.sdk.CaptureSdk
import java.util.concurrent.TimeUnit

/**
 * `SweepWorker`, every 15 min (08 §3.5): a shift that died without its process gets its recovery and
 * "Tap to resume" alert (E7), pending Sessions are re-kicked, missing results fetched (b, T4.2) and unsent
 * revisions sent (e, T4.5). It **never starts capture**: the alert's tap opens the visible trampoline
 * (F11). Item (d) PART_CLOSED encode has nothing to act on (capture encodes on its thread).
 */
class SweepWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (!CaptureSdk.isConfigured) return Result.success()
        CaptureSdk.sweep()
        return Result.success()
    }
}

/**
 * `RetentionWorker`, every 6 h, battery not low (08 §3.5): PCM parts covered by a manifest, trash after 24 h,
 * acked audio once DONE or 24 h after its verified receipt (T5.5), shift logs (location) 12 h after the
 * shift ended, 30-day tombstones. 6 h rather than daily, so a 24 h window doesn't stretch to nearly 48 h.
 */
class RetentionWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (!CaptureSdk.isConfigured) return Result.success()
        return if (CaptureSdk.runRetention() != null) Result.success() else Result.retry()
    }
}

/**
 * The periodic work of 08 §3.5's table: `sweep` 15 min (`KEEP`) and `retention` 6 h (`UPDATE`, so an install
 * scheduled at the old 24 h period picks up the new one without losing its place).
 */
object MaintenanceWork {
    const val SWEEP = "sweep"
    const val RETENTION = "retention"

    fun schedule(context: Context, wm: WorkManager = WorkManager.getInstance(context)) {
        wm.enqueueUniquePeriodicWork(SWEEP, ExistingPeriodicWorkPolicy.KEEP, PeriodicWorkRequestBuilder<SweepWorker>(15, TimeUnit.MINUTES).build())
        wm.enqueueUniquePeriodicWork(
            RETENTION, ExistingPeriodicWorkPolicy.UPDATE,
            PeriodicWorkRequestBuilder<RetentionWorker>(6, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
                .build(),
        )
    }
}
