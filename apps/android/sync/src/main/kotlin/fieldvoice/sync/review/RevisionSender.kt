package fieldvoice.sync.review

import fieldvoice.core.model.review.Report
import fieldvoice.core.model.review.ReviewItem
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.storage.db.OutboxStatus
import fieldvoice.storage.db.ReportEntity
import fieldvoice.storage.db.RevisionOutboxEntity
import fieldvoice.storage.db.SessionRepository
import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.ApiResult
import fieldvoice.sync.api.ConfirmationRequest
import fieldvoice.sync.api.Problem
import fieldvoice.sync.api.ReadClient
import fieldvoice.sync.api.RevisionRequest
import fieldvoice.sync.api.reportEtag
import fieldvoice.sync.result.ResultFetcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.JsonObject

/** What one [RevisionSender.sendAll] did. */
data class OutboxRun(
    val outcome: Outcome,
    val acked: Int = 0,
    val rebased: Int = 0,
    /** Revisions that became CONFLICT in this run (the user is told once per run). */
    val conflicts: Int = 0,
    val failed: Int = 0,
) {
    sealed interface Outcome {
        /** Nothing more can be sent now: sent, failed for good, or waiting behind a conflict. */
        data object Drained : Outcome

        /** Transient: run again after [afterMs] (`Retry-After`), or with the worker's backoff when null. */
        data class Retry(val afterMs: Long?, val reason: String) : Outcome

        /** No read credential, or it was refused: wait for sign-in. Nothing is lost. */
        data object WaitForSignIn : Outcome
    }
}

/**
 * Sends the revision outbox (08 §6.5, T4.5). Holds the **read** client (12 R5), like the result fetch:
 * the capture service only writes rows.
 *
 * - FIFO per report: the oldest unsent revision first; a CONFLICT stops that report's queue until the
 *   user settles it, while other reports go on.
 * - Every request carries `If-Match` (the version the revision was made on, moved past the phone's own
 *   revisions already applied) and the revision id as `Idempotency-Key`, so a resend after a crash or a
 *   lost answer is a replay, never a second change.
 * - 412 `version_conflict` → [RebaseRule]: rebase and resend, ack when the report already has it, or
 *   CONFLICT with the server's report for the user. The base compared against is the phone's copy when
 *   it is at the version sent; otherwise nothing can be compared and it is a conflict.
 * - 409 and other refusals (403, 404, 422…) fail that revision for good; the next fetch shows the
 *   server's state. Network, 5xx, 429 → stop and retry the run; 401 → wait for sign-in.
 */
