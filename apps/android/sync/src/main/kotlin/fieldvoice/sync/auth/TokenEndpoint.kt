package fieldvoice.sync.auth

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/** A token endpoint answer (RFC 6749 §5.1). */
@Serializable
data class TokenResponse(
    @SerialName("access_token") val accessToken: String,
    @SerialName("token_type") val tokenType: String = "Bearer",
    @SerialName("expires_in") val expiresIn: Long? = null,
    @SerialName("refresh_token") val refreshToken: String? = null,
    @SerialName("refresh_expires_in") val refreshExpiresIn: Long? = null,
    val scope: String? = null,
)

sealed interface TokenResult {
    data class Granted(val response: TokenResponse) : TokenResult

    /**
     * The server refused the grant for good (`invalid_grant`: expired, revoked, reused; `invalid_client`,
     * `invalid_scope`…). Only a new sign-in helps.
     */
    data class Rejected(val error: String, val description: String?) : TokenResult

    /** Network failure, 5xx, 429 or an unreadable answer: keep the grant and try later. */
    data class Unavailable(val cause: IOException) : TokenResult
}

/**
 * Token and revocation requests over OkHttp (not AppAuth's `HttpURLConnection`), so DPoP proofs (T5.1) are
 * added in one place: [SenderConstraint.tokenRequestHeaders]. Keeps the server's `DPoP-Nonce` and retries
 * once on `use_dpop_nonce`. Public client: `client_id` in the body, no secret. Blocking.
 */
class TokenEndpoint(
    private val http: OkHttpClient,
    private val endpoints: OidcEndpoints,
    private val clientId: String,
    private val constraint: SenderConstraint = SenderConstraint.Bearer,
) {
    /** Authorization code + PKCE verifier → tokens (RFC 7636 §4.5). */
    fun exchangeCode(code: String, codeVerifier: String, redirectUri: String): TokenResult = post(
        endpoints.token,
        "grant_type" to "authorization_code", "code" to code, "code_verifier" to codeVerifier, "redirect_uri" to redirectUri,
    )

    /** Refresh, asking for [scope] (never more than the grant: Keycloak drops extra scopes). */
    fun refresh(refreshToken: String, scope: String): TokenResult =
        post(endpoints.token, "grant_type" to "refresh_token", "refresh_token" to refreshToken, "scope" to scope)

    /** RFC 7009 revocation of a refresh token; best effort (sign-out goes on locally either way). */
    fun revoke(refreshToken: String): Boolean = when (
        post(endpoints.revocation, "token" to refreshToken, "token_type_hint" to "refresh_token", expectTokens = false)
    ) {
        is TokenResult.Granted -> true
        else -> false
    }

    /** The authorization server's last `DPoP-Nonce` (RFC 9449 §8), sent with every later proof. */
    @Volatile private var nonce: String? = null

    private fun post(url: HttpUrl, vararg fields: Pair<String, String>, expectTokens: Boolean = true): TokenResult {
        val body = FormBody.Builder().add("client_id", clientId).apply { fields.forEach { (k, v) -> add(k, v) } }.build()
        var retriedForNonce = false
        while (true) {
            val request = Request.Builder().url(url).post(body).header("Accept", "application/json")
                .apply { constraint.tokenRequestHeaders("POST", url, nonce).forEach { (k, v) -> header(k, v) } }
                .build()
            val result = try {
                http.newCall(request).execute().use { r ->
                    r.header("DPoP-Nonce")?.let { nonce = it }
                    read(r.code, r.isSuccessful, r.body.string(), expectTokens)
                }
            } catch (e: IOException) {
                TokenResult.Unavailable(e)
            }
            // The server wants a fresh nonce in the proof (§8): it sent one with the error; retry once.
            if (result is TokenResult.Rejected && result.error == USE_DPOP_NONCE && !retriedForNonce && nonce != null) {
                retriedForNonce = true
                continue
            }
            return result
        }
    }

    private fun read(code: Int, ok: Boolean, text: String, expectTokens: Boolean): TokenResult = when {
        ok && !expectTokens -> TokenResult.Granted(TokenResponse(accessToken = ""))
        ok -> try {
            TokenResult.Granted(JSON.decodeFromString(TokenResponse.serializer(), text))
        } catch (e: IllegalArgumentException) {
            TokenResult.Unavailable(IOException("unreadable token response", e))
        }
        code == 429 || code >= 500 -> TokenResult.Unavailable(IOException("token endpoint HTTP $code"))
        else -> {
            val err = runCatching { JSON.decodeFromString(OAuthError.serializer(), text) }.getOrNull()
            TokenResult.Rejected(err?.error ?: "http_$code", err?.description)
        }
    }

    @Serializable
    private data class OAuthError(val error: String, @SerialName("error_description") val description: String? = null)

    private companion object {
        const val USE_DPOP_NONCE = "use_dpop_nonce"
        val JSON = Json { ignoreUnknownKeys = true }
    }
}
