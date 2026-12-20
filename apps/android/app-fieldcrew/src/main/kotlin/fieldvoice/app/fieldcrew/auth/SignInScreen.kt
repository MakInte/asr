package fieldvoice.app.fieldcrew.auth

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import fieldvoice.app.fieldcrew.R
import fieldvoice.sync.auth.AuthState

sealed interface SignInUi {
    data object Idle : SignInUi
    data object Working : SignInUi
    data object Done : SignInUi
    data class Failed(val message: String, val canRetry: Boolean) : SignInUi
}

/**
 * The sign-in screen: one button; the browser does the rest. [server] names the appliance; [onChangeServer]
 * is null when the server can't change here (set by the device manager, or the phone is registered).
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
) {
    Surface(modifier.fillMaxSize()) {
        Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(stringResource(R.string.auth_title), style = MaterialTheme.typography.headlineSmall)
            Text(stringResource(R.string.auth_explainer), style = MaterialTheme.typography.bodyMedium)
            Text(stringResource(R.string.connect_server, server), style = MaterialTheme.typography.bodyMedium)
            if (managed) Text(stringResource(R.string.connect_managed), style = MaterialTheme.typography.bodySmall)
            when (state) {
                SignInUi.Working, SignInUi.Done -> CircularProgressIndicator()
                is SignInUi.Failed -> Text(state.message, color = MaterialTheme.colorScheme.error)
                SignInUi.Idle -> Unit
            }
            val enabled = state == SignInUi.Idle || (state is SignInUi.Failed && state.canRetry)
            Button(onClick = onSignIn, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.auth_sign_in))
            }
            onChangeServer?.let {
                OutlinedButton(onClick = it, enabled = state !is SignInUi.Working, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.connect_change))
                }
            }
            OutlinedButton(onClick = onClose, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.auth_not_now)) }
        }
    }
}

/**
 * A "Sign in" prompt for the app's own screen, shown while the phone holds no usable credentials or isn't
 * registered yet. Recording never waits for it. [refreshKey] re-reads the registration (e.g. on resume).
 */
@Composable
fun SignInPrompt(refreshKey: Any?, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val graph = remember(refreshKey) { AuthGraph.get(context) }
    if (graph == null) {
        Button(
            onClick = { context.startActivity(Intent(context, SignInActivity::class.java)) },
            modifier = modifier.fillMaxWidth().heightIn(min = 56.dp),
        ) { Text(stringResource(R.string.connect_first)) }
        return
    }
    val state by graph.auth.state.collectAsState()
    val enrolled = remember(state, refreshKey) { graph.enrolment.deviceId() != null }
    val needed = state !is AuthState.SignedIn || !enrolled
    if (!needed) return
    val text = if (state is AuthState.SignInRequired) R.string.auth_sign_in_again else R.string.auth_sign_in
    Button(
        onClick = { context.startActivity(Intent(context, SignInActivity::class.java)) },
        modifier = modifier.fillMaxWidth().heightIn(min = 56.dp),
    ) { Text(stringResource(text)) }
}
