package fieldvoice.ui.security

import android.app.Activity
import android.os.Build
import android.view.WindowManager
import fieldvoice.core.security.ScreenPolicy

/**
 * Screen exposure (08 §10 `ScreenPolicy`, 10 §4.7, SEC-12, T2.10). Every Activity that shows content
 * (Sessions, transcripts, audio, review) calls [apply] in `onCreate`, before `setContent`:
 * `FLAG_SECURE` keeps it out of screenshots, screen recording, casting and the Recents thumbnail, and
 * on 33+ `setRecentsScreenshotEnabled(false)` stops the Recents snapshot as well. Compose dialogs and
 * popups get their own window: give them `SecureFlagPolicy.SecureOn` (10 §4.7, MASTG-TEST-0294).
 */
object SecureScreen {
    fun apply(activity: Activity, policy: ScreenPolicy = ScreenPolicy.SECURE) {
        val secure = policy.secureWindow()
        if (secure) {
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) activity.setRecentsScreenshotEnabled(!secure)
    }
}
