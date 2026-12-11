package fieldvoice.app.fieldcrew

import android.os.Bundle
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dagger.hilt.android.AndroidEntryPoint
import fieldvoice.capture.sdk.CaptureSdk
import fieldvoice.capture.sdk.StartResult
import fieldvoice.ui.ShiftHome
import fieldvoice.ui.ShiftHomeLabels

/**
 * Hosts the T1.7 shift screen. Permissions: notifications + microphone are required before Start
 * shift (F7, 08 §8.2), location is asked for alongside and only warned about. Full onboarding is T2.8.
 */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    /** Bumped on resume and after a permission result: re-run the preflight. */
    private val refresh = mutableIntStateOf(0)

    override fun onResume() {
        super.onResume()
        refresh.intValue++
        CaptureSdk.refreshSessions()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme {
                Scaffold { padding -> Home(Modifier.fillMaxSize().padding(padding)) }
            }
        }
    }

    @Composable
    private fun Home(modifier: Modifier) {
        val shift by CaptureSdk.shift.collectAsState()
        val sessions by CaptureSdk.sessions.collectAsState()
        val preflight = remember(refresh.intValue) { CaptureSdk.preflight(this) }
        val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refresh.intValue++ }
        ShiftHome(
            state = shift,
            sessions = sessions,
            preflight = preflight,
            labels = ShiftHomeLabels(
                off = stringResource(R.string.shift_off),
                listening = stringResource(R.string.shift_on),
                recording = stringResource(R.string.recording),
                paused = stringResource(R.string.paused),
                startShift = stringResource(R.string.start_shift),
                stopShift = stringResource(R.string.stop_shift),
                record = stringResource(R.string.record),
                stopRecording = stringResource(R.string.stop_recording),
                grantPermissions = stringResource(R.string.grant_permissions),
                missingPrefix = stringResource(R.string.missing_permissions),
                locationWarning = stringResource(R.string.location_warning),
                sessionsTitle = stringResource(R.string.sessions_title),
                noSessions = stringResource(R.string.no_sessions),
            ),
            elapsedRealtimeMs = SystemClock::elapsedRealtime,
            onGrantPermissions = { ask.launch((CaptureSdk.requiredPermissions + CaptureSdk.optionalPermissions).toTypedArray()) },
            onStartShift = {
                when (val r = CaptureSdk.startShift(this)) {
                    StartResult.Started -> Unit
                    is StartResult.Blocked -> ask.launch((CaptureSdk.requiredPermissions + CaptureSdk.optionalPermissions).toTypedArray())
                    is StartResult.Failed -> Toast.makeText(this, r.error.message, Toast.LENGTH_LONG).show()
                }
            },
            onRecord = { CaptureSdk.recordNow() },
            onStopRecording = { CaptureSdk.stopRecording() },
            onStopShift = { CaptureSdk.stopShift() },
            modifier = modifier,
        )
    }
}
