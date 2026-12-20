package fieldvoice.app.fieldcrew.auth

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.lifecycleScope
import fieldvoice.app.fieldcrew.R
import fieldvoice.capture.sdk.CaptureSdk
import fieldvoice.sync.auth.AppAuthBrowser
import fieldvoice.sync.auth.BrowserResult
import fieldvoice.sync.auth.SignInFlow
import fieldvoice.sync.auth.TokenSlot
import fieldvoice.sync.connect.CurrentConnection
import fieldvoice.sync.connect.InvalidServerAddress
import fieldvoice.sync.connect.ProbeResult
import fieldvoice.sync.connect.ServerConnection
import fieldvoice.ui.security.SecureScreen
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
    private var browser: AppAuthBrowser? = null
    private var flow: SignInFlow? = null

    /** The browser step in flight; kept across recreation so its result is fed to the right slot. */
    private var pending: SignInFlow.Step.Browser? = null

    private val launcher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val step = pending ?: return@registerForActivityResult
        val flow = flow ?: return@registerForActivityResult
        pending = null
        val result: BrowserResult = browser?.result(res.data) ?: return@registerForActivityResult
        run { flow.onBrowserResult(step, result) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Account screen: no screenshots, recording or Recents thumbnail (SEC-12, T2.10).
        SecureScreen.apply(this)
        pending = savedInstanceState?.getString(KEY_SLOT)?.let { SignInFlow.Step.Browser(TokenSlot.valueOf(it), savedInstanceState.getBoolean(KEY_SILENT)) }
        address.value = savedInstanceState?.getString(KEY_ADDRESS).orEmpty()
        connected()
        setContent {
            MaterialTheme {
                val connecting = connectUi.value
                val c = current.value
                if (connecting != null || c == null) {
                    ConnectScreen(
                        address = address.value,
                        onAddress = { address.value = it },
                        state = connecting ?: ConnectUi.Editing(),
                        onConnect = ::connect,
                        onCodeMatches = { confirm(it.connection, it.sha256) },
                        onCodeDiffers = { connectUi.value = ConnectUi.CodeDiffers },
                        onClose = ::finish,
                    )
                } else {
                    SignInScreen(
                        state = ui.value,
                        server = c.connection.displayName,
                        managed = c.managed,
                        onSignIn = { flow?.let { f -> run { f.start() } } },
                        onChangeServer = if (c.changeable) ({ connectUi.value = ConnectUi.Editing() }) else null,
                        onClose = ::finish,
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
        }
    }

    override fun onDestroy() {
        browser?.close()
        super.onDestroy()
    }

    /** Runs one blocking flow call off the main thread, then acts on the step it returns. */
    private fun run(call: () -> SignInFlow.Step) {
        ui.value = SignInUi.Working
        lifecycleScope.launch {
            val step = withContext(Dispatchers.IO) { call() }
            when (step) {
                is SignInFlow.Step.Browser -> {
                    pending = step
                    browser?.let { launcher.launch(it.intent(step)) }
                }
                is SignInFlow.Step.Done -> {
                    SignInNotifier.cancel(this@SignInActivity)
                    // Held uploads (no credential, or recorded before registration) can go now (T2.6).
                    CaptureSdk.onCredentialsChanged()
                    ui.value = SignInUi.Done
                    setResult(RESULT_OK)
                    finish()
                }
                is SignInFlow.Step.Failed -> ui.value = SignInUi.Failed(step.message, step.canRetry)
            }
        }
    }

    private companion object {
        const val KEY_SLOT = "fv.signin.slot"
        const val KEY_SILENT = "fv.signin.silent"
        const val KEY_ADDRESS = "fv.connect.address"
    }
}
