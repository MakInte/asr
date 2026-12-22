package fieldvoice.sync.mutualaid

import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.ApiResult
import fieldvoice.sync.api.GuestAccount
import fieldvoice.sync.api.GuestEnrolmentRequest
import fieldvoice.sync.api.Problem
import fieldvoice.sync.mutualaid.GuestEnrolment.Outcome
import fieldvoice.sync.mutualaid.GuestEnrolment.Reason
import org.junit.Test
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertNull

class GuestEnrolmentTest {
    private val account = GuestAccount("guest-abcd2345", "one-time", "acme", "u1", "2026-12-24T17:00:00Z", "s1", "t1")

    private fun http(status: Int, code: String?) =
        ApiFailure.Http(status, code?.let { Problem("about:blank", "no", status, it) })

    @Test
    fun `sends the form trimmed and returns the account`() {
        var sent: GuestEnrolmentRequest? = null
        val out = GuestEnrolment { sent = it; ApiResult.Ok(account, 201) }
            .redeem(" k7qm-2xpa \n", " Dana Reyes ", " Bluegrass Line Co. ", "  ")
        assertEquals(Outcome.Enrolled(account), out)
        assertEquals(GuestEnrolmentRequest("k7qm-2xpa", "Dana Reyes", "Bluegrass Line Co."), sent)
        assertNull(sent!!.email)
    }

    @Test
    fun `a blank field is refused before asking the server`() {
        var asked = false
        val out = GuestEnrolment { asked = true; ApiResult.Ok(account, 201) }.redeem("ABCD", "Dana", " ", null)
        assertEquals(Outcome.Refused(Reason.MISSING), out)
        assertEquals(false, asked)
    }

    @Test
    fun `the server's refusals map to reasons the worker can act on`() {
        val cases = mapOf(
            http(404, "code_unknown") to Reason.UNKNOWN_CODE,
            http(410, "code_expired") to Reason.EXPIRED,
            http(410, "code_revoked") to Reason.REVOKED,
            http(410, "code_used_up") to Reason.USED_UP,
            http(410, "storm_closed") to Reason.STORM_CLOSED,
            http(422, "validation_failed") to Reason.INVALID,
            http(503, "unavailable") to Reason.UNAVAILABLE,
            http(404, null) to Reason.UNKNOWN_CODE,
            ApiFailure.Network(IOException("no route")) to Reason.OFFLINE,
            ApiFailure.BadResponse(201, "bad json") to Reason.UNAVAILABLE,
        )
        cases.forEach { (f, want) ->
            assertEquals(Outcome.Refused(want), GuestEnrolment { f }.redeem("ABCD", "Dana", "Co", null), "for $f")
        }
    }

    @Test
    fun `the account never prints its password`() {
        assertEquals(false, account.toString().contains("one-time"))
    }
}
