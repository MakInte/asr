package fieldvoice.app.fieldcrew.auth

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import fieldvoice.app.fieldcrew.R
import fieldvoice.capture.sdk.CaptureSdk
import fieldvoice.sync.api.GuestAccount
import fieldvoice.sync.auth.AppAuthBrowser
import fieldvoice.sync.auth.AuthState
import fieldvoice.sync.auth.BrowserResult
import fieldvoice.sync.auth.PasskeySupport
import fieldvoice.sync.auth.SignInFlow
import fieldvoice.sync.auth.TokenSlot
import fieldvoice.sync.connect.CurrentConnection
import fieldvoice.sync.connect.InvalidServerAddress
import fieldvoice.sync.connect.ProbeResult
import fieldvoice.sync.connect.ServerConnection
import fieldvoice.sync.mutualaid.GuestEnrolment
import fieldvoice.ui.security.SecureScreen
import fieldvoice.ui.theme.FieldVoiceContrast
import fieldvoice.ui.theme.FieldVoiceTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Connecting to the server, sign-in and "Sign in again" (T2.5). Without a server ([Connections]) it shows
 * the connect step first. Then it drives [SignInFlow]: a Custom Tab per slot through AppAuth, then device
 * registration; the probe, token and registration calls run off the main thread. Not exported: it is
 * opened by the app's own screen and by the notice's PendingIntent.
 */
class SignInActivity : ComponentActivity() {
    private val ui = mutableStateOf<SignInUi>(SignInUi.Idle)
    private val connectUi = mutableStateOf<ConnectUi?>(null)
    private val address = mutableStateOf("")
    private val current = mutableStateOf<CurrentConnection?>(null)
    private val authGraph = mutableStateOf<AuthGraph?>(null)
    private var browser: AppAuthBrowser? = null
    private var flow: SignInFlow? = null

    private val passkeys by lazy { PasskeyOffer(this) }

    /** A storm guest account just made (T6.35); kept across rotation (not saved state: it holds the password). */
    private val guest by viewModels<GuestHolder>()

    /** The browser step in flight; kept across recreation so its result is fed to the right slot. */
    private var pending: SignInFlow.Step.Browser? = null

    private val launcher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val step = pending ?: return@registerForActivityResult
        val flow = flow ?: return@registerForActivityResult
        pending = null
        val result: BrowserResult = browser?.result(res.data) ?: return@registerForActivityResult
        run(offering = step.action != null) { flow.onBrowserResult(step, result) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Account screen: no screenshots, recording or Recents thumbnail (SEC-12, T2.10).
        SecureScreen.apply(this)
        pending = savedInstanceState?.getString(KEY_SLOT)?.let {
            SignInFlow.Step.Browser(TokenSlot.valueOf(it), savedInstanceState.getBoolean(KEY_SILENT), savedInstanceState.getString(KEY_ACTION))
        }
        address.value = savedInstanceState?.getString(KEY_ADDRESS).orEmpty()
        connected()
        if (guest.account != null) ui.value = SignInUi.GuestReady()
        setContent {
            // The app's look: the worker's high-contrast setting (kept by MainActivity), else the system's dark mode.
            val high = remember { getSharedPreferences(UI_PREFS, MODE_PRIVATE).getBoolean(PREF_HIGH_CONTRAST, false) }
            val contrast = when {
                high -> FieldVoiceContrast.HIGH
                isSystemInDarkTheme() -> FieldVoiceContrast.DARK
                else -> FieldVoiceContrast.LIGHT
            }
            FieldVoiceTheme(contrast) {
                val connecting = connectUi.value
                val c = current.value
                val state = ui.value
                if (state is SignInUi.OfferPasskey) {
                    PasskeyOfferScreen(
                        state = state,
                        onSetUp = { flow?.let { f -> run { f.passkeySetup() } } },
                        onNotNow = {
                            subject()?.let(passkeys::declined)
                            finish()
                        },
                        onKeepPassword = {
                            subject()?.let(passkeys::unavailable)
                            finish()
                        },
                    )
                } else if (state is SignInUi.GuestCode && c != null) {
                    GuestCodeScreen(state = state, onSubmit = ::enrolGuest, onBack = { ui.value = SignInUi.Idle })
                } else if (state is SignInUi.GuestReady && c != null && guest.account != null) {
                    GuestReadyScreen(guest.account!!, error = state.error, onSignIn = { flow?.let { f -> run { f.start() } } })
                } else if (connecting != null || c == null) {
                    ConnectScreen(
                        address = address.value,
                        onAddress = { address.value = it },
                        state = connecting ?: ConnectUi.Editing(),
                        onConnect = ::connect,
                        onCodeMatches = { confirm(it.connection, it.sha256) },
                        onCodeDiffers = { connectUi.value = ConnectUi.CodeDiffers },
                        onClose = ::finish,
                        wiped = remember { DeviceWipe.wipedAt(this) != null },
                    )
                } else {
                    SignInScreen(
                        state = ui.value,
                        server = c.connection.displayName,
                        managed = c.managed,
                        onSignIn = { flow?.let { f -> run { f.start() } } },
                        onChangeServer = if (c.changeable) ({ connectUi.value = ConnectUi.Editing() }) else null,
                        onClose = ::finish,
                        expired = authGraph.value?.auth?.state?.collectAsState()?.value is AuthState.SignInRequired,
                        passkey = remember { subject()?.let(passkeys::hasPasskey) == true },
                        onGuest = { ui.value = SignInUi.GuestCode() },
                    )
                }
            }
        }
    }

