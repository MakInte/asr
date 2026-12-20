package fieldvoice.app.fieldcrew

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.hardware.biometrics.BiometricManager.Authenticators
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import fieldvoice.app.fieldcrew.auth.AuthGraph
import fieldvoice.capture.sdk.CaptureSdk
import fieldvoice.core.security.GateState
import fieldvoice.core.security.ReadGateConfig
import fieldvoice.ui.security.ReadGateLabels
import fieldvoice.ui.security.ReadGateLocked
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The read gate's state for the UI (T5.6): checked off the main thread (the Keystore), again on every
 * [refreshKey] change (the Activity's resume) and every [RECHECK_MS], so an idle screen locks while it's
 * showing. Null until the first check.
 */
@Composable
fun rememberGateState(refreshKey: Any?, bump: Int = 0): State<GateState?> {
    val state = remember { mutableStateOf<GateState?>(null) }
    LaunchedEffect(refreshKey, bump) {
        while (true) {
            state.value = withContext(Dispatchers.IO) { CaptureSdk.readGate.state() }
            delay(RECHECK_MS)
        }
    }
    return state
}

/**
 * A content screen behind the read gate (10 §4.4, §6.6): the report list, transcript, playback and map
 * show only while it's open, and any touch on them keeps it open. Closed, [ReadGateLocked] shows instead,
 * with the system prompt (strong biometric or device credential) behind "Unlock". Nothing here touches
 * capture or the voice review.
 */
@Composable
fun ContentGate(refreshKey: Any?, onBack: () -> Unit, modifier: Modifier = Modifier, content: @Composable (Modifier) -> Unit) {
    val context = LocalContext.current
    var bump by remember { mutableIntStateOf(0) }
    val state by rememberGateState(refreshKey, bump)
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    when (val s = state) {
        null -> Unit // checking: show nothing rather than flash the content
        GateState.Open -> content(
            modifier.pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        awaitPointerEvent(PointerEventPass.Initial)
                        CaptureSdk.readGate.touch()
                    }
                }
            },
        )
        else -> ReadGateLocked(
            state = s,
            labels = ReadGateLabels(
                title = stringResource(R.string.gate_title),
                needsAuth = stringResource(R.string.gate_needs_auth),
                reenrolled = stringResource(R.string.gate_reenrolled),
                unlock = stringResource(R.string.gate_unlock),
                noLockScreen = stringResource(R.string.gate_no_lock_screen),
                setScreenLock = stringResource(R.string.gate_set_lock),
                offline = { days -> context.resources.getQuantityString(R.plurals.gate_offline, days.toInt(), days.toInt()) },
                tryNow = stringResource(R.string.gate_try_now),
                captureContinues = stringResource(R.string.gate_capture_continues),
                back = stringResource(R.string.gate_back),
                // The app keeps the SDK's default threshold (CaptureSdkConfig.readGate).
                offlineWhy = (ReadGateConfig().offlineLockMs / ReadGateConfig.DAY_MS).toInt().let { d ->
                    context.resources.getQuantityString(R.plurals.gate_offline_why, d, d)
                },
                whyTitle = stringResource(R.string.gate_why_title),
                // MainActivity applies SecureScreen with the default (secure) policy.
                captureBlockedTitle = stringResource(R.string.gate_capture_blocked_title),
                captureBlockedBody = stringResource(R.string.gate_capture_blocked_body),
            ),
            onUnlock = {
                context.activity()?.let { a ->
                    prompt(a, a.getString(R.string.gate_prompt_title), credentialOnly = (s as? GateState.NeedsAuth)?.reenrolled == true) { bump++ }
                }
            },
            onSetScreenLock = {
                open(context, Intent(DevicePolicyManager.ACTION_SET_NEW_PASSWORD), Intent(Settings.ACTION_SECURITY_SETTINGS))
            },
            onTryNow = {
                busy = true
                scope.launch {
                    // Re-registering is the online re-auth (10 §6.6): idempotent, and a 2xx records contact.
                    withContext(Dispatchers.IO) { AuthGraph.get(context)?.checkIn() }
                    busy = false
                    bump++
                }
            },
            onBack = onBack,
            modifier = modifier,
            busy = busy,
        )
    }
}

/**
 * The system's unlock prompt. Strong biometric or device credential (API 30+); API 29 has only "device
 * credential allowed", which also offers the biometric. [credentialOnly] after a new biometric replaced
 * the key (10 §4.5): the PIN, pattern or password, not the new finger. [done] runs either way.
 */
private fun prompt(activity: Activity, title: String, credentialOnly: Boolean, done: () -> Unit) {
    val b = BiometricPrompt.Builder(activity).setTitle(title)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        b.setAllowedAuthenticators(if (credentialOnly) Authenticators.DEVICE_CREDENTIAL else Authenticators.BIOMETRIC_STRONG or Authenticators.DEVICE_CREDENTIAL)
    } else {
        @Suppress("DEPRECATION")
        b.setDeviceCredentialAllowed(true)
    }
    b.build().authenticate(
        CancellationSignal(),
        activity.mainExecutor,
        object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = done()
            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) = done()
        },
    )
}

private fun open(context: Context, vararg intents: Intent) {
    for (i in intents) {
        try {
            context.startActivity(i)
            return
        } catch (_: ActivityNotFoundException) {
            continue
        }
    }
}

private tailrec fun Context.activity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.activity()
    else -> null
}

private const val RECHECK_MS = 10_000L
