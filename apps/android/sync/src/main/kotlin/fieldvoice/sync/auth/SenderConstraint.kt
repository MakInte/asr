package fieldvoice.sync.auth

import okhttp3.HttpUrl
import okhttp3.Request
import okhttp3.Response

/**
 * How a token is presented, at the token endpoint and on API calls. [Bearer]: plain bearer tokens. [Dpop]
 * (RFC 9449, 12 open question 1): a `DPoP` proof from the device key on every token request, so Keycloak
 * binds both slots' refresh and access tokens to `cnf.jkt` (T5.1), and `Authorization: DPoP <at>` plus a
 * proof with `ath` on every API call (T5.2). Everything that sends a token goes through this interface.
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

    /** Sees every API response (network level), to keep the server's `DPoP-Nonce`. */
    fun onResponse(response: Response) {}

    /**
     * True when [response] refuses only the proof and asks for the same call with a new one (RFC 9449 §8:
     * 401 `use_dpop_nonce`), not for a new token. [SlotAuthenticator] re-signs once instead of refreshing.
     */
    fun wantsNewProof(response: Response): Boolean = false

    object Bearer : SenderConstraint {
        override fun authorize(request: Request, accessToken: String): Request =
            request.newBuilder().header("Authorization", "Bearer $accessToken").build()

        override fun presentedToken(request: Request): String? =
            request.header("Authorization")?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }?.substring(7)?.trim()
    }

    /**
     * DPoP with the device key, at the token endpoint (T5.1) and on API calls (T5.2). One proof per request,
     * so per chunk PUT, each signed with the API's last nonce: only the first call after a quiet spell (or
     * after the nonce expires) costs a `use_dpop_nonce` round trip. The token endpoint keeps its own nonce
     * ([TokenEndpoint]); Keycloak and the API are different servers.
     */
    class Dpop(val signer: DpopSigner) : SenderConstraint {
        @Volatile
        var apiNonce: String? = null
            private set

        override fun tokenRequestHeaders(method: String, url: HttpUrl, nonce: String?): Map<String, String> =
            mapOf("DPoP" to signer.proof(method, url, nonce))

        override fun authorize(request: Request, accessToken: String): Request =
            request.newBuilder()
                .header("Authorization", "DPoP $accessToken")
                .header("DPoP", signer.proof(request.method, request.url, apiNonce, accessToken))
                .build()

        override fun presentedToken(request: Request): String? =
            request.header("Authorization")?.takeIf { it.startsWith("DPoP ", ignoreCase = true) }?.substring(5)?.trim()

        override fun onResponse(response: Response) {
            response.header("DPoP-Nonce")?.takeIf { it.isNotBlank() }?.let { apiNonce = it }
        }

        override fun wantsNewProof(response: Response): Boolean =
            response.code == 401 && response.header("DPoP-Nonce") != null &&
                response.headers("WWW-Authenticate").any {
                    it.startsWith("DPoP", ignoreCase = true) && it.contains("error=\"$USE_DPOP_NONCE\"")
                }
    }

    companion object {
        const val USE_DPOP_NONCE = "use_dpop_nonce"
    }
}
