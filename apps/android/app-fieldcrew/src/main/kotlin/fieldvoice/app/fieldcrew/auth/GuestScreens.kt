package fieldvoice.app.fieldcrew.auth

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.OpenInBrowser
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import fieldvoice.app.fieldcrew.R
import fieldvoice.sync.api.GuestAccount
import fieldvoice.sync.mutualaid.GuestEnrolment.Reason
import fieldvoice.ui.components.BannerTone
import fieldvoice.ui.components.FieldBanner
import fieldvoice.ui.components.FieldCard
import fieldvoice.ui.components.FieldSpacing
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * A visiting (mutual-aid) worker's code form (T6.35). The host supervisor's code makes a storm guest
 * account; no sign-in is needed to redeem it.
 */
@Composable
fun GuestCodeScreen(
    state: SignInUi.GuestCode,
    onSubmit: (code: String, name: String, company: String, email: String) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var code by rememberSaveable { mutableStateOf("") }
    var name by rememberSaveable { mutableStateOf("") }
    var company by rememberSaveable { mutableStateOf("") }
    var email by rememberSaveable { mutableStateOf("") }
    val button = Modifier.fillMaxWidth().heightIn(min = 56.dp)
    val field = Modifier.fillMaxWidth()
    BackHandler(enabled = !state.working, onBack = onBack)
    SetupPage(
        step = stringResource(R.string.guest_step),
        title = stringResource(R.string.guest_title),
        explainer = stringResource(R.string.guest_explainer),
        modifier = modifier,
        actions = {
            Button(onClick = { onSubmit(code, name, company, email) }, enabled = !state.working, modifier = button) {
                Text(stringResource(R.string.guest_submit))
            }
            OutlinedButton(onClick = onBack, enabled = !state.working, modifier = button) { Text(stringResource(R.string.guest_back)) }
        },
    ) {
        OutlinedTextField(
            value = code, onValueChange = { code = it }, modifier = field, singleLine = true,
            label = { Text(stringResource(R.string.guest_code)) },
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Next),
        )
        OutlinedTextField(
            value = name, onValueChange = { name = it }, modifier = field, singleLine = true,
            label = { Text(stringResource(R.string.guest_name)) },
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Next),
        )
        OutlinedTextField(
            value = company, onValueChange = { company = it }, modifier = field, singleLine = true,
            label = { Text(stringResource(R.string.guest_company)) },
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Next),
        )
        OutlinedTextField(
            value = email, onValueChange = { email = it }, modifier = field, singleLine = true,
            label = { Text(stringResource(R.string.guest_email)) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Done),
        )
        if (state.working) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(FieldSpacing.md)) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Text(stringResource(R.string.guest_working), style = MaterialTheme.typography.bodyMedium)
            }
        }
        state.error?.let { FieldBanner(title = stringResource(reasonText(it)), icon = Icons.Outlined.ErrorOutline, tone = BannerTone.Error) }
    }
}

/**
 * The new guest account (T6.35): the username and the one-time password, shown once (the activity is a
 * SecureScreen, so no screenshot or Recents thumbnail). Signing in fills in the username; Keycloak asks for a
 * new password at that first sign-in.
 */
@Composable
fun GuestReadyScreen(account: GuestAccount, onSignIn: () -> Unit, modifier: Modifier = Modifier, error: String? = null) {
    val context = LocalContext.current
    val button = Modifier.fillMaxWidth().heightIn(min = 56.dp)
    SetupPage(
        step = stringResource(R.string.guest_step),
        title = stringResource(R.string.guest_ready_title),
        explainer = stringResource(R.string.guest_ready_explainer),
        modifier = modifier,
        actions = {
            Button(onClick = onSignIn, modifier = button) {
                Icon(Icons.Outlined.OpenInBrowser, null, Modifier.size(20.dp))
                Spacer(Modifier.width(FieldSpacing.sm))
                Text(stringResource(R.string.guest_sign_in))
            }
        },
    ) {
        FieldCard {
            Text(stringResource(R.string.guest_username), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(account.username, style = MaterialTheme.typography.titleLarge.copy(fontFamily = FontFamily.Monospace))
            Text(stringResource(R.string.guest_password), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(account.password, style = MaterialTheme.typography.titleLarge.copy(fontFamily = FontFamily.Monospace))
            OutlinedButton(onClick = { copySecret(context, account.password) }, modifier = button) {
                Icon(Icons.Outlined.ContentCopy, null, Modifier.size(20.dp))
                Spacer(Modifier.width(FieldSpacing.sm))
                Text(stringResource(R.string.guest_copy))
            }
        }
        localTime(account.expiresAt)?.let {
            FieldBanner(stringResource(R.string.guest_ends, it), icon = Icons.Outlined.Schedule, tone = BannerTone.Info)
        }
        error?.let { FieldBanner(title = it, icon = Icons.Outlined.ErrorOutline, tone = BannerTone.Error) }
    }
}

/** Copies [secret] marked sensitive, so the keyboard's clipboard preview doesn't show it. */
private fun copySecret(context: Context, secret: String) {
    val clip = ClipData.newPlainText(context.getString(R.string.guest_password), secret)
    clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
    context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
    Toast.makeText(context, R.string.guest_copied, Toast.LENGTH_SHORT).show()
}

private fun reasonText(r: Reason) = when (r) {
    Reason.MISSING -> R.string.guest_err_missing
    Reason.UNKNOWN_CODE -> R.string.guest_err_unknown
    Reason.EXPIRED -> R.string.guest_err_expired
    Reason.REVOKED -> R.string.guest_err_revoked
    Reason.USED_UP -> R.string.guest_err_used_up
    Reason.STORM_CLOSED -> R.string.guest_err_storm_closed
    Reason.INVALID -> R.string.guest_err_invalid
    Reason.UNAVAILABLE -> R.string.guest_err_unavailable
    Reason.OFFLINE -> R.string.guest_err_offline
}

private fun localTime(iso: String): String? = runCatching {
    DateTimeFormatter.ofPattern("EEEE h:mm a", Locale.US).format(OffsetDateTime.parse(iso).toInstant().atZone(ZoneId.systemDefault()))
}.getOrNull()