class RevisionSender(
    private val repo: SessionRepository,
    private val client: () -> ReadClient?,
    private val log: (String) -> Unit = {},
    private val nowUtcMs: () -> Long = System::currentTimeMillis,
) {
    private class Stop(val outcome: OutboxRun.Outcome) : Exception(null, null, false, false)

    // Counts of the current run ([sendAll] runs one at a time: the worker is unique work).
    private var acked = 0
    private var rebased = 0
    private var conflicts = 0
    private var failed = 0

    suspend fun sendAll(): OutboxRun {
        acked = 0; rebased = 0; conflicts = 0; failed = 0
        val reports = repo.pendingRevisions().map { it.reportId }.distinct()
        if (reports.isEmpty()) return run(OutboxRun.Outcome.Drained)
        val api = client() ?: return run(OutboxRun.Outcome.WaitForSignIn)
        return try {
            reports.forEach { sendReport(api, it) }
            run(OutboxRun.Outcome.Drained)
        } catch (s: Stop) {
            run(s.outcome)
        }
    }

    private fun run(o: OutboxRun.Outcome) = OutboxRun(o, acked, rebased, conflicts, failed)

    private suspend fun sendReport(api: ReadClient, rid: String) {
        val rebases = HashMap<String, Int>()
        while (true) {
            val all = repo.revisionsFor(rid)
            if (all.any { it.status == OutboxStatus.CONFLICT }) return
            val row = all.firstOrNull { it.status == OutboxStatus.PENDING || it.status == OutboxStatus.SENDING } ?: return
            val ifMatch = ownVersion(row.baseVersion, all)
            repo.revisionSending(row.id)
            when (val r = send(api, row, ifMatch)) {
                is Sent.Ok -> {
                    repo.revisionAcked(row.id, r.version, r.report?.let { serverCopy(it) })
                    acked++
                }
                is Sent.Failed -> failed(row, ifMatch, r.failure, rebases)
                Sent.Settled -> Unit
            }
        }
    }

    private sealed interface Sent {
        data class Ok(val version: Int, val report: Report?) : Sent
        data class Failed(val failure: ApiFailure) : Sent

        /** Settled without a request (a row the phone can't send): go on with the next one. */
        data object Settled : Sent
    }

    private suspend fun send(api: ReadClient, row: RevisionOutboxEntity, ifMatch: Int): Sent {
        val etag = reportEtag(ifMatch)
        return when (row.kind) {
            in OutboxKind.CONFIRMATIONS -> {
                val req = decode(row) { FieldVoiceJson.decodeFromString(ConfirmationRequest.serializer(), it) } ?: return Sent.Settled
                when (val r = runInterruptible(Dispatchers.IO) { api.confirmReport(row.reportId, etag, req, row.id) }) {
                    is ApiResult.Ok -> Sent.Ok(r.value.version, r.value)
                    is ApiFailure -> Sent.Failed(r)
                }
            }
            in OutboxKind.REVISE -> {
                val req = decode(row) { FieldVoiceJson.decodeFromString(RevisionRequest.serializer(), it) } ?: return Sent.Settled
                when (val r = runInterruptible(Dispatchers.IO) { api.reviseReport(row.reportId, etag, req, row.id) }) {
                    is ApiResult.Ok -> Sent.Ok(r.value.version, null)
                    is ApiFailure -> Sent.Failed(r)
                }
            }
            else -> {
                fail(row, "no endpoint for kind ${row.kind}")
                Sent.Settled
            }
        }
    }

    /** [row]'s payload, or null after failing it (a bug: the phone wrote what it can't read). */
    private suspend fun <T : Any> decode(row: RevisionOutboxEntity, parse: (String) -> T): T? =
        runCatching { parse(row.payloadJson) }.getOrElse {
            fail(row, "unreadable ${row.kind} payload: ${it.message}")
            null
        }

    private suspend fun failed(row: RevisionOutboxEntity, ifMatch: Int, f: ApiFailure, rebases: MutableMap<String, Int>) {
        when (f) {
            ApiFailure.NoCredential, is ApiFailure.AuthRequired -> {
                repo.revisionRetryLater(row.id, "sign-in required")
                throw Stop(OutboxRun.Outcome.WaitForSignIn)
            }
            is ApiFailure.Network -> retryLater(row, null, "network: ${f.cause.javaClass.simpleName}")
            is ApiFailure.BadResponse -> {
                // A 2xx we can't read: the server applied it. Ack without a newer version; the next fetch has it.
                log("revision ${row.id}: bug: unreadable ${f.status}: ${f.message}")
                repo.revisionAcked(row.id, ifMatch, null)
                acked++
            }
            is ApiFailure.Http -> when {
                f.status == 412 && f.problem?.code == "version_conflict" -> versionConflict(row, ifMatch, f.problem, rebases)
                f.retryable -> retryLater(row, f.retryAfterSeconds?.let { it * 1000 }, "http ${f.status}")
                else -> fail(row, "http ${f.status} ${f.problem?.code.orEmpty()}".trim())
            }
        }
    }

    private suspend fun versionConflict(row: RevisionOutboxEntity, ifMatch: Int, p: Problem, rebases: MutableMap<String, Int>) {
        val theirs = p.report?.let { j -> runCatching { FieldVoiceJson.decodeFromJsonElement(Report.serializer(), j) }.getOrNull() }
        if (theirs == null || theirs.id != row.reportId) {
            log("revision ${row.id}: bug: 412 without the current report")
            retryLater(row, BAD_RESPONSE_RETRY_MS, "412 without the current report")
        }
        val stored = repo.report(row.reportId)
        val base = stored?.takeIf { it.version == ifMatch }?.let { item(it)?.report }
        when (val d = RebaseRule.decide(row.kind, row.payloadJson, base, theirs)) {
            RebaseRule.Decision.Rebase -> {
                val n = (rebases[row.id] ?: 0) + 1
                rebases[row.id] = n
                if (n > MAX_REBASES_PER_RUN) retryLater(row, null, "the report keeps changing")
                val copy = serverCopy(theirs) ?: return fail(row, "the report is gone from the phone")
                repo.revisionRebased(row.reportId, row.baseVersion, copy)
                rebased++
            }
            RebaseRule.Decision.AlreadyApplied -> {
                repo.revisionAcked(row.id, theirs.version, serverCopy(theirs))
                acked++
            }
            is RebaseRule.Decision.Conflict -> {
                log("revision ${row.id} (${row.kind}): conflict on ${d.keys}")
                repo.revisionConflict(row.id, (p.report as JsonObject).toString())
                conflicts++
            }
        }
    }

    private suspend fun retryLater(row: RevisionOutboxEntity, afterMs: Long?, reason: String): Nothing {
        repo.revisionRetryLater(row.id, reason)
        throw Stop(OutboxRun.Outcome.Retry(afterMs, reason))
    }

    /**
     * Fails [row] for good. A refused confirm or discard also takes back the outcome the phone showed
     * when the worker decided: the report returns to the server's last state (the stored copy).
     */
    private suspend fun fail(row: RevisionOutboxEntity, reason: String) {
        log("revision ${row.id} (${row.kind}) failed: $reason")
        val reopen = if (row.kind in OutboxKind.CONFIRMATIONS) repo.report(row.reportId)?.let { item(it)?.report }?.let { serverCopy(it) } else null
        repo.revisionFailed(row.id, reason, reopen)
        failed++
    }

    /** The server's [r] as the phone's row: the stored transcript and answer kept (a report response has neither). */
    private suspend fun serverCopy(r: Report): ReportEntity? {
        val stored = repo.report(r.id) ?: return null
        val item = item(stored)
        return ResultFetcher.entity(ReviewItem(r, item?.transcript, item?.answer), stored.sessionId, nowUtcMs())
    }

    private fun item(e: ReportEntity): ReviewItem? =
        runCatching { FieldVoiceJson.decodeFromString(ReviewItem.serializer(), e.payloadJson) }.getOrNull()

    companion object {
        /** A report that changes under every resend: give up for this run (the next one starts fresh). */
        const val MAX_REBASES_PER_RUN = 3

        /** A 412 we can't read: the server holds the report, so ask again much later. */
        const val BAD_RESPONSE_RETRY_MS = 15 * 60_000L

        /**
         * The version [base] has become through the phone's own revisions already applied (ACKED rows of
         * the report, each from its base to its result). Revisions made together on one copy share a base;
         * each one after the first goes on top of the one before.
         */
        fun ownVersion(base: Int, rows: List<RevisionOutboxEntity>): Int {
            var v = base
            while (true) {
                val next = rows.firstOrNull { it.status == OutboxStatus.ACKED && it.baseVersion == v && (it.resultVersion ?: v) > v }
                    ?: return v
                v = next.resultVersion!!
            }
        }
    }
}
