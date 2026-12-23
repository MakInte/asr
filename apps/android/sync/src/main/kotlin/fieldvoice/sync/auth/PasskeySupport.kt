package fieldvoice.sync.auth

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/**
 * Whether this phone may be able to keep a passkey, so fingerprint sign-in is worth offering (T8.8).
 *
 * On Android a passkey is kept by a credential provider, not by the app or the browser: Google Password
 * Manager (Google Play services, and on most phones a Google account), Samsung Pass, or since Android 14 any
 * provider the phone allows. A utility phone set up without Google Play services and older than Android 14
 * has none, so the offer would only lead to an error page. Elsewhere the answer is "maybe": whether a
 * provider is set up isn't visible to an app, so the setup itself tells ([SignInFlow.Step.PasskeyDone]).
 */
object PasskeySupport {
    const val PLAY_SERVICES = "com.google.android.gms"

    /** Android 14 (API 34) lets the person pick any passkey provider, not only Google's. */
    const val ANY_PROVIDER_SDK = 34

    fun maybe(sdk: Int, playServices: Boolean): Boolean = playServices || sdk >= ANY_PROVIDER_SDK

    fun maybe(context: Context): Boolean = maybe(Build.VERSION.SDK_INT, installed(context, PLAY_SERVICES))

    private fun installed(context: Context, pkg: String): Boolean = try {
        context.packageManager.getApplicationInfo(pkg, 0).enabled
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }
}
