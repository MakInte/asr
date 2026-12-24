package fieldvoice.app.fieldcrew.auth

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.GppBad
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import fieldvoice.app.fieldcrew.R
import fieldvoice.sync.connect.ServerConnection
import fieldvoice.ui.components.BannerTone
import fieldvoice.ui.components.FieldBanner
import fieldvoice.ui.components.FieldCard
import fieldvoice.ui.components.FieldSpacing
import fieldvoice.ui.theme.MonoSmall

sealed interface ConnectUi {
    data class Editing(val error: String? = null) : ConnectUi
    data object Checking : ConnectUi

    /** The server's certificate is from the utility's own CA: a person compares its code with the setup sheet. */
    data class ConfirmCode(val connection: ServerConnection, val sha256: String) : ConnectUi

    /** The person said the code differs: nothing is kept. */
    data object CodeDiffers : ConnectUi
}

/** Which server this phone uses, before the first sign-in (Connections). Step 1 of the setup. */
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
    wiped: Boolean = false,
) {
    val primary = Modifier.fillMaxWidth().heightIn(min = 56.dp)
    when (state) {
        is ConnectUi.ConfirmCode -> SetupPage(
            step = stringResource(R.string.connect_step_1),
            title = stringResource(R.string.connect_code_title),
            explainer = stringResource(R.string.connect_code_explainer),
            modifier = modifier,
            actions = {
                Button(onClick = { onCodeMatches(state) }, modifier = primary) { Text(stringResource(R.string.connect_code_matches)) }
                OutlinedButton(onClick = onCodeDiffers, modifier = primary) { Text(stringResource(R.string.connect_code_differs)) }
            },
        ) {
            FieldCard {
                ServerLine(state.connection.displayName)
                CodePanel(ServerConnection.grouped(state.sha256))
            }
        }
        ConnectUi.CodeDiffers -> SetupPage(
            step = stringResource(R.string.connect_step_1),
            title = stringResource(R.string.connect_code_title),
            explainer = null,
            modifier = modifier,
            actions = { OutlinedButton(onClick = onClose, modifier = primary) { Text(stringResource(R.string.auth_not_now)) } },
        ) {
            FieldBanner(
                title = stringResource(R.string.connect_code_differs),
                body = stringResource(R.string.connect_code_differs_text),
                icon = Icons.Outlined.GppBad,
                tone = BannerTone.Error,
            )
        }
        else -> {
            val checking = state is ConnectUi.Checking
            SetupPage(
                step = stringResource(R.string.connect_step_1),
                title = stringResource(R.string.connect_title),
                explainer = stringResource(R.string.connect_explainer),
                modifier = modifier,
                actions = {
                    Button(onClick = onConnect, enabled = !checking && address.isNotBlank(), modifier = primary) {
                        Text(stringResource(R.string.connect_check))
                    }
                    OutlinedButton(onClick = onClose, modifier = primary) { Text(stringResource(R.string.auth_not_now)) }
                },
            ) {
                // After a remote wipe (T8.19): why the phone is back at the start.
                if (wiped) FieldBanner(title = stringResource(R.string.wipe_title), body = stringResource(R.string.wipe_text), tone = BannerTone.Info)
                FieldCard {
                    OutlinedTextField(
                        value = address,
                        onValueChange = onAddress,
                        label = { Text(stringResource(R.string.connect_address_label)) },
                        singleLine = true,
                        enabled = !checking,
                        textStyle = MonoSmall.copy(fontSize = MaterialTheme.typography.bodyLarge.fontSize),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go, autoCorrectEnabled = false),
                        keyboardActions = KeyboardActions(onGo = { if (!checking && address.isNotBlank()) onConnect() }),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (checking) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FieldSpacing.md)) {
                            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                            Text(stringResource(R.string.connect_checking), style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
                (state as? ConnectUi.Editing)?.error?.let { FieldBanner(title = it, tone = BannerTone.Error) }
            }
        }
    }
}

/** The server's address under a small "Server" label, in the design's mono face. */
@Composable
internal fun ServerLine(server: String, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FieldSpacing.md)) {
        Icon(Icons.Outlined.Dns, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
        Column {
            Text(stringResource(R.string.connect_server_label), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(server, style = MonoSmall.copy(fontSize = MaterialTheme.typography.bodyMedium.fontSize))
        }
    }
}

/** The certificate's code to compare with the setup sheet, set apart in a box. */
@Composable
private fun CodePanel(code: String) {
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.padding(FieldSpacing.md), verticalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FieldSpacing.xs)) {
                Icon(Icons.Outlined.VerifiedUser, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                Text(stringResource(R.string.connect_company_cert), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Surface(
                Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surfaceContainerLowest,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                // Bigger than the design's 12 sp: every character is compared by eye, often outdoors.
                Text(code, style = MonoSmall.copy(fontSize = MaterialTheme.typography.bodyLarge.fontSize, lineHeight = MaterialTheme.typography.bodyLarge.lineHeight), modifier = Modifier.padding(FieldSpacing.md))
            }
        }
    }
}

/**
 * The setup screens' frame (Field Crew design): a step label, a title and a line of help, the body,
 * and the buttons at the bottom of the screen.
 */
@Composable
internal fun SetupPage(
    step: String,
    title: String,
    explainer: String?,
    modifier: Modifier = Modifier,
    actions: @Composable ColumnScope.() -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(modifier.fillMaxSize()) {
        Column(
            Modifier.safeDrawingPadding().padding(horizontal = FieldSpacing.page, vertical = FieldSpacing.xl),
            verticalArrangement = Arrangement.spacedBy(FieldSpacing.xl),
        ) {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(FieldSpacing.xl)) {
                Column(verticalArrangement = Arrangement.spacedBy(FieldSpacing.xs)) {
                    Text(step, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    Text(title, style = MaterialTheme.typography.headlineMedium, modifier = Modifier.semantics { heading() })
                    if (explainer != null) {
                        Text(explainer, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                content()
            }
            Column(verticalArrangement = Arrangement.spacedBy(FieldSpacing.sm), content = actions)
        }
    }
}
