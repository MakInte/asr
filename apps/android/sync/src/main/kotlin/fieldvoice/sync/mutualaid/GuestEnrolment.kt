package fieldvoice.sync.mutualaid

import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.ApiResult
import fieldvoice.sync.api.GuestAccount
import fieldvoice.sync.api.GuestEnrolmentRequest

/**
 * A visiting (mutual-aid) worker redeems the code their host supervisor gave them for a storm guest account
 * (plan 14 T6.35). No sign-in is needed: the code is the credential. The server reads the code as typed
 * (case, spaces and dashes don't matter), so it is sent trimmed and nothing more.
 */
class GuestEnrolment(private val enrol: (GuestEnrolmentRequest) -> ApiResult<GuestAccount>) {

    sealed interface Outcome {
        data class Enrolled(val account: GuestAccount) : Outcome
        data class Refused(val reason: Reason) : Outcome
    }

    enum class Reason { MISSING, UNKNOWN_CODE, EXPIRED, REVOKED, USED_UP, STORM_CLOSED, INVALID, UNAVAILABLE, OFFLINE }

    fun redeem(code: String, name: String, company: String, email: String?): Outcome {
        val c = code.trim()
        val n = name.trim()
        val co = company.trim()
        if (c.isEmpty() || n.isEmpty() || co.isEmpty()) return Outcome.Refused(Reason.MISSING)
        val r = enrol(GuestEnrolmentRequest(c, n, co, email?.trim()?.takeIf { it.isNotEmpty() }))
        return if (r is ApiResult.Ok) Outcome.Enrolled(r.value) else Outcome.Refused(reason(r as ApiFailure))
    }

    companion object {
        fun reason(f: ApiFailure): Reason = when {
            f is ApiFailure.Network -> Reason.OFFLINE
            f !is ApiFailure.Http -> Reason.UNAVAILABLE
            else -> when (f.problem?.code) {
                "code_unknown" -> Reason.UNKNOWN_CODE
                "code_expired" -> Reason.EXPIRED
                "code_revoked" -> Reason.REVOKED
                "code_used_up" -> Reason.USED_UP
                "storm_closed" -> Reason.STORM_CLOSED
                else -> when {
                    f.status == 404 -> Reason.UNKNOWN_CODE
                    f.status == 400 || f.status == 422 -> Reason.INVALID
                    else -> Reason.UNAVAILABLE
                }
            }
        }
    }
}
