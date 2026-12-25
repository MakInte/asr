package fieldvoice.sync.auth

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

/**
 * The two credential slots (12 R5, R6). Each is its own OAuth grant with its own rotating refresh token,
 * so neither can be refreshed into the other:
 *
 * - [READ]: the user's interactive grant, `openid read organization`, an online Keycloak session (idle 7 d,
 *   absolute 30 d, 11 §3.3). Used by `ReadClient` in the app UI only.
 * - [UPLOAD]: `upload organization offline_access`, a Keycloak offline session (idle 30 d, absolute 90 d in
 *   the dev realm). Used by `UploadClient` in the capture process (R6). Its refresh token was minted without
 *   `read`, and Keycloak drops scopes a refresh asks for beyond the grant (checked against 26.8.2), so code
 *   holding it can never obtain a read token.
 *
 * [required] must be in the granted `scope`; [forbidden] must not be (a misconfigured realm that adds `read`
 * as a default scope would otherwise hand the uploader a read token).
 */
enum class TokenSlot(val scope: String, val required: Set<String>, val forbidden: Set<String>, val secretName: String) {
    READ("openid read organization", setOf("read"), emptySet(), "auth.read"),
    UPLOAD("upload organization offline_access", setOf("upload"), setOf("read"), "auth.upload"),
}

/** OIDC endpoints of the realm. */
data class OidcEndpoints(
    val authorization: HttpUrl,
    val token: HttpUrl,
    val revocation: HttpUrl,
    val endSession: HttpUrl,
) {
    companion object {
        /** Keycloak's fixed layout under the issuer (`…/realms/<realm>`); avoids a discovery round trip at startup. */
        fun keycloak(issuer: HttpUrl): OidcEndpoints {
            fun ep(name: String) = issuer.newBuilder().addPathSegments("protocol/openid-connect/$name").build()
            return OidcEndpoints(ep("auth"), ep("token"), ep("revoke"), ep("logout"))
        }
    }
}

/**
 * Where the phone signs in and which API it talks to. On an appliance and on the dev stack (`deploy/`) both
 * come from one public origin: issuer `<origin>/auth/realms/fieldvoice`, API `<origin>/api/v1/`.
 */
data class AuthConfig(
    val issuer: HttpUrl,
    val apiBaseUrl: HttpUrl,
    val clientId: String = "fieldvoice-android",
    val redirectUri: String = REDIRECT_URI,
    val endpoints: OidcEndpoints = OidcEndpoints.keycloak(issuer),
) {
    companion object {
        /** Registered on the realm's `fieldvoice-android` client and on AppAuth's redirect activity (app manifest). */
        const val REDIRECT_URI = "fieldvoice://oauth2redirect"

        fun forDevStack(publicOrigin: String): AuthConfig = forOrigin(publicOrigin.toHttpUrl())

        fun forOrigin(origin: HttpUrl): AuthConfig {
            val o = origin.toString().trimEnd('/')
            return AuthConfig(issuer = "$o/auth/realms/fieldvoice".toHttpUrl(), apiBaseUrl = "$o/api/v1/".toHttpUrl())
        }
    }
}
