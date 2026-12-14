package fieldvoice.sync.auth

import fieldvoice.sync.api.ReadClient
import fieldvoice.sync.api.UploadClient
import okhttp3.Authenticator
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route

/**
 * OkHttp's 401 hook for one slot (08 §3.5 retry table: "401 → refresh once, then AuthRequired"). On the
 * first 401 it asks [AuthManager.onUnauthorized] for a fresh token and retries once; a second 401 means the
 * grant itself is refused, so the slot is marked for "Sign in again" and the call returns
 * `ApiFailure.AuthRequired` with its work still queued.
 *
 * With DPoP (T5.2) a 401 `use_dpop_nonce` is not about the token: the call is re-signed with the nonce the
 * server just sent, once per call, and that retry doesn't count as the refresh.
 */
class SlotAuthenticator(private val auth: AuthManager, private val slot: TokenSlot) : Authenticator {
    private val constraint = auth.constraint

    override fun authenticate(route: Route?, response: Response): Request? {
        if (response.request.header("Authorization") == null) return null // not one of our calls
        constraint.onResponse(response)
        val earlier = generateSequence(response.priorResponse) { it.priorResponse }.toList()
        val presented = constraint.presentedToken(response.request)
        if (constraint.wantsNewProof(response)) {
            if (earlier.any(constraint::wantsNewProof)) return null // a second nonce challenge: give up
            return presented?.let { constraint.authorize(response.request, it) }
        }
        if (earlier.any { !constraint.wantsNewProof(it) }) {
            auth.markRejected(slot, "HTTP 401 after a token refresh")
            return null
        }
        val fresh = auth.onUnauthorized(slot, presented) ?: return null
        return constraint.authorize(response.request, fresh)
    }
}

/** Hands every API response to the [SenderConstraint] (the server's `DPoP-Nonce`). */
private class ConstraintObserver(private val constraint: SenderConstraint) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response =
        chain.proceed(chain.request()).also(constraint::onResponse)
}

/**
 * Builds the API clients with their slots wired in. Each client gets its own OkHttp client (sharing [base]'s
 * pool and dispatcher) whose authenticator refreshes only that client's slot. The capture process should
 * be handed [upload] alone (R6).
 */
class ApiClients(config: AuthConfig, base: OkHttpClient, auth: AuthManager) {
    val upload: UploadClient = UploadClient(
        config.apiBaseUrl,
        base.newBuilder().authenticator(SlotAuthenticator(auth, TokenSlot.UPLOAD))
            .addNetworkInterceptor(ConstraintObserver(auth.constraint)).build(),
        auth.tokenSource(TokenSlot.UPLOAD),
    )
    val read: ReadClient = ReadClient(
        config.apiBaseUrl,
        base.newBuilder().authenticator(SlotAuthenticator(auth, TokenSlot.READ))
            .addNetworkInterceptor(ConstraintObserver(auth.constraint)).build(),
        auth.tokenSource(TokenSlot.READ),
    )
}
