package fieldvoice.sync.auth

import android.content.Context
import android.content.Intent
import android.net.Uri
import net.openid.appauth.AuthorizationException
import net.openid.appauth.AuthorizationRequest
import net.openid.appauth.AuthorizationResponse
import net.openid.appauth.AuthorizationService
import net.openid.appauth.AuthorizationServiceConfiguration
import net.openid.appauth.CodeVerifierUtil
import net.openid.appauth.ResponseTypeValues
import java.io.Closeable

/**
 * The browser half of sign-in, through AppAuth (10 §6.1, RFC 8252): a Custom Tab, never a WebView;
 * authorization code with PKCE S256 (verifier set explicitly, 10 §6.1 note) and `state`, which AppAuth
 * checks on the redirect. The code exchange is *not* done by AppAuth but by [TokenEndpoint] over OkHttp,
 * so all token requests share one path (DPoP later).
 *
 * The redirect `fieldvoice://oauth2redirect` is caught by AppAuth's `RedirectUriReceiverActivity`, declared
 * in the app manifest for exactly that scheme and host. 10 §6.1 wants a verified https App Link for the
 * pilot; that needs a hosted `assetlinks.json` and is left for M5 with DPoP.
 */
class AppAuthBrowser(context: Context, private val config: AuthConfig) : Closeable {
    private val service = AuthorizationService(context)
    private val serviceConfig = AuthorizationServiceConfiguration(
        Uri.parse(config.endpoints.authorization.toString()),
        Uri.parse(config.endpoints.token.toString()),
    )

    /**
     * The intent to launch (with `startActivityForResult`/ActivityResult) for [step]. [loginHint] fills in the
     * username on the sign-in page, e.g. a storm guest's account just made (T6.35).
     */
    fun intent(step: SignInFlow.Step.Browser, loginHint: String? = null): Intent {
        val request = AuthorizationRequest.Builder(serviceConfig, config.clientId, ResponseTypeValues.CODE, Uri.parse(config.redirectUri))
            .setScope(step.slot.scope)
            .setCodeVerifier(CodeVerifierUtil.generateRandomCodeVerifier())
            .apply { if (step.silent) setPrompt(AuthorizationRequest.Prompt.NONE) }
            .apply { if (!step.silent) loginHint?.let(::setLoginHint) }
            .apply { step.action?.let { setAdditionalParameters(mapOf(KC_ACTION to it)) } }
            .build()
        return service.getAuthorizationRequestIntent(request)
    }

    /** Reads the activity result [data] AppAuth returned for the intent from [intent]. */
    fun result(data: Intent?): BrowserResult {
        if (data == null) return BrowserResult.Cancelled
        AuthorizationResponse.fromIntent(data)?.let { r ->
            val code = r.authorizationCode ?: return BrowserResult.Error("no_code")
            val verifier = r.request.codeVerifier ?: return BrowserResult.Error("no_verifier")
            return BrowserResult.Code(code, verifier, config.redirectUri, r.additionalParameters[KC_ACTION_STATUS])
        }
        val e = AuthorizationException.fromIntent(data) ?: return BrowserResult.Cancelled
        if (e == AuthorizationException.GeneralErrors.USER_CANCELED_AUTH_FLOW) return BrowserResult.Cancelled
        return BrowserResult.Error(e.error ?: "authorization_error", e.errorDescription)
    }

    override fun close() = service.dispose()

    private companion object {
        /** Keycloak's application-initiated action parameter, and the status it adds to the redirect. */
        const val KC_ACTION = "kc_action"
        const val KC_ACTION_STATUS = "kc_action_status"
    }
}
