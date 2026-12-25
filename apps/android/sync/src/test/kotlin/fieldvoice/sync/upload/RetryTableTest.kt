package fieldvoice.sync.upload

import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.Problem
import org.junit.Test
import java.io.IOException
import kotlin.test.assertEquals

/** The 08 §3.5 retry classification, row by row. */
class RetryTableTest {
    private fun http(status: Int, code: String = "x", retryAfter: Long? = null) =
        ApiFailure.Http(status, Problem("about:blank", code, status, code), retryAfter)

    @Test fun `every row of the retry table`() {
        val rows: List<Triple<UploadStep, ApiFailure, RetryDecision>> = listOf(
            Triple(UploadStep.CHUNK, ApiFailure.Network(IOException("reset")), RetryDecision.Retry(null)),
            Triple(UploadStep.CHUNK, http(503), RetryDecision.Retry(null)),
            Triple(UploadStep.CHUNK, http(500), RetryDecision.Retry(null)),
            Triple(UploadStep.FINALIZE, http(429, retryAfter = 30), RetryDecision.Retry(30_000)),
            Triple(UploadStep.OPEN, http(408), RetryDecision.Retry(null)),
            Triple(UploadStep.OPEN, http(503, retryAfter = 5), RetryDecision.Retry(5_000)),
            Triple(UploadStep.CHUNK, ApiFailure.AuthRequired(null), RetryDecision.SignIn),
            Triple(UploadStep.OPEN, ApiFailure.NoCredential, RetryDecision.SignIn),
            Triple(UploadStep.CHUNK, http(409, "chunk_digest_mismatch"), RetryDecision.Fail("409 chunk_digest_mismatch on CHUNK", bugAlarm = true)),
            Triple(UploadStep.FINALIZE, http(409, "session_conflict"), RetryDecision.Fail("409 session_conflict on FINALIZE", bugAlarm = true)),
            Triple(UploadStep.OPEN, http(403, "device_not_owned"), RetryDecision.Fail("403 device_not_owned on OPEN", bugAlarm = false)),
            Triple(UploadStep.CHUNK, http(410, "gone"), RetryDecision.Fail("410 gone on CHUNK", bugAlarm = false)),
            Triple(UploadStep.CHUNK, http(413, "too_large"), RetryDecision.Fail("413 on CHUNK", bugAlarm = true)),
            Triple(UploadStep.CHUNK, http(404, "not_found"), RetryDecision.Reopen),
            Triple(UploadStep.EVENTS, http(404, "not_found"), RetryDecision.Reopen),
            Triple(UploadStep.OPEN, http(404, "not_found"), RetryDecision.Fail("404 not_found on OPEN", bugAlarm = true)),
            Triple(UploadStep.CHUNK, http(422, "digest_mismatch"), RetryDecision.Fail("422 digest_mismatch on CHUNK", bugAlarm = true)),
            Triple(UploadStep.CHUNK, http(415, "unsupported"), RetryDecision.Fail("415 unsupported on CHUNK", bugAlarm = true)),
            Triple(UploadStep.CHUNK, ApiFailure.BadResponse(201, "bad"), RetryDecision.Retry(RetryTable.BAD_RESPONSE_RETRY_MS)),
        )
        for ((step, failure, want) in rows) assertEquals(want, RetryTable.decide(step, failure), "$step $failure")
    }
}
