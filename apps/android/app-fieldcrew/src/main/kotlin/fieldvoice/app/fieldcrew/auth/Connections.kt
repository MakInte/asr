package fieldvoice.app.fieldcrew.auth

import android.content.Context
import android.content.RestrictionsManager
import android.util.Log
import fieldvoice.app.fieldcrew.BuildConfig
import fieldvoice.app.fieldcrew.R
import fieldvoice.security.AndroidSecurity
import fieldvoice.sync.auth.DeviceEnrolment
import fieldvoice.sync.auth.TokenSlot
import fieldvoice.sync.connect.ConnectionStore
import fieldvoice.sync.connect.CurrentConnection
import fieldvoice.sync.connect.InvalidServerAddress
import fieldvoice.sync.connect.ProbeResult
import fieldvoice.sync.connect.ServerConnection
import fieldvoice.sync.connect.ServerProbe
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Which Birdseye appliance this phone uses (ConnectionStore has the rules). A device manager sets it with
 * the managed configuration in `res/xml/app_restrictions.xml` (`server_url`, `server_certificate_sha256`);
 * without one, the user types it on the connect screen. Debug builds default to the dev stack.
 */
object Connections {
    private const val TAG = "FvConnect"
    const val KEY_URL = "server_url"
    const val KEY_CERT = "server_certificate_sha256"

    private fun store(context: Context) = ConnectionStore(AndroidSecurity.create(context.applicationContext).secrets)

    private fun registered(context: Context) = DeviceEnrolment.registered(AndroidSecurity.create(context.applicationContext).secrets)

    /** The device manager's choice, if it set a usable one. */
    fun managed(context: Context): ServerConnection? {
        val rm = context.getSystemService(RestrictionsManager::class.java) ?: return null
        val b = rm.applicationRestrictions
        val url = b.getString(KEY_URL)?.takeIf { it.isNotBlank() } ?: return null
        return try {
            ServerConnection.parse(url, b.getString(KEY_CERT)?.takeIf { it.isNotBlank() }, allowLoopbackHttp = BuildConfig.DEBUG)
        } catch (e: InvalidServerAddress) {
            Log.w(TAG, "managed configuration ignored: ${e.message}")
            null
        }
    }

    private fun buildDefault(context: Context): ServerConnection? =
        context.getString(R.string.fv_public_url).takeIf { it.isNotBlank() }
            ?.let { runCatching { ServerConnection.parse(it, allowLoopbackHttp = BuildConfig.DEBUG) }.getOrNull() }

    fun current(context: Context): CurrentConnection? {
        val store = store(context)
        val managed = managed(context)
        val registered = registered(context)
        if (store.managedIgnored(managed, registered)) Log.w(TAG, "managed server ignored: this phone is registered with another")
        return store.current(managed, registered, buildDefault(context))
    }

    /** Whether [connection] is a Birdseye appliance this phone can trust. Blocking. */
    fun probe(connection: ServerConnection): ProbeResult =
        ServerProbe(OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build())
            .probe(connection)

    /** Parses what the user typed; debug builds may name the dev stack over loopback http. */
    fun parse(address: String): ServerConnection = ServerConnection.parse(address, allowLoopbackHttp = BuildConfig.DEBUG)

    /** Keeps [connection] (the user confirmed it on the connect screen) and rebuilds the sign-in wiring. */
    fun save(context: Context, connection: ServerConnection) {
        val secrets = AndroidSecurity.create(context.applicationContext).secrets
        val store = ConnectionStore(secrets)
        // Tokens from another server's realm are worthless there; drop them rather than refresh against this one.
        if (store.saved()?.origin != connection.origin) TokenSlot.entries.forEach { secrets.remove(it.secretName) }
        store.save(connection)
        AuthGraph.reset()
    }
}
