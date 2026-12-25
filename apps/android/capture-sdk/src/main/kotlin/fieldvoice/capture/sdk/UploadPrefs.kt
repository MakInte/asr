package fieldvoice.capture.sdk

import android.content.Context

/**
 * The worker's upload choice (08 §3.5), in private SharedPreferences: Wi-Fi-only holds Sessions that aren't
 * urgent until an unmetered network; urgent Sessions ignore it (T3.6). Off (any network) by default.
 */
object UploadPrefs {
    private const val PREFS = "fv_upload"
    private const val KEY_WIFI_ONLY = "wifi_only"

    fun wifiOnly(context: Context): Boolean = prefs(context).getBoolean(KEY_WIFI_ONLY, false)

    fun setWifiOnly(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY_WIFI_ONLY, on).apply()
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
