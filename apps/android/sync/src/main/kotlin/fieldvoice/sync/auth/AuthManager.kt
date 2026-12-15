package fieldvoice.sync.auth

import fieldvoice.core.security.SecretStore
import fieldvoice.sync.api.TokenSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Request
import java.io.IOException
import java.util.Base64

/** Whether the phone holds usable credentials (08 §10 `AuthSession.state`). */
sealed interface AuthState {
    /** Never signed in, or signed out. */
    data object SignedOut : AuthState

    /** Both slots hold a grant for [subject] (Keycloak `sub`). */
    data class SignedIn(val subject: String) : AuthState

    /**
     * [slot]'s grant is gone (refresh refused, 401 after refresh, unreadable store): show "Sign in again"
     * (08 §3.5). The other slot keeps working, so an expired read grant doesn't stop queued uploads.
     */
    data class SignInRequired(val slot: TokenSlot, val subject: String?, val reason: String) : AuthState
}

/** Outcome of storing a slot's first grant after the browser step. */
sealed interface SignInOutcome {
    data class Stored(val subject: String) : SignInOutcome
    data class Failed(val reason: String, val retryable: Boolean) : SignInOutcome
}

/**
 * The two token slots (12 R5) and their refresh (08 §10 `TokenProvider`/`TokenRefresher`).
 *
 * - Refresh tokens live only in [store] (encrypted by K_wrap in `security-impl`), one entry per slot, and
 *   are replaced on every refresh (Keycloak rotates them and refuses reuse).
 * - Access tokens live only in RAM, refreshed when within [skewMs] of expiry.
 * - A refused refresh (`invalid_grant` …) or a 401 that a fresh token doesn't fix clears that slot and
 *   moves [state] to [AuthState.SignInRequired]; [onSignInRequired] posts the notice.
 *
 * Thread-safe; blocking (network on the refresh path). One lock per slot, so a read refresh never waits
 * for an upload refresh, and concurrent callers of one slot share a single refresh.
 */
