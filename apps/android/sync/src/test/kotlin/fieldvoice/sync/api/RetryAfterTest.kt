package fieldvoice.sync.api

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Red team: a server's `Retry-After` is obeyed only inside [the normal backoff, 15 min]. */
class RetryAfterTest {
    private val backoff = 30_000L

    @Test fun `Retry-After 1 waits at least the normal backoff, which still doubles per throttled attempt`() {
        val s = RetryAfter.parseSeconds("1")!!
        assertEquals(1L, s)
        assertEquals(30_000L, RetryAfter.delayMs(s * 1000, backoff, attempt = 0))
        assertEquals(60_000L, RetryAfter.delayMs(s * 1000, backoff, attempt = 1))
        assertEquals(240_000L, RetryAfter.delayMs(s * 1000, backoff, attempt = 3))
        assertEquals(RetryAfter.MAX_MS, RetryAfter.delayMs(s * 1000, backoff, attempt = 50))
    }

    @Test fun `Retry-After 31536000 (a year) waits at most 15 minutes`() {
        val s = RetryAfter.parseSeconds("31536000")!!
        assertEquals(15 * 60L, s)
        assertEquals(15 * 60_000L, RetryAfter.delayMs(s * 1000, backoff, attempt = 0))
        assertEquals(15 * 60_000L, RetryAfter.delayMs(31_536_000_000L, backoff, attempt = 0))
    }

    @Test fun `a delay inside the bounds is obeyed`() {
        assertEquals(90_000L, RetryAfter.delayMs(90_000, backoff, attempt = 0))
    }

    @Test fun `anything that is not delta-seconds is ignored`() {
        assertNull(RetryAfter.parseSeconds(null))
        assertNull(RetryAfter.parseSeconds("-1"))
        assertNull(RetryAfter.parseSeconds("soon"))
        assertNull(RetryAfter.parseSeconds("Wed, 21 Oct 2015 07:28:00 GMT"))
        assertEquals(0L, RetryAfter.parseSeconds(" 0 "))
    }
}
