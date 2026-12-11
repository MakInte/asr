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
        CaptureSdk.configure(this, CaptureSdkConfig(tool = SessionManifest.Tool("fieldcrew", packageManager.getPackageInfo(packageName, 0).versionName ?: "0", "utility.v1")))
        ShiftWidgetUpdater.install(this)
    }
}
