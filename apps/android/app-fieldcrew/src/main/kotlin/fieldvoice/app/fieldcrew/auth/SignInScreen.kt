package fieldvoice.app.fieldcrew.auth

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Login
import androidx.compose.material.icons.outlined.Badge
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Fingerprint
import androidx.compose.material.icons.outlined.OpenInBrowser
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Verified
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import fieldvoice.app.fieldcrew.R
import fieldvoice.sync.auth.AuthState
import fieldvoice.sync.mutualaid.GuestEnrolment
import fieldvoice.ui.components.BadgeTone
import fieldvoice.ui.components.BannerTone
import fieldvoice.ui.components.FieldBanner
import fieldvoice.ui.components.FieldCard
import fieldvoice.ui.components.FieldSpacing
import fieldvoice.ui.components.StatusBadge

sealed interface SignInUi {
    data object Idle : SignInUi
    data object Working : SignInUi
    data object Done : SignInUi
    data class Failed(val message: String, val canRetry: Boolean) : SignInUi

    /** Signed in; offering fingerprint sign-in (T6.8). [working]: the browser is open; [error]: the last try failed. */
    /** [didNotKeep]: the last setup came back without a passkey (cancelled, or the phone couldn't keep one). */
    data class OfferPasskey(val working: Boolean = false, val error: String? = null, val didNotKeep: Boolean = false) : SignInUi

    /** A visiting worker's code form (T6.35). [error]: why the last try was refused. */
    data class GuestCode(val working: Boolean = false, val error: GuestEnrolment.Reason? = null) : SignInUi

    /**
     * The guest account was made: show its username and one-time password before the browser, and again if
     * the browser sign-in failed ([error]), so the password isn't lost.
     */
    data class GuestReady(val error: String? = null) : SignInUi
}

/**
 * The sign-in screen: one button; the browser does the rest. [server] names the appliance; [onChangeServer]
 * is null when the server can't change here (set by the device manager, or the phone is registered).
 * [expired] says the last sign-in ran out (a banner explains recordings are kept). Step 2 of the setup.
 */
@Composable
fun SignInScreen(
    state: SignInUi,
    server: String,
    managed: Boolean,
    onSignIn: () -> Unit,
    onChangeServer: (() -> Unit)?,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    expired: Boolean = false,
    passkey: Boolean = false,
    onGuest: (() -> Unit)? = null,
) {
    val enabled = state == SignInUi.Idle || (state is SignInUi.Failed && state.canRetry)
    val button = Modifier.fillMaxWidth().heightIn(min = 56.dp)
    SetupPage(
        step = stringResource(R.string.connect_step_2),
        title = stringResource(R.string.auth_title),
        explainer = stringResource(R.string.auth_explainer),
        modifier = modifier,
        actions = {
            Button(onClick = onSignIn, enabled = enabled, modifier = button) {
                Icon(Icons.Outlined.OpenInBrowser, null, Modifier.size(20.dp))
                Spacer(Modifier.width(FieldSpacing.sm))
                Text(stringResource(R.string.auth_sign_in))
            }
            onChangeServer?.let {
                OutlinedButton(onClick = it, enabled = state !is SignInUi.Working, modifier = button) {
                    Text(stringResource(R.string.connect_change))
                }
            }
            // T6.35: a visiting crew has no account yet; the host supervisor's code makes one.
            onGuest?.let {
                OutlinedButton(onClick = it, enabled = state !is SignInUi.Working, modifier = button) {
                    Icon(Icons.Outlined.Badge, null, Modifier.size(20.dp))
                    Spacer(Modifier.width(FieldSpacing.sm))
                    Text(stringResource(R.string.guest_open))
                }
            }
            OutlinedButton(onClick = onClose, modifier = button) { Text(stringResource(R.string.auth_not_now)) }
        },
    ) {
        if (expired) {
            FieldBanner(
                title = stringResource(R.string.auth_expired_title),
                body = stringResource(if (passkey) R.string.auth_sign_in_again_passkey else R.string.auth_sign_in_again_text),
                icon = Icons.Outlined.Schedule,
            )
        }
        FieldCard {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                ServerLine(server, Modifier.weight(1f))
                // The server was checked (and its certificate pinned if need be) before it was saved.
                StatusBadge(stringResource(R.string.connect_verified), BadgeTone.Success, icon = Icons.Outlined.Verified)
            }
            if (managed) {
                Text(stringResource(R.string.connect_managed), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            }
            Text(stringResource(R.string.auth_skip_hint), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        when (state) {
            SignInUi.Working, SignInUi.Done -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FieldSpacing.md)) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Text(stringResource(R.string.auth_working), style = MaterialTheme.typography.bodyMedium)
            }
            is SignInUi.Failed -> FieldBanner(title = state.message, icon = Icons.Outlined.ErrorOutline)
            SignInUi.Idle, is SignInUi.OfferPasskey, is SignInUi.GuestCode, is SignInUi.GuestReady -> Unit
        }
    }
}

