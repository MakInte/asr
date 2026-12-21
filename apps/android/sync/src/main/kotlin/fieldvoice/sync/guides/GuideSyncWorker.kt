package fieldvoice.sync.guides

import android.content.Context
import android.net.ConnectivityManager
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/** Where [GuideSyncWorker] finds the guide store; the SDK sets it at start. */
object GuideWorkers {
    @Volatile var repo: (() -> GuideRepository)? = null
}

/**
 * Guide syncs (T6.18): `fv-guides` once the phone is online (at start, on a `guide` server event, after a
 * reconnect), and `fv-guides-wifi` once it is on an unmetered network when large files are waiting.
 */
class GuideSyncScheduler(private val workManager: () -> WorkManager) {
    fun kick() {
        workManager().enqueueUniqueWork(NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request(NetworkType.CONNECTED))
    }

    fun whenOnWifi() {
        workManager().enqueueUniqueWork(WIFI_NAME, ExistingWorkPolicy.KEEP, request(NetworkType.UNMETERED))
    }

    companion object {
        const val NAME = "fv-guides"
        const val WIFI_NAME = "fv-guides-wifi"
        const val BACKOFF_S = 60L

        fun forContext(context: Context) = GuideSyncScheduler { WorkManager.getInstance(context.applicationContext) }

        fun request(network: NetworkType): OneTimeWorkRequest = OneTimeWorkRequestBuilder<GuideSyncWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(network).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_S, TimeUnit.SECONDS)
            .build()

        /** Whether the active network is unmetered (Wi-Fi, Ethernet): large guides download only then. */
        fun unmetered(context: Context): Boolean {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
            return cm.activeNetwork != null && !cm.isActiveNetworkMetered
        }
    }
}

class GuideSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val repo = GuideWorkers.repo?.invoke() ?: return Result.retry()
        return when (val r = repo.sync()) {
            is GuideSync.Synced -> {
                if (r.waitingForWifi > 0) GuideSyncScheduler.forContext(applicationContext).whenOnWifi()
                Result.success()
            }
            is GuideSync.Failed -> if (r.failure.retryable) Result.retry() else Result.success()
        }
    }
}
