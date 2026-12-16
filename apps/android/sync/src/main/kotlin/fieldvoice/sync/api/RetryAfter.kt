package fieldvoice.sync.api

/**
 * Bounds on a server's `Retry-After`. A hostile or broken server (or anything on the path) could send
 * `Retry-After: 1` to make the phone hammer it, or `Retry-After: 31536000` to park every upload for a
 * year. The phone obeys the header only inside [the worker's normal backoff, 15 min], and a throttled
 * answer counts as an attempt, so the backoff still grows and attempt limits still apply.
 */
object RetryAfter {
    const val MAX_SECONDS = 15 * 60L
    const val MAX_MS = MAX_SECONDS * 1000

    /** A delta-seconds `Retry-After`, at most [MAX_SECONDS]. Null when absent, negative or not a number (an HTTP date). */
    fun parseSeconds(header: String?): Long? =
        header?.trim()?.toLongOrNull()?.takeIf { it >= 0 }?.coerceAtMost(MAX_SECONDS)

    /**
     * The delay before the next try after a throttled answer: the server's [serverMs], but at least the
     * worker's backoff for [attempt] (0-based, `backoffMs * 2^attempt`) and at most [MAX_MS].
     */
    fun delayMs(serverMs: Long, backoffMs: Long, attempt: Int): Long {
        val floor = (backoffMs shl attempt.coerceIn(0, 20)).coerceAtMost(MAX_MS)
        return maxOf(serverMs, floor).coerceIn(backoffMs.coerceAtMost(MAX_MS), MAX_MS)
    }
}