/**
 * After sign-in: offer fingerprint sign-in, a passkey on the company sign-in page (T6.8). The browser
 * opens once more on the session it just made; Keycloak's page and Android's passkey sheet do the rest.
 */
@Composable
fun PasskeyOfferScreen(
    state: SignInUi.OfferPasskey,
    onSetUp: () -> Unit,
    onNotNow: () -> Unit,
    modifier: Modifier = Modifier,
    onKeepPassword: () -> Unit = onNotNow,
) {
    val button = Modifier.fillMaxWidth().heightIn(min = 56.dp)
    SetupPage(
        step = stringResource(R.string.passkey_step),
        title = stringResource(if (state.didNotKeep) R.string.passkey_not_kept_title else R.string.passkey_title),
        explainer = stringResource(if (state.didNotKeep) R.string.passkey_not_kept_text else R.string.passkey_explainer),
        modifier = modifier,
        actions = {
            Button(onClick = onSetUp, enabled = !state.working, modifier = button) {
                Icon(Icons.Outlined.Fingerprint, null, Modifier.size(20.dp))
                Spacer(Modifier.width(FieldSpacing.sm))
                Text(stringResource(if (state.didNotKeep) R.string.passkey_try_again else R.string.passkey_set_up))
            }
            if (state.didNotKeep) {
                OutlinedButton(onClick = onKeepPassword, enabled = !state.working, modifier = button) { Text(stringResource(R.string.passkey_keep_password)) }
            } else {
                OutlinedButton(onClick = onNotNow, enabled = !state.working, modifier = button) { Text(stringResource(R.string.auth_not_now)) }
            }
        },
    ) {
        FieldCard {
            Text(stringResource(R.string.passkey_how), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (state.working) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FieldSpacing.md)) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Text(stringResource(R.string.passkey_working), style = MaterialTheme.typography.bodyMedium)
            }
        }
        state.error?.let { FieldBanner(title = it, icon = Icons.Outlined.ErrorOutline) }
    }
}

/**
 * A sign-in banner for the app's own screen, shown while the phone holds no usable credentials or isn't
 * registered yet. Recording never waits for it. [refreshKey] re-reads the registration (e.g. on resume).
 */
@Composable
fun SignInPrompt(refreshKey: Any?, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val open = { context.startActivity(Intent(context, SignInActivity::class.java)) }
    val graph = remember(refreshKey) { AuthGraph.get(context) }
    if (graph == null) {
        FieldBanner(
            title = stringResource(R.string.connect_prompt_title),
            body = stringResource(R.string.connect_prompt_body),
            icon = Icons.Outlined.CloudOff,
            tone = BannerTone.Attention,
            modifier = modifier,
            action = { PromptButton(stringResource(R.string.connect_first), open) },
        )
        return
    }
    val state by graph.auth.state.collectAsState()
    val enrolled = remember(state, refreshKey) { graph.enrolment.deviceId() != null }
    val needed = state !is AuthState.SignedIn || !enrolled
    if (!needed) return
    val again = state is AuthState.SignInRequired
    val passkey = remember(refreshKey) { graph.auth.subject()?.let { PasskeyOffer(context).hasPasskey(it) } == true }
    FieldBanner(
        title = stringResource(if (again) R.string.auth_expired_title else R.string.auth_prompt_title),
        body = stringResource(
            when {
                !again -> R.string.auth_prompt_body
                passkey -> R.string.auth_sign_in_again_passkey
                else -> R.string.auth_sign_in_again_text
            },
        ),
        icon = if (again) Icons.Outlined.Schedule else Icons.AutoMirrored.Outlined.Login,
        tone = if (again) BannerTone.Error else BannerTone.Attention,
        modifier = modifier,
        action = { PromptButton(stringResource(if (again) R.string.auth_sign_in_again else R.string.auth_sign_in), open) },
    )
}

/** The banner's button: 56 dp tall so a glove hits it. */
@Composable
private fun PromptButton(label: String, onClick: () -> Unit) {
    Button(onClick = onClick, modifier = Modifier.heightIn(min = 56.dp)) { Text(label) }
}