    /** Builds the sign-in wiring for the server in force, if there is one. */
    private fun connected() {
        browser?.close()
        val c = Connections.current(this)
        val graph = c?.let { AuthGraph.get(this) }
        authGraph.value = graph
        current.value = c
        browser = graph?.let { AppAuthBrowser(this, it.config) }
        flow = graph?.signInFlow()
        if (c != null && address.value.isEmpty()) address.value = c.connection.displayName
    }

    private fun connect() {
        val connection = try {
            Connections.parse(address.value)
        } catch (e: InvalidServerAddress) {
            connectUi.value = ConnectUi.Editing(e.message)
            return
        }
        probe(connection) { r ->
            if (r is ProbeResult.UnknownCertificate) ConnectUi.ConfirmCode(connection, r.sha256) else null
        }
    }

    /** The person compared the code: keep the server with that certificate pinned, if it answers as one. */
    private fun confirm(connection: ServerConnection, sha256: String) =
        probe(connection.copy(anchorSha256 = sha256)) { null }

    private fun probe(connection: ServerConnection, onUnknown: (ProbeResult) -> ConnectUi?) {
        connectUi.value = ConnectUi.Checking
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) { Connections.probe(connection) }
            connectUi.value = when (r) {
                ProbeResult.Reachable -> {
                    withContext(Dispatchers.IO) { Connections.save(this@SignInActivity, connection) }
                    connected()
                    ui.value = SignInUi.Idle
                    null
                }
                is ProbeResult.UnknownCertificate -> onUnknown(r) ?: ConnectUi.Editing(getString(R.string.connect_pin_mismatch))
                is ProbeResult.PinMismatch -> ConnectUi.Editing(getString(R.string.connect_pin_mismatch))
                is ProbeResult.NotAppliance -> ConnectUi.Editing(getString(R.string.connect_not_appliance))
                is ProbeResult.Unreachable -> ConnectUi.Editing(getString(R.string.connect_unreachable))
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_ADDRESS, address.value)
        pending?.let {
            outState.putString(KEY_SLOT, it.slot.name)
            outState.putBoolean(KEY_SILENT, it.silent)
            outState.putString(KEY_ACTION, it.action)
        }
    }

    override fun onDestroy() {
        browser?.close()
        super.onDestroy()
    }

    /** Redeems a mutual-aid code off the main thread (T6.35); no sign-in needed. */
    private fun enrolGuest(code: String, name: String, company: String, email: String) {
        val read = authGraph.value?.clients?.read ?: return
        ui.value = SignInUi.GuestCode(working = true)
        lifecycleScope.launch {
            val out = withContext(Dispatchers.IO) { GuestEnrolment(read::enrolGuest).redeem(code, name, company, email) }
            ui.value = when (out) {
                is GuestEnrolment.Outcome.Enrolled -> {
                    guest.account = out.account
                    SignInUi.GuestReady()
                }
                is GuestEnrolment.Outcome.Refused -> SignInUi.GuestCode(error = out.reason)
            }
        }
    }

    private fun subject(): String? = authGraph.value?.auth?.subject()

    /** Runs one blocking flow call off the main thread, then acts on the step it returns. */
    /** [offering]: the call belongs to the fingerprint offer, so its errors show there. */
    private fun run(offering: Boolean = ui.value is SignInUi.OfferPasskey, call: () -> SignInFlow.Step) {
        ui.value = if (offering) {
            (ui.value as? SignInUi.OfferPasskey)?.copy(working = true, error = null) ?: SignInUi.OfferPasskey(working = true)
        } else SignInUi.Working
        lifecycleScope.launch {
            val step = withContext(Dispatchers.IO) { call() }
            when (step) {
                is SignInFlow.Step.Browser -> {
                    pending = step
                    browser?.let { launcher.launch(it.intent(step, loginHint = guest.account?.username)) }
                }
                is SignInFlow.Step.Done -> {
                    SignInNotifier.cancel(this@SignInActivity)
                    // Held uploads (no credential, or recorded before registration) can go now (T2.6).
                    CaptureSdk.onCredentialsChanged()
                    setResult(RESULT_OK)
                    // Signed in: the one-time password is spent (Keycloak made them change it).
                    val wasGuest = guest.account != null
                    guest.account = null
                    // Then offer fingerprint sign-in (T6.8), once per person until they choose; not to a
                    // storm guest, whose account ends within days, nor where the phone has nowhere to keep a
                    // passkey (T8.8: the password is the sign-in, a passkey only an extra).
                    if (!wasGuest && passkeys.shouldOffer(step.subject) && PasskeySupport.maybe(this@SignInActivity)) {
                        ui.value = SignInUi.OfferPasskey()
                    } else {
                        ui.value = SignInUi.Done
                        finish()
                    }
                }
                is SignInFlow.Step.PasskeyDone -> if (step.registered) {
                    subject()?.let(passkeys::setUp)
                    ui.value = SignInUi.Done
                    finish()
                } else {
                    // Cancelled, or the phone had nowhere to keep it (T8.8): say so, and let the person try
                    // again or keep the password. Leaving the screen asks again at the next sign-in.
                    ui.value = SignInUi.OfferPasskey(didNotKeep = true)
                }
                is SignInFlow.Step.Failed -> ui.value = when {
                    offering -> SignInUi.OfferPasskey(error = step.message, didNotKeep = (ui.value as? SignInUi.OfferPasskey)?.didNotKeep == true)
                    guest.account != null -> SignInUi.GuestReady(error = step.message)
                    else -> SignInUi.Failed(step.message, step.canRetry)
                }
            }
        }
    }

    private companion object {
        const val KEY_SLOT = "fv.signin.slot"
        const val KEY_SILENT = "fv.signin.silent"
        const val KEY_ACTION = "fv.signin.action"
        const val KEY_ADDRESS = "fv.connect.address"

        /** MainActivity's UI preferences: read here only for the high-contrast setting. */
        const val UI_PREFS = "field_crew_ui"
        const val PREF_HIGH_CONTRAST = "high_contrast"
    }
}

/** Holds a new guest account across configuration changes, in memory only (T6.35). */
class GuestHolder : ViewModel() {
    var account: GuestAccount? = null
}
