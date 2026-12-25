package fieldvoice.app.fieldcrew

import android.app.Application
import dagger.hilt.android.HiltAndroidApp
import fieldvoice.app.fieldcrew.auth.AuthGraph
import fieldvoice.app.fieldcrew.auth.DeviceWipe
import fieldvoice.app.fieldcrew.devtools.DevTools
import fieldvoice.capture.sdk.CaptureSdk
import fieldvoice.capture.sdk.CaptureSdkConfig
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.core.telemetry.RecentLogTelemetry
import fieldvoice.security.LogcatTelemetry
import fieldvoice.ui.widget.ShiftWidgetUpdater

@HiltAndroidApp
class FieldCrewApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CaptureSdk.configure(
            this,
            CaptureSdkConfig(
                tool = SessionManifest.Tool("fieldcrew", packageManager.getPackageInfo(packageName, 0).versionName ?: "0", "utility.v1"),
                // The notice text and its version live together in strings.xml (T2.8).
                consentNoticeVersion = getString(R.string.consent_notice_version),
                // Signed-in user and registered device id, read at each shift start (T2.5).
                enrolment = { AuthGraph.get(this)?.enrolledIdentity() },
                // The upload-only slot (12 R5/R6): the only credential the uploader holds (T2.6).
                uploadClient = { AuthGraph.get(this)?.clients?.upload },
                // Signs manifests with the device key and checks receipts against the pinned org key (T5.4).
                uploadTrust = { AuthGraph.get(this)?.uploadTrust() },
                // The read slot, for the result fetch and push-token workers only (T4.2).
                readClient = { AuthGraph.get(this)?.clients?.read },
                // A revoked device's wipe order from the stream's end frame (T8.19); verified before anything goes.
                onWipe = { DeviceWipe.order(this, it) },
                // Bench build only (T1.10, 08 §9.4): the 5-min battery sampler. Null in debug and release.
                bench = DevTools.bench,
                // T6.21: keeps the newest redacted log lines for "Report a problem"; logcat as before.
                telemetry = RecentLogTelemetry(LogcatTelemetry()),
            ),
        )
        ShiftWidgetUpdater.install(this)
        // A wipe's ack the server didn't get (T8.19) goes at the next start.
        Thread({ runCatching { DeviceWipe.sendPending(this) } }, "fv-wipe-ack").start()
    }
}
