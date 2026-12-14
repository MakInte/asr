package fieldvoice.sync.auth

import okhttp3.HttpUrl
import okhttp3.Request

/**
 * How a token is presented, at the token endpoint and on API calls. [Bearer]: plain bearer tokens. [Dpop]
 * (RFC 9449, 12 open question 1): a `DPoP` proof from the device key on every token request, so Keycloak
 * binds both slots' refresh and access tokens to `cnf.jkt`. Everything that sends a token goes through this
 * interface, so API-side DPoP (T5.2: `Authorization: DPoP <at>` plus a proof with `ath`) changes only
 * [Dpop.authorize].
 */
interface SenderConstraint {
    /**
     * Extra headers for a request to the token or revocation endpoint (RFC 9449 §5). [nonce] is the
     * server's last `DPoP-Nonce` (§8), if it asked for one.
     */
    fun tokenRequestHeaders(method: String, url: HttpUrl, nonce: String? = null): Map<String, String> = emptyMap()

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

    /**
     * DPoP at the token endpoint (T5.1): code exchange, refresh and revocation carry a proof signed by
     * [signer]. API calls still send the bound access token as a bearer token: the API ignores `cnf` until
     * T5.2 makes it check proofs.
     */
    class Dpop(val signer: DpopSigner) : SenderConstraint {
        override fun tokenRequestHeaders(method: String, url: HttpUrl, nonce: String?): Map<String, String> =
            mapOf("DPoP" to signer.proof(method, url, nonce))

        override fun authorize(request: Request, accessToken: String): Request = Bearer.authorize(request, accessToken)

        override fun presentedToken(request: Request): String? = Bearer.presentedToken(request)
    }
}
