package fieldvoice.app.fieldcrew.auth

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.lifecycleScope
import fieldvoice.capture.sdk.CaptureSdk
import fieldvoice.sync.auth.AppAuthBrowser
import fieldvoice.sync.auth.BrowserResult
import fieldvoice.sync.auth.SignInFlow
import fieldvoice.sync.auth.TokenSlot
import fieldvoice.ui.security.SecureScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Sign-in and "Sign in again" (T2.5). Drives [SignInFlow]: a Custom Tab per slot through AppAuth, then
 * device registration; the token and registration calls run off the main thread. Not exported: it is
 * opened by the app's own screen and by the notice's PendingIntent.
 */
class SignInActivity : ComponentActivity() {
    private val ui = mutableStateOf<SignInUi>(SignInUi.Idle)
    private lateinit var browser: AppAuthBrowser
    private lateinit var flow: SignInFlow

    /** The browser step in flight; kept across recreation so its result is fed to the right slot. */
    private var pending: SignInFlow.Step.Browser? = null

    private val launcher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val step = pending ?: return@registerForActivityResult
        pending = null
        val result: BrowserResult = browser.result(res.data)
        run { flow.onBrowserResult(step, result) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Account screen: no screenshots, recording or Recents thumbnail (SEC-12, T2.10).
        SecureScreen.apply(this)
        val graph = AuthGraph.get(this)
        browser = AppAuthBrowser(this, graph.config)
        flow = graph.signInFlow()
        pending = savedInstanceState?.getString(KEY_SLOT)?.let { SignInFlow.Step.Browser(TokenSlot.valueOf(it), savedInstanceState.getBoolean(KEY_SILENT)) }
        setContent {
            MaterialTheme {
                SignInScreen(state = ui.value, onSignIn = { run { flow.start() } }, onClose = ::finish)
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pending?.let {
            outState.putString(KEY_SLOT, it.slot.name)
            outState.putBoolean(KEY_SILENT, it.silent)
        }
    }

    override fun onDestroy() {
        browser.close()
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
                    launcher.launch(browser.intent(step))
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
    }
}
