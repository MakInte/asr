package fieldvoice.sync.result

import fieldvoice.core.model.review.ProcessingState
import fieldvoice.core.model.review.Report
import fieldvoice.core.model.review.ReviewBundle
import fieldvoice.core.model.review.ReviewItem
import fieldvoice.core.model.review.ReviewPolicy
import fieldvoice.core.model.review.ReviewState
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.core.telemetry.MetricAttr
import fieldvoice.core.telemetry.Metrics
import fieldvoice.core.telemetry.PhoneMetric
import fieldvoice.storage.db.CheckState
import fieldvoice.storage.db.ReportEntity
import fieldvoice.storage.db.ReportStatus
import fieldvoice.storage.db.SessionRepository
import fieldvoice.storage.db.StoredResult
import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.ApiResult
import fieldvoice.sync.api.ReadClient
import fieldvoice.sync.check.CheckFetch
import fieldvoice.sync.check.CheckFetcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

/** What one [ResultFetcher.fetchOnce] did, for its worker to act on. */
sealed interface FetchOutcome {
    /**
     * The result is stored. [needReview] are the reports seen for the first time that wait for the worker;
     * [newCheck]: an urgent report's transcript now waits for the scouter's check too (T7.6).
     */
    data class Stored(val result: StoredResult, val needReview: List<String>, val newCheck: Boolean = false) : FetchOutcome

    /**
     * The server is still working on it: ask again after [pollAfterMs] (the bundle's `poll_after_s`).
     * [newCheck]: it waits for the scouter's check (stage `verify`), whose transcript was just stored (T7.6).
     */
    data class NotReady(val pollAfterMs: Long, val newCheck: Boolean = false) : FetchOutcome

    /** Transient: try again after [afterMs] (`Retry-After`), or with the worker's backoff when null. */
    data class Retry(val afterMs: Long?, val reason: String) : FetchOutcome

    /** No read credential, or it was refused: wait for sign-in (the fetch stays possible). */
    data object WaitForSignIn : FetchOutcome

    /** Nothing to fetch: no such Session here, it is past review, or the server refuses or failed it. */
    data class Gone(val reason: String) : FetchOutcome
}

/**
 * Fetches a Session's review bundle (`GET /sessions/{sid}/result`) and stores it in Room (08 §3.5
 * `FetchResultWorker`, T4.2). Idempotent: a refetch after a push stores only newer report versions.
 *
 * Holds the **read** client (12 R5): the user's own reports. The capture service never sees it; only the
 * fetch and push-token workers do.
 *
 * The phone keeps one report per Session. A bundle with more (none in the contract's fixtures) keeps the
 * first and logs the rest. A not-ready bundle may list an urgent placeholder (09 §4.7): it is not stored,
 * since the phone already knows its own hazard; the processed result replaces it on the server.
 */
