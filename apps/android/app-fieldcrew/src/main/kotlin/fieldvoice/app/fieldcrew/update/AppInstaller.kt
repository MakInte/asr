package fieldvoice.app.fieldcrew.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.IntentCompat
import fieldvoice.app.fieldcrew.R
import fieldvoice.capture.sdk.CaptureSdk
import java.io.File

/**
 * Hands a checked APK (AppUpdates, T8.11) to Android's package installer. The session is bound to this app's
 * own package name, and Android refuses a build signed by another key, so only a genuine update installs.
 * Android always asks the user first ([InstallStatusReceiver] opens its prompt).
 */
object AppInstaller {
    /** False until the user lets this app install updates (Settings › Install unknown apps). */
    fun allowed(context: Context): Boolean = context.packageManager.canRequestPackageInstalls()

    fun openPermissionSettings(context: Context) {
        context.startActivity(
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    /** Blocking: copies [apk] into an install session. Call off the main thread. */
    fun install(context: Context, apk: File) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(apk.length())
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            try {
                apk.inputStream().use { input ->
                    session.openWrite("rscribe.apk", 0, apk.length()).use { out ->
                        input.copyTo(out)
                        session.fsync(out)
                    }
                }
                // Mutable: the installer adds the status and, for a prompt, the intent to show.
                val status = PendingIntent.getBroadcast(
                    context, id, Intent(context, InstallStatusReceiver::class.java).setPackage(context.packageName),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                )
                session.commit(status.intentSender)
            } catch (e: Exception) {
                session.abandon()
                throw e
            }
        }
    }
}

/** Not exported: only the installer, through this app's own PendingIntent, sends to it. */
class InstallStatusReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION ->
                IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)?.let {
                    context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            PackageInstaller.STATUS_SUCCESS -> CaptureSdk.telemetry.event("update_installed")
            else -> {
                // The user said no, or Android refused the file (another signer, an older build, no room).
                CaptureSdk.telemetry.event("update_not_installed", mapOf("status" to status))
                if (status != PackageInstaller.STATUS_FAILURE_ABORTED) {
                    Toast.makeText(context, R.string.update_install_failed, Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}