class AuthManager(
    private val store: SecretStore,
    private val endpoint: TokenEndpoint,
    /** How tokens are presented. Defaults to the token endpoint's, so DPoP is configured in one place. */
    val constraint: SenderConstraint = endpoint.constraint,
    private val clock: () -> Long = System::currentTimeMillis,
    private val skewMs: Long = 60_000,
    private val onSignInRequired: (AuthState.SignInRequired) -> Unit = {},
) {
    private class Access(val token: String, val expiresUtcMs: Long)

    private val locks = TokenSlot.entries.associateWith { Any() }
    private val access = mutableMapOf<TokenSlot, Access>()
    private val _state = MutableStateFlow(initialState())
    val state: StateFlow<AuthState> = _state.asStateFlow()

    /** Keycloak `sub` of the signed-in user, or null. */
    fun subject(): String? = TokenSlot.entries.firstNotNullOfOrNull { grant(it)?.subject }

    fun hasGrant(slot: TokenSlot): Boolean = grant(slot) != null

    /**
     * Exchanges the authorization code from the browser step for [slot]'s grant and stores it. Refuses a
     * grant whose scopes don't fit the slot, or whose user differs from the other slot's.
     */
    fun completeSignIn(slot: TokenSlot, code: String, codeVerifier: String, redirectUri: String): SignInOutcome =
        synchronized(lock(slot)) {
            when (val r = endpoint.exchangeCode(code, codeVerifier, redirectUri)) {
                is TokenResult.Unavailable -> SignInOutcome.Failed("server unreachable: ${r.cause.message}", retryable = true)
                is TokenResult.Rejected -> SignInOutcome.Failed("sign-in refused: ${r.error}", retryable = false)
                is TokenResult.Granted -> {
                    val t = r.response
                    val claims = Jwt.claims(t.accessToken) ?: return SignInOutcome.Failed("access token is not a JWT", false)
                    val subject = claims["sub"]?.jsonPrimitive?.contentOrNull ?: return SignInOutcome.Failed("token has no subject", false)
                    scopeProblem(slot, t, claims)?.let { return SignInOutcome.Failed(it, false) }
                    val other = TokenSlot.entries.filter { it != slot }.firstNotNullOfOrNull { grant(it)?.subject }
                    if (other != null && other != subject) {
                        return SignInOutcome.Failed("signed in as a different user than the other credential", false)
                    }
                    val refresh = t.refreshToken ?: return SignInOutcome.Failed("no refresh token granted", false)
                    try {
                        save(slot, StoredGrant(refresh, t.scope ?: slot.scope, subject, clock(), t.refreshExpiresIn?.let { clock() + it * 1000 }))
                    } catch (e: IOException) {
                        return SignInOutcome.Failed("could not store the credential: ${e.message}", true)
                    }
                    cache(slot, t)
                    _state.value = recomputeState()
                    SignInOutcome.Stored(subject)
                }
            }
        }

    /**
     * [slot]'s access token, refreshing it if it expires within [skewMs]. Null when the slot has no grant
     * (sign in again). Throws [IOException] when the token endpoint can't be reached (retry later).
     */
    @Throws(IOException::class)
    fun accessToken(slot: TokenSlot): String? = synchronized(lock(slot)) {
        access[slot]?.takeIf { it.expiresUtcMs - skewMs > clock() }?.let { return it.token }
        refreshLocked(slot)
    }

    /**
     * The API answered 401 to a request carrying [presented]. If that is still the cached token, refresh once
     * and return the new one; if another caller already refreshed, return that. Null: give up (the slot is
     * now [AuthState.SignInRequired], or the token endpoint is unreachable).
     */
    fun onUnauthorized(slot: TokenSlot, presented: String?): String? = synchronized(lock(slot)) {
        val cached = access[slot]
        if (cached != null && cached.token != presented) return cached.token
        access.remove(slot)
        try {
            refreshLocked(slot)
        } catch (_: IOException) {
            null
        }
    }

    /**
     * A freshly refreshed token was still refused with 401 (08 §3.5 → "Sign in again"). The stored grant is
     * kept: the refusal may be the server's (issuer or clock trouble), and a later successful call clears the
     * notice; a new sign-in replaces the grant anyway.
     */
    fun markRejected(slot: TokenSlot, reason: String) = synchronized(lock(slot)) {
        access.remove(slot)
        flag(AuthState.SignInRequired(slot, subject(), reason))
    }

    /** The slot as the HTTP clients see it ([fieldvoice.sync.api.UploadClient] gets only [TokenSlot.UPLOAD]). */
    fun tokenSource(slot: TokenSlot): TokenSource = object : TokenSource {
        override fun bearer(): String? = accessToken(slot)
        override fun authorize(request: Request, token: String): Request = constraint.authorize(request, token)
    }

    /**
     * Revokes both refresh tokens at the server when [revoke] (best effort, needs network), then forgets
     * both slots. Enrolment ids and Session data are the caller's (10 §4.5 sign-out order).
     */
    fun signOut(revoke: Boolean = true) {
        for (slot in TokenSlot.entries) synchronized(lock(slot)) {
            if (revoke) grant(slot)?.let { endpoint.revoke(it.refreshToken) }
            access.remove(slot)
            store.remove(slot.secretName)
        }
        _state.value = AuthState.SignedOut
    }

    // ---- internals (call with the slot's lock held) ------------------------------------------------

    private fun refreshLocked(slot: TokenSlot): String? {
        val g = grant(slot) ?: run {
            if (_state.value !is AuthState.SignInRequired && subject() != null) dropLocked(slot, "no stored credential")
            return null
        }
        return when (val r = endpoint.refresh(g.refreshToken, slot.scope)) {
            is TokenResult.Unavailable -> throw r.cause
            is TokenResult.Rejected -> {
                dropLocked(slot, "refresh refused: ${r.error}")
                null
            }
            is TokenResult.Granted -> {
                val t = r.response
                val claims = Jwt.claims(t.accessToken)
                val problem = if (claims == null) "access token is not a JWT" else scopeProblem(slot, t, claims)
                if (problem != null) {
                    dropLocked(slot, problem)
                    return null
                }
                // Keycloak rotates the refresh token; the old one is dead from now on, so store before use.
                t.refreshToken?.let { save(slot, g.copy(refreshToken = it, refreshExpiresUtcMs = t.refreshExpiresIn?.let { s -> clock() + s * 1000 })) }
                cache(slot, t)
                if (_state.value.let { it is AuthState.SignInRequired && it.slot == slot }) _state.value = recomputeState()
                t.accessToken
            }
        }
    }

    private fun dropLocked(slot: TokenSlot, reason: String) {
        val subject = subject()
        access.remove(slot)
        store.remove(slot.secretName)
        flag(AuthState.SignInRequired(slot, subject, reason))
    }

    private fun flag(s: AuthState.SignInRequired) {
        val before = _state.value
        _state.value = s
        if (before !is AuthState.SignInRequired || before.slot != s.slot) onSignInRequired(s)
    }

    private fun cache(slot: TokenSlot, t: TokenResponse) {
        access[slot] = Access(t.accessToken, clock() + (t.expiresIn ?: DEFAULT_EXPIRES_S) * 1000)
    }

    private fun scopeProblem(slot: TokenSlot, t: TokenResponse, claims: JsonObject): String? {
        val granted = (t.scope ?: claims["scope"]?.jsonPrimitive?.contentOrNull).orEmpty().split(' ').filter { it.isNotEmpty() }.toSet()
        val missing = slot.required - granted
        val extra = slot.forbidden intersect granted
        return when {
            missing.isNotEmpty() -> "the ${slot.name.lowercase()} credential lacks scope $missing"
            extra.isNotEmpty() -> "the ${slot.name.lowercase()} credential must not carry scope $extra"
            else -> null
        }
    }

    private fun lock(slot: TokenSlot) = locks.getValue(slot)

    private fun grant(slot: TokenSlot): StoredGrant? = try {
        store.get(slot.secretName)?.let { JSON.decodeFromString(StoredGrant.serializer(), it) }
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun save(slot: TokenSlot, g: StoredGrant) = store.put(slot.secretName, JSON.encodeToString(StoredGrant.serializer(), g))

    private fun initialState(): AuthState = recomputeState()

    private fun recomputeState(): AuthState {
        val grants = TokenSlot.entries.associateWith { grant(it) }
        val subject = grants.values.firstNotNullOfOrNull { it?.subject } ?: return AuthState.SignedOut
        val missing = grants.entries.firstOrNull { it.value == null }?.key
        return if (missing == null) AuthState.SignedIn(subject) else AuthState.SignInRequired(missing, subject, "no stored credential")
    }

    @Serializable
    internal data class StoredGrant(
        val refreshToken: String,
        val scope: String,
        val subject: String,
        val obtainedUtcMs: Long,
        val refreshExpiresUtcMs: Long? = null,
    )

    private companion object {
        const val DEFAULT_EXPIRES_S = 300L
        val JSON = Json { ignoreUnknownKeys = true }
    }
}

/** Reads (does not verify) a JWT's claims: the server verifies; the phone only needs `sub` and `scope`. */
internal object Jwt {
    fun claims(token: String): JsonObject? {
        val parts = token.split('.')
        if (parts.size != 3) return null
        return try {
            Json.parseToJsonElement(Base64.getUrlDecoder().decode(parts[1]).decodeToString()).jsonObject
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
