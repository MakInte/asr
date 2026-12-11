package fieldvoice.app.fieldcrew

import android.app.Application
import dagger.hilt.android.HiltAndroidApp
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
            ),
        )
        ShiftWidgetUpdater.install(this)
    }
}
