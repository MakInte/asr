package fieldvoice.app.fieldcrew.devtools

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import fieldvoice.app.fieldcrew.BuildConfig
import fieldvoice.app.fieldcrew.R
import fieldvoice.app.fieldcrew.rememberGateState
import fieldvoice.capture.sdk.CaptureSdk
import fieldvoice.capture.sdk.StartResult
import fieldvoice.capture.sdk.bench.BenchConfig
import fieldvoice.capture.sdk.export.DiagnosticsExport
import fieldvoice.core.security.GateState
import java.io.File

/**
 * Dev tools, **debug and bench builds only** (T1.10; `src/devtools`, compiled into those two build
 * types; release compiles a no-op `src/release/.../DevTools.kt`):
 * - [bench]: the 08 §9.4 battery sampler, on in the bench build;
 * - [HomeTools]: "Export Sessions and logs", a decrypted zip through the share sheet. It holds every
 *   Session's content, so it shows and runs only while the read gate is open (red team), like the
 *   report screens;
 * - [handle]: `tools/battery/run.sh` starts and stops the shift from adb (`am start -n
 *   <pkg>/fieldvoice.app.fieldcrew.devtools.ShellCommands --es fieldvoice.devtools.SHIFT start|stop`).
 *   Only through that activity-alias, which requires DUMP: the shell holds it, no installable app can.
 */
object DevTools {
    /** The sampler's settings in the bench build; null in debug. */
    val bench: BenchConfig? = if (BuildConfig.BUILD_TYPE == "bench") BenchConfig() else null

    const val EXTRA_SHIFT = "fieldvoice.devtools.SHIFT"
    /** The DUMP-protected alias of MainActivity (src/devtools/AndroidManifest.xml). */
    const val SHELL_ALIAS = "fieldvoice.app.fieldcrew.devtools.ShellCommands"

    /**
     * MainActivity's resumed intent: a shell-sent `start` runs Start shift from this visible Activity
     * (the same gate as the button); `stop` stops it. An extra that didn't come through [SHELL_ALIAS]
     * (e.g. another app's explicit intent to MainActivity) is dropped.
     */
    fun handle(activity: Activity, intent: Intent?) {
        val cmd = intent?.getStringExtra(EXTRA_SHIFT) ?: return
        intent.removeExtra(EXTRA_SHIFT)
        val telemetry = CaptureSdk.telemetry
        if (intent.component?.className != SHELL_ALIAS) {
            telemetry.event("devtools_shift_refused")
            return
        }
        when (cmd) {
            "start" -> {
                val r = CaptureSdk.startShift(activity)
                // Named by hand: R8 renames classes in the bench build, so no javaClass.simpleName.
                val result = when (r) {
                    StartResult.Started -> "started"
                    is StartResult.Blocked -> "blocked"
                    is StartResult.Failed -> "failed"
                }
                telemetry.event("devtools_shift_start", mapOf("result" to result, "missing" to (r as? StartResult.Blocked)?.preflight?.missing?.joinToString(",")))
            }
            "stop" -> {
                CaptureSdk.stopShift()
                telemetry.event("devtools_shift_stop")
            }
            else -> telemetry.event("devtools_shift_unknown")
        }
    }

    @Composable
    fun HomeTools(modifier: Modifier = Modifier) {
        val ctx = LocalContext.current
        var busy by remember { mutableStateOf(false) }
        // Rechecked on a timer, so the button goes when the gate closes while Home is showing.
        val gate by rememberGateState(Unit)
        Column(modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            Text(stringResource(if (bench != null) R.string.devtools_banner_bench else R.string.devtools_banner_debug))
            if (gate == GateState.Open) OutlinedButton(
                enabled = !busy,
                onClick = {
                    busy = true
                    val activity = ctx as Activity
                    export(activity) { busy = false }
                },
            ) { Text(stringResource(if (busy) R.string.devtools_exporting else R.string.devtools_export)) }
        }
    }

    /** Builds the zip off the main thread, then opens the share sheet. */
    private fun export(activity: Activity, done: () -> Unit) {
        val app = activity.applicationContext
        val main = Handler(Looper.getMainLooper())
        Thread({
            val telemetry = CaptureSdk.telemetry
            try {
                // The button may be stale: the gate decides again, on this thread (the Keystore), before any content is read.
                check(CaptureSdk.readGate.state() == GateState.Open) { "read gate closed" }
                val file = DiagnosticsExport.freshFile(File(app.cacheDir, "export"), System.currentTimeMillis())
                val summary = file.outputStream().use { out ->
                    CaptureSdk.diagnosticsExport().write(
                        out,
                        meta = mapOf(
                            "application_id" to app.packageName,
                            "build_type" to BuildConfig.BUILD_TYPE,
                            "version_name" to BuildConfig.VERSION_NAME,
                            "android_sdk" to Build.VERSION.SDK_INT.toString(),
                            "model" to Build.MODEL,
                            "exported_utc_ms" to System.currentTimeMillis().toString(),
                        ),
                        extras = mapOf("logcat.txt" to ::ownLogcat),
                    )
                }
                telemetry.event(
                    "diagnostics_export",
                    mapOf("sessions" to summary.sessions, "shift_logs" to summary.shiftLogs, "partial" to summary.partial, "failed" to summary.failed, "bytes" to file.length()),
                )
                val uri = FileProvider.getUriForFile(app, "${app.packageName}.export", file)
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "application/zip"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    clipData = ClipData.newRawUri(file.name, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                main.post {
                    done()
                    activity.startActivity(Intent.createChooser(send, activity.getString(R.string.devtools_share_title)))
                }
            } catch (t: Exception) {
                telemetry.error("diagnostics_export_failed", t)
                main.post {
                    done()
                    Toast.makeText(app, R.string.devtools_export_failed, Toast.LENGTH_LONG).show()
                }
            }
        }, "fv-export").start()
    }

    /** This process's own logcat (an app may read its own lines): the FieldVoice telemetry, bench samples included. */
    private fun ownLogcat(): ByteArray {
        val p = ProcessBuilder("logcat", "-d", "-v", "threadtime", "--pid", Process.myPid().toString()).redirectErrorStream(true).start()
        return p.inputStream.use { it.readBytes() }.also { p.waitFor() }
    }
}
