package fieldvoice.app.fieldcrew

import android.app.Application
import dagger.hilt.android.HiltAndroidApp
import fieldvoice.app.fieldcrew.auth.AuthGraph
import fieldvoice.capture.sdk.CaptureSdk
import fieldvoice.capture.sdk.CaptureSdkConfig
import fieldvoice.core.model.session.SessionManifest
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
                enrolment = { AuthGraph.get(this).enrolledIdentity() },
                // The upload-only slot (12 R5/R6): the only credential the uploader holds (T2.6).
                uploadClient = { AuthGraph.get(this).clients.upload },
            ),
        )
        ShiftWidgetUpdater.install(this)
    }
}
