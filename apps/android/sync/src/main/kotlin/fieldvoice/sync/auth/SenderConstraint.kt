package fieldvoice.sync.auth

import okhttp3.HttpUrl
import okhttp3.Request

/**
 * How a token is presented, at the token endpoint and on API calls. Today: plain bearer tokens. M5 (12
 * open question 1) adds DPoP (RFC 9449) with the device key: a `DPoP` proof header on every token request
 * (so Keycloak binds both slots' refresh and access tokens to `cnf.jkt`) and `Authorization: DPoP <at>`
 * plus a proof over method, URL and the token hash on every API call. Everything that sends a token goes
 * through this interface, so that change is one new implementation and no new call sites.
 */
interface SenderConstraint {
    /** Extra headers for a request to the token or revocation endpoint (RFC 9449 §5). */
    fun tokenRequestHeaders(method: String, url: HttpUrl): Map<String, String> = emptyMap()

    /** [request] with [accessToken] attached. */
    fun authorize(request: Request, accessToken: String): Request

    /** The access token [request] carries, or null. The 401 handler uses it to tell a stale token from a fresh one. */
    fun presentedToken(request: Request): String?

    object Bearer : SenderConstraint {
        override fun authorize(request: Request, accessToken: String): Request =
            request.newBuilder().header("Authorization", "Bearer $accessToken").build()

        override fun presentedToken(request: Request): String? =
            request.header("Authorization")?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }?.substring(7)?.trim()
    }
}
