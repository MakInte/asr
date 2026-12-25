package fieldvoice.sync.auth

import fieldvoice.core.security.ServerContact
import fieldvoice.sync.api.ReadClient
import fieldvoice.sync.api.UploadClient
import fieldvoice.sync.trust.RevocationWatch
import fieldvoice.sync.trust.WipeOrder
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
 * Records a 2xx answer to a request that carried a credential as server contact (10 §6.6): the server
 * accepted this device, so it isn't revoked, and the read gate's offline lock starts over. A request
 * without `Authorization` (the attestation challenge) or any error proves nothing and isn't counted.
 * The answer's `Date` is passed along, so the contact is stamped with the server's clock, not the phone's.
 */
internal class ContactObserver(private val contact: ServerContact, private val nowUtcMs: () -> Long) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val response = chain.proceed(chain.request())
        if (response.isSuccessful && response.request.header("Authorization") != null) contact.record(response.headers.getDate("Date")?.time, nowUtcMs())
        return response
    }
}

/**
 * Builds the API clients with their slots wired in. Each client gets its own OkHttp client (sharing [base]'s
 * pool and dispatcher) whose authenticator refreshes only that client's slot. The capture process should
 * be handed [upload] alone (R6). [contact], when given, hears every accepted authenticated call (T5.6).
 * [wipes], when given, hears a revoked device's wipe order on any refused call (T8.19).
 *
 * Redirects are never followed, whatever [base] says: a 3xx would replay the request (its body, and its
 * DPoP proof, which OkHttp doesn't strip across hosts) to wherever `Location` points. A 3xx reaches the
 * caller as `ApiFailure.Http`, not retryable.
 */
class ApiClients(
    config: AuthConfig,
    private val base: OkHttpClient,
    private val auth: AuthManager,
    private val contact: ServerContact? = null,
    private val nowUtcMs: () -> Long = System::currentTimeMillis,
    private val wipes: ((WipeOrder) -> Unit)? = null,
) {
    private fun client(slot: TokenSlot): OkHttpClient = base.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .authenticator(SlotAuthenticator(auth, slot))
        .addNetworkInterceptor(ConstraintObserver(auth.constraint))
        .apply { contact?.let { addNetworkInterceptor(ContactObserver(it, nowUtcMs)) } }
        .apply { wipes?.let { addNetworkInterceptor(RevocationWatch(it)) } }
        .build()

    val upload: UploadClient = UploadClient(config.apiBaseUrl, client(TokenSlot.UPLOAD), auth.tokenSource(TokenSlot.UPLOAD))
    val read: ReadClient = ReadClient(config.apiBaseUrl, client(TokenSlot.READ), auth.tokenSource(TokenSlot.READ))
}
