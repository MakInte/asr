package fieldvoice.app.fieldcrew.update

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import fieldvoice.app.fieldcrew.R
import fieldvoice.capture.sdk.CaptureSdk
import fieldvoice.sync.update.AppUpdateState
import fieldvoice.sync.update.AppUpdates
import fieldvoice.sync.update.DownloadResult
import fieldvoice.ui.components.FieldCard
import fieldvoice.ui.components.FieldSpacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Rscribe T8.11: a newer build on the appliance. Download, then Install, which hands the checked file to
 * Android. Installing restarts the app, so it waits for the shift to end: a recording is never cut off.
 */
@Composable
fun UpdateCard(updates: AppUpdates, onShift: Boolean) {
    val state by updates.current.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val release = when (val s = state) {
        AppUpdateState.None -> return
        is AppUpdateState.Available -> s.release
        is AppUpdateState.Ready -> s.release
    }
    FieldCard {
        Column(verticalArrangement = Arrangement.spacedBy(FieldSpacing.sm)) {
            Text(stringResource(R.string.update_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.update_version, release.versionName), style = MaterialTheme.typography.bodyMedium)
            release.notes?.takeIf { it.isNotBlank() }?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            when (val s = state) {
                is AppUpdateState.Available -> {
                    val progress = s.progress
                    if (progress != null) {
                        LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                        Text(stringResource(R.string.update_downloading), style = MaterialTheme.typography.bodySmall)
                    } else {
                        Button(
                            onClick = {
                                scope.launch {
                                    val message = when (updates.download(s.release)) {
                                        is DownloadResult.Ok -> null
                                        DownloadResult.Corrupt -> R.string.update_corrupt
                                        is DownloadResult.Failed -> R.string.update_download_failed
                                    }
                                    message?.let { Toast.makeText(context, it, Toast.LENGTH_LONG).show() }
                                }
                            },
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) { Text(stringResource(R.string.update_download)) }
                    }
                }
                is AppUpdateState.Ready -> {
                    if (onShift) {
                        Text(
                            stringResource(R.string.update_after_shift),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Button(
                        enabled = !onShift,
                        onClick = {
                            if (!AppInstaller.allowed(context)) {
                                Toast.makeText(context, R.string.update_allow, Toast.LENGTH_LONG).show()
                                AppInstaller.openPermissionSettings(context)
                            } else {
                                scope.launch {
                                    val ok = withContext(Dispatchers.IO) {
                                        runCatching { AppInstaller.install(context, s.apk) }
                                            .onFailure { CaptureSdk.telemetry.error("update_install_session", it) }
                                            .isSuccess
                                    }
                                    if (!ok) Toast.makeText(context, R.string.update_install_failed, Toast.LENGTH_LONG).show()
                                }
                            }
                        },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) { Text(stringResource(R.string.update_install)) }
                }
                AppUpdateState.None -> Unit
            }
        }
    }
}
