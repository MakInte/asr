package fieldvoice.sync.auth

/** What the browser step (AppAuth's Custom Tab) gave back. */
sealed interface BrowserResult {
    /** [actionStatus]: Keycloak's `kc_action_status` (`success`, `cancelled`, `error`) when the request named an action. */
    data class Code(val code: String, val codeVerifier: String, val redirectUri: String, val actionStatus: String? = null) : BrowserResult

    /** An OAuth error from the redirect (`login_required` …) or AppAuth (state mismatch, no browser). */
    data class Error(val error: String, val description: String? = null) : BrowserResult

    data object Cancelled : BrowserResult
}

/**
 * Sign-in as a sequence the screen drives (T2.5). Pure Kotlin so it is JVM-tested; the screen only
 * launches the browser and runs these blocking calls off the main thread.
 *
 * 0. The device key, made with the server's attestation challenge if it doesn't exist yet (T5.3).
 * 1. Read slot, interactive: the user types their password in the Custom Tab.
 * 2. Upload slot with `prompt=none`: the browser's Keycloak session cookie from step 1 answers at once, so
 *    the tab just flashes. If it can't (`login_required` …), the same step runs again interactively.
 * 3. Device registration with the read slot.
 *
 * "Sign in again" runs only the slots that need it: an expired read grant doesn't touch a working upload
 * grant, so queued uploads never wait for the user.
 *
 * Fingerprint sign-in (T6.8) is a passkey in Keycloak, not a credential on the phone: [passkeySetup] opens
 * Keycloak's own passkey registration (an application-initiated action, `kc_action`) on the session the
 * sign-in just left in the browser. From then on, when the read grant runs out, Keycloak's sign-in page
 * offers the passkey and the phone asks for the fingerprint or screen lock instead of the password.
 * It is only ever an extra (T8.8): the password always signs in, and a phone that can't keep a passkey (no
 * passkey manager, which on most phones means no Google account) is told so and keeps the password.
 */
class SignInFlow(private val auth: AuthManager, private val enrolment: DeviceEnrolment) {

    sealed interface Step {
        /** Launch the browser for [slot]; [silent] = `prompt=none`; [action] = Keycloak's `kc_action`. */
        data class Browser(val slot: TokenSlot, val silent: Boolean, val action: String? = null) : Step

        data class Done(val subject: String, val deviceId: String) : Step

        data class Failed(val message: String, val canRetry: Boolean) : Step

        /**
         * The passkey step came back; [registered] is false when the person cancelled it in the browser.
         * [failed]: Keycloak reported an error (`kc_action_status=error`), e.g. the phone had nowhere to keep it.
         */
        data class PasskeyDone(val registered: Boolean, val failed: Boolean = false) : Step
    }

    /**
     * The browser step that adds a passkey to the account. It asks for the read slot, so the code it brings
     * back replaces the read grant with one from the same person (AuthManager refuses another subject).
     */
    fun passkeySetup(): Step.Browser = Step.Browser(TokenSlot.READ, silent = false, action = REGISTER_PASSKEY)

    /** The first step. Blocking: it may fetch the attestation challenge, or enrol (all grants present). */
    fun start(): Step {
        enrolment.ensureKey()?.let { return failed(it) }
        return next(firstInteractive = true)
    }

    /** Feed the browser's answer for [step]; returns the next step. Blocking (token and enrol calls). */
    fun onBrowserResult(step: Step.Browser, result: BrowserResult): Step =
        if (step.action != null) onActionResult(step, result) else when (result) {
            BrowserResult.Cancelled -> Step.Failed("Sign-in was cancelled.", canRetry = true)
            is BrowserResult.Error ->
                if (step.silent && result.error in NEEDS_INTERACTION) Step.Browser(step.slot, silent = false)
                else Step.Failed("Sign-in failed: ${result.description ?: result.error}", canRetry = true)
            is BrowserResult.Code -> when (val o = auth.completeSignIn(step.slot, result.code, result.codeVerifier, result.redirectUri)) {
                is SignInOutcome.Failed -> Step.Failed(o.reason, o.retryable)
                is SignInOutcome.Stored -> next(firstInteractive = false)
            }
        }

    private fun onActionResult(step: Step.Browser, result: BrowserResult): Step = when (result) {
        BrowserResult.Cancelled -> Step.PasskeyDone(registered = false)
        is BrowserResult.Error -> Step.Failed("Fingerprint sign-in wasn't set up: ${result.description ?: result.error}", canRetry = true)
        is BrowserResult.Code -> when (val o = auth.completeSignIn(step.slot, result.code, result.codeVerifier, result.redirectUri)) {
            is SignInOutcome.Failed -> Step.Failed(o.reason, o.retryable)
            is SignInOutcome.Stored -> Step.PasskeyDone(registered = result.actionStatus == "success", failed = result.actionStatus == "error")
        }
    }

    private fun next(firstInteractive: Boolean): Step {
        val flagged = (auth.state.value as? AuthState.SignInRequired)?.slot
        val needed = TokenSlot.entries.filter { !auth.hasGrant(it) || it == flagged }
        // Slots are signed in in enum order (READ first): the first browser step of a run is interactive,
        // the ones after it ride on the session cookie it left.
        needed.firstOrNull()?.let { return Step.Browser(it, silent = !firstInteractive) }
        val subject = auth.subject() ?: return Step.Failed("No credential stored.", canRetry = true)
        if (enrolment.deviceId() != null && enrolment.enrolledSubject() == subject) {
            return Step.Done(subject, enrolment.deviceId()!!)
        }
        return when (val e = enrolment.enrol(subject)) {
            is EnrolResult.Enrolled -> Step.Done(subject, e.deviceId)
            else -> failed(e)
        }
    }

    private fun failed(e: EnrolResult): Step.Failed = when (e) {
        is EnrolResult.Retry -> Step.Failed("Couldn't register this phone (${e.reason}). Try again.", canRetry = true)
        is EnrolResult.Refused -> Step.Failed(refusal(e), canRetry = false)
        is EnrolResult.Enrolled -> error("not a failure")
    }

    private fun refusal(e: EnrolResult.Refused) = when (e.code) {
        "device_not_owned" -> "This phone is registered to another user. Ask your admin to reset it."
        "device_revoked" -> "This phone was removed by your admin. Reinstall the app to register it again."
        DeviceEnrolment.ATTESTATION_FAILED ->
            "This phone didn't pass the security check (${e.reason}). Ask your admin to allow install ${enrolment.installId()}."
        else -> "Couldn't register this phone: ${e.reason}"
    }

    companion object {
        /** Keycloak's required action that registers a passkey (WebAuthn, resident key, user verification). */
        const val REGISTER_PASSKEY = "webauthn-register-passwordless"

        /** OIDC Core §3.1.2.6: `prompt=none` couldn't complete without the user. */
        private val NEEDS_INTERACTION = setOf("login_required", "interaction_required", "consent_required", "account_selection_required")
    }
}
