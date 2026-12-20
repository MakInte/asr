package fieldvoice.app.fieldcrew.auth

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import fieldvoice.app.fieldcrew.R
import fieldvoice.sync.connect.ServerConnection

sealed interface ConnectUi {
    data class Editing(val error: String? = null) : ConnectUi
    data object Checking : ConnectUi

    /** The server's certificate is from the utility's own CA: a person compares its code with the setup sheet. */
    data class ConfirmCode(val connection: ServerConnection, val sha256: String) : ConnectUi

    /** The person said the code differs: nothing is kept. */
    data object CodeDiffers : ConnectUi
}

/** Which server this phone uses, before the first sign-in (Connections). */
@Composable
fun ConnectScreen(
    address: String,
    onAddress: (String) -> Unit,
    state: ConnectUi,
    onConnect: () -> Unit,
    onCodeMatches: (ConnectUi.ConfirmCode) -> Unit,
    onCodeDiffers: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(modifier.fillMaxSize()) {
        Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            when (state) {
                is ConnectUi.ConfirmCode -> {
                    Text(stringResource(R.string.connect_code_title), style = MaterialTheme.typography.headlineSmall)
                    Text(state.connection.displayName, style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.connect_code_explainer), style = MaterialTheme.typography.bodyMedium)
                    Text(ServerConnection.grouped(state.sha256), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyLarge)
                    Button(onClick = { onCodeMatches(state) }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.connect_code_matches)) }
                    OutlinedButton(onClick = onCodeDiffers, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.connect_code_differs)) }
                }
                ConnectUi.CodeDiffers -> {
                    Text(stringResource(R.string.connect_code_title), style = MaterialTheme.typography.headlineSmall)
                    Text(stringResource(R.string.connect_code_differs_text), color = MaterialTheme.colorScheme.error)
                    OutlinedButton(onClick = onClose, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.auth_not_now)) }
                }
                else -> {
                    Text(stringResource(R.string.connect_title), style = MaterialTheme.typography.headlineSmall)
                    Text(stringResource(R.string.connect_explainer), style = MaterialTheme.typography.bodyMedium)
                    OutlinedTextField(
                        value = address,
                        onValueChange = onAddress,
                        label = { Text(stringResource(R.string.connect_address_label)) },
                        singleLine = true,
                        enabled = state !is ConnectUi.Checking,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go, autoCorrectEnabled = false),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (state is ConnectUi.Checking) CircularProgressIndicator()
                    (state as? ConnectUi.Editing)?.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    Button(onClick = onConnect, enabled = state !is ConnectUi.Checking && address.isNotBlank(), modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.connect_check))
                    }
                    OutlinedButton(onClick = onClose, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.auth_not_now)) }
                }
            }
        }
    }
}