class ResultFetcher(
    private val repo: SessionRepository,
    private val client: () -> ReadClient?,
    private val log: (String) -> Unit = {},
    private val nowUtcMs: () -> Long = System::currentTimeMillis,
    /** The phone's metrics (T5.18): end of speech → the result stored here, once per Session. */
    private val metrics: Metrics = Metrics.NONE,
    /** The transcript check (Rscribe T7.6); null leaves checks to the server's timeout. */
    private val checks: CheckFetcher? = null,
) {
    suspend fun fetchOnce(sid: String): FetchOutcome {
        val row = repo.get(sid) ?: return FetchOutcome.Gone("no such Session on the phone")
        if (row.status !in SessionRepository.FETCHABLE) return FetchOutcome.Gone("Session is ${row.status}")
        val api = client() ?: return FetchOutcome.WaitForSignIn
        return when (val r = runInterruptible(Dispatchers.IO) { api.getSessionResult(sid) }) {
            is ApiResult.Ok -> received(sid, r.value, urgentHint = row.urgentHint)
            is ApiFailure -> failed(sid, r)
        }
    }

    private suspend fun received(sid: String, bundle: ReviewBundle, urgentHint: Boolean): FetchOutcome {
        if (bundle.session.id != sid) return FetchOutcome.Retry(BAD_RESPONSE_RETRY_MS, "result for ${bundle.session.id}, asked for $sid")
        return when (bundle.session.state) {
            ProcessingState.PROCESSED -> store(sid, bundle, urgentHint).also { if (it is FetchOutcome.Stored && it.result.resultReady) latency(sid) }
            ProcessingState.FAILED -> FetchOutcome.Gone("the server failed to process it").also { log("$sid: processing failed on the server") }
            else -> {
                val poll = ((bundle.session.pollAfterS ?: DEFAULT_POLL_S).coerceAtLeast(1)) * 1000L
                val check = if (bundle.session.stage == STAGE_VERIFY) checks?.fetch(sid) else null
                FetchOutcome.NotReady(poll, newCheck = check == CheckFetch.NEW)
            }
        }
    }

    private suspend fun store(sid: String, bundle: ReviewBundle, urgentHint: Boolean): FetchOutcome {
        if (bundle.reports.size > 1) log("$sid: ${bundle.reports.size} reports; the phone keeps the first")
        val report = bundle.reports.firstOrNull()
        val entity = report?.let { entity(ReviewItem(it, bundle.transcript, bundle.answer), sid, nowUtcMs()) }
        val stored = repo.storeResult(sid, listOfNotNull(entity), urgentServer = report?.urgent == true && !urgentHint)
        val needReview = if (entity != null && entity.status == ReportStatus.NEEDS_REVIEW && entity.reportId in stored.newReports) listOf(entity.reportId) else emptyList()
        return FetchOutcome.Stored(stored, needReview, newCheck = check(sid, report?.urgent == true) == CheckFetch.NEW)
    }

    /**
     * The check once the report is here (T7.6). An urgent report is made before its check: fetch its
     * transcript once, to be checked afterwards. Otherwise a check still waiting on the phone was
     * overtaken (the server's wait ran out): it expires, and the scouter corrects the report instead.
     */
    private suspend fun check(sid: String, urgent: Boolean): CheckFetch? {
        val checks = checks ?: return null
        val row = runCatching { repo.check(sid) }.getOrNull()
        return when {
            row == null -> if (urgent) checks.fetch(sid) else null
            row.state == CheckState.AWAITING && row.dueUtcMs != null -> {
                repo.checkExpired(sid, "the report was made before the check")
                CheckFetch.CLOSED
            }
            else -> null
        }
    }

    /** 07 §7: end of speech (the manifest's, as the server computes it) → the result on the phone. */
    private suspend fun latency(sid: String) {
        val row = repo.get(sid) ?: return
        val end = row.speechEndUtcMs ?: return
        runCatching {
            metrics.record(PhoneMetric.SPEECH_END_TO_REPORT, (nowUtcMs() - end).toDouble(), mapOf(MetricAttr.URGENT to row.urgentHint))
        }.onFailure { log("$sid: recording the latency failed: $it") }
    }

    private fun failed(sid: String, f: ApiFailure): FetchOutcome = when (f) {
        ApiFailure.NoCredential, is ApiFailure.AuthRequired -> FetchOutcome.WaitForSignIn
        is ApiFailure.Network -> FetchOutcome.Retry(null, "network: ${f.cause.javaClass.simpleName}")
        is ApiFailure.BadResponse -> FetchOutcome.Retry(BAD_RESPONSE_RETRY_MS, "bad response ${f.status}: ${f.message}").also { log("$sid: bug: ${it.reason}") }
        is ApiFailure.Http -> when {
            f.retryable -> FetchOutcome.Retry(f.retryAfterSeconds?.let { it * 1000 }, "http ${f.status}")
            // 403 (another user's Session, an upload-only token), 404 (unknown), 410: nothing to fetch.
            f.status == 403 || f.status == 404 || f.status == 410 -> FetchOutcome.Gone("http ${f.status} ${f.problem?.code.orEmpty()}")
            else -> FetchOutcome.Gone("bug: http ${f.status} ${f.problem?.code.orEmpty()}").also { log("$sid: ${it.reason}") }
        }
    }

    companion object {
        /** The Session waits for its scouter's check (Rscribe T7.5). */
        const val STAGE_VERIFY = "verify"

        /** The server's `poll_after_s` when it sends none (08 §3.5: 20 s). */
        const val DEFAULT_POLL_S = 20

        /** A 2xx we can't read: the server holds the data, so ask again much later (as the uploader does). */
        const val BAD_RESPONSE_RETRY_MS = 15 * 60_000L

        /**
         * The phone's status for a fetched report (08 §3.2). Machine drafts and pending ones wait for the
         * worker, whatever the policy (T4.3 decides how: implicit, explicit, ask a slot, screen only, answer).
         */
        /** The Room row for [item] of Session [sid], its status from the server's review state. */
        fun entity(item: ReviewItem, sid: String, fetchedUtcMs: Long): ReportEntity = item.report.let {
            ReportEntity(
                reportId = it.id, sessionId = sid, version = it.version, reportType = it.type, status = status(it),
                severity = it.severity, urgent = it.urgent,
                reviewPolicy = FieldVoiceJson.encodeToString(ReviewPolicy.serializer(), it.reviewPolicy),
                payloadJson = FieldVoiceJson.encodeToString(ReviewItem.serializer(), item),
                fetchedUtcMs = fetchedUtcMs,
            )
        }

        fun status(r: Report): ReportStatus = when (r.reviewState) {
            ReviewState.MACHINE_DRAFT, ReviewState.PENDING_REVIEW -> ReportStatus.NEEDS_REVIEW
            ReviewState.CONFIRMED, ReviewState.AUTO_ACCEPTED -> ReportStatus.CONFIRMED
            ReviewState.WITHDRAWN -> ReportStatus.DISCARDED
        }
    }
}
