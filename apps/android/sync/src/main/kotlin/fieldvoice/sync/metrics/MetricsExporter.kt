package fieldvoice.sync.metrics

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
import fieldvoice.core.telemetry.MetricsResource
import fieldvoice.core.telemetry.OtlpMetrics
import fieldvoice.core.telemetry.Redactor
import fieldvoice.storage.db.MetricStore
import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.ApiResult
import fieldvoice.sync.api.UploadClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.util.concurrent.TimeUnit

/** What one [MetricsExporter.exportOnce] did. */
sealed interface ExportOutcome {
    /** Nothing left to send. [points] measurements went out (or were refused and dropped) this run. */
    data class Done(val points: Int) : ExportOutcome

    /** The API or collector is unreachable or down: keep everything and try again later. */
    data class Retry(val reason: String) : ExportOutcome

    /** No upload credential yet: the measurements wait. */
    data object WaitForSignIn : ExportOutcome
}

/**
 * Sends the stored measurements (T5.18) as OTLP/JSON batches to `POST /telemetry/metrics`, which checks them
 * and passes them to the collector. Uses the **upload** credential, like the rest of what the phone pushes.
 * A batch is deleted once the API takes it, or when it refuses it (a 4xx would refuse it again: a build
 * the server doesn't know, or a server older than the route); metrics never hold up anything else.
 */
class MetricsExporter(
    private val store: () -> MetricStore,
    private val client: () -> UploadClient?,
    private val resource: MetricsResource,
    private val redactor: Redactor,
    private val log: (String) -> Unit = {},
    private val batchSize: Int = BATCH,
) {
    suspend fun exportOnce(): ExportOutcome {
        val store = store()
        var sent = 0
        while (true) {
            val batch = store.oldest(batchSize)
            if (batch.isEmpty()) return ExportOutcome.Done(sent).also { if (sent > 0) log("sent $sent") }
            val api = client() ?: return ExportOutcome.WaitForSignIn
            val body = OtlpMetrics.encode(batch.map { it.second }, resource, redactor).toString()
            when (val r = runInterruptible(Dispatchers.IO) { api.postMetrics(body) }) {
                is ApiResult.Ok -> Unit
                ApiFailure.NoCredential, is ApiFailure.AuthRequired -> return ExportOutcome.WaitForSignIn
                is ApiFailure.Network -> return ExportOutcome.Retry("network: ${r.cause.javaClass.simpleName}")
                is ApiFailure.Http -> if (r.retryable) return ExportOutcome.Retry("http ${r.status}") else log("metrics refused: http ${r.status} ${r.problem?.code.orEmpty()}; ${batch.size} dropped")
                is ApiFailure.BadResponse -> log("metrics: bad response ${r.status}; ${batch.size} treated as sent")
            }
            store.remove(batch.map { it.first })
            sent += batch.size
        }
    }

    companion object {
        /** Points per request; each metric's points collapse to at most two data points (urgent or not). */
        const val BATCH = 500
    }
}

/** What [MetricsExportWorker] needs, registered by `CaptureSdk.configure` (as for the other workers). */
object MetricsWorkers {
    @Volatile var exporter: (() -> MetricsExporter)? = null
}

/**
 * Schedules the export: one unique work, `fv-metrics`, once the phone is online (CONNECTED), a short delay
 * after a measurement so several go in one request. Exponential backoff from 60 s.
 */
class MetricsExportScheduler(private val workManager: () -> WorkManager) {
    fun kick(delayMs: Long = DELAY_MS) {
        workManager().enqueueUniqueWork(NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request(delayMs))
    }

    companion object {
        const val NAME = "fv-metrics"
        const val DELAY_MS = 15_000L
        const val BACKOFF_S = 60L

        fun forContext(context: Context) = MetricsExportScheduler { WorkManager.getInstance(context.applicationContext) }

        fun request(delayMs: Long): OneTimeWorkRequest = OneTimeWorkRequestBuilder<MetricsExportWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_S, TimeUnit.SECONDS)
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .build()
    }
}

class MetricsExportWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val exporter = MetricsWorkers.exporter?.invoke() ?: return Result.retry()
        return when (exporter.exportOnce()) {
            is ExportOutcome.Done -> Result.success()
            is ExportOutcome.Retry, ExportOutcome.WaitForSignIn -> Result.retry()
        }
    }
}
