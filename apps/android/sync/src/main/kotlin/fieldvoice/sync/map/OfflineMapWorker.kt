package fieldvoice.sync.map

import android.content.Context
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

/** Where [OfflineMapWorker] finds the map store; the SDK sets it at start. */
object OfflineMapWorkers {
    @Volatile var repo: (() -> OfflineMapRepository)? = null
}

/**
 * Offline map syncs (T8.3): `fv-map` once the phone is online (at start, on a `patrol_zone` server event, after a
 * reconnect), and `fv-map-wifi` once it is on an unmetered network when the basemap or assets wait for one.
 */
class OfflineMapScheduler(private val workManager: () -> WorkManager) {
    fun kick() {
        workManager().enqueueUniqueWork(NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request(NetworkType.CONNECTED))
    }

    fun whenOnWifi() {
        workManager().enqueueUniqueWork(WIFI_NAME, ExistingWorkPolicy.KEEP, request(NetworkType.UNMETERED))
    }

    companion object {
        const val NAME = "fv-map"
        const val WIFI_NAME = "fv-map-wifi"
        const val BACKOFF_S = 120L

        fun forContext(context: Context) = OfflineMapScheduler { WorkManager.getInstance(context.applicationContext) }

        fun request(network: NetworkType): OneTimeWorkRequest = OneTimeWorkRequestBuilder<OfflineMapWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(network).setRequiresStorageNotLow(true).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_S, TimeUnit.SECONDS)
            .build()
    }
}

class OfflineMapWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val repo = OfflineMapWorkers.repo?.invoke() ?: return Result.retry()
        return when (val r = repo.sync()) {
            is OfflineMapSync.Synced -> {
                if (r.map.waiting == Waiting.WIFI) OfflineMapScheduler.forContext(applicationContext).whenOnWifi()
                Result.success()
            }
            is OfflineMapSync.Failed -> if (r.failure.retryable) Result.retry() else Result.success()
        }
    }
}
