package fieldvoice.sync.upload

import java.math.BigInteger
import java.security.MessageDigest

/**
 * An urgent Session's lead-in (SEC-29, hazard fast path): the trail around the hint, sent right after the
 * open so the server can place the fault before the Session is sealed. It goes up as a trail batch whose id
 * the server recognises as this Session's, so it is report-attached even when the org's
 * `shift_trail_upload` is off (`schemas/openapi.yaml` putTrailBatch; server: `devices.lead_batch_id`).
 */
object LeadIn {
    /** How far before the start the server looks for the placeholder's fix (`report_store.FIX_MAX_AGE_NS`). */
    const val BEFORE_NS = 10 * 60 * 1_000_000_000L
    /** And after it. */
    const val AFTER_NS = 60 * 1_000_000_000L

    private const val CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

    /** The Session id's first 10 characters (its ULID time), then the first 80 bits of
     *  SHA-256("fv-trail-lead:" + id) in Crockford base32: a ULID that no Session has. */
    fun batchId(sessionId: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest("fv-trail-lead:$sessionId".toByteArray(Charsets.UTF_8))
        val n = BigInteger(1, digest.copyOfRange(0, 10))
        val tail = (0 until 16).joinToString("") { i -> CROCKFORD[n.shiftRight(75 - 5 * i).toInt() and 31].toString() }
        return sessionId.take(10) + tail
    }
}
