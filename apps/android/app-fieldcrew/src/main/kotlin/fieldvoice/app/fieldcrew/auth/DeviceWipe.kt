package fieldvoice.app.fieldcrew.auth

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.util.Log
import fieldvoice.app.fieldcrew.R
import fieldvoice.capture.sdk.CaptureSdk
import fieldvoice.sync.connect.ServerConnection
import fieldvoice.sync.connect.ServerTrust
import fieldvoice.sync.trust.RemoteWipe
import fieldvoice.sync.trust.WipeAckClient
import fieldvoice.sync.trust.WipeCommand
import fieldvoice.sync.trust.WipeOrder
import fieldvoice.sync.trust.WipeSteps
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Remote wipe on this phone (10 §6.6, T8.19). An order heard on a refused call or the stream's end frame
 * is run on one background thread; [RemoteWipe] verifies it against the pinned org key first, so a forged
 * or misdirected order erases nothing.
 *
 * What survives the wipe, in no_backup: `wiped.json` (when, and that it was a remote wipe: no user, org or
 * content) and, while the server hasn't heard it, `wipe-ack.json` (the server address, its pinned
 * certificate and the signed ack). The ack is sent again at each start until the server takes it.
 */
object DeviceWipe {
    private const val TAG = "FvWipe"
    private const val CHANNEL = "account"
    private const val NOTICE_ID = 0x5750 // "WP"
    private const val PENDING = "wipe-ack.json"
    private const val RECORD = "wiped.json"
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "fv-wipe") }

    /** For `ApiClients(wipes = …)` and `CaptureSdkConfig.onWipe`: returns at once. */
    fun order(context: Context, order: WipeOrder) {
        val app = context.applicationContext
        worker.execute {
            val graph = AuthGraph.get(app)
            if (graph == null) {
                Log.w(TAG, "wipe order with no server: ignored")
                return@execute
            }
            val outcome = graph.remoteWipe(AndroidWipeSteps(app, graph.connection, graph.http)).execute(order)
            Log.i(TAG, "wipe: ${outcome::class.simpleName}")
        }
    }

    /** At start: an ack a wipe couldn't send goes now. Blocking; call off the main thread. */
    fun sendPending(context: Context) {
        val file = File(context.noBackupFilesDir, PENDING)
        if (!file.exists()) return
        val pending = runCatching { JSONObject(file.readText()) }.getOrNull()
        val connection = pending?.let {
            runCatching { ServerConnection(it.getString("origin").toHttpUrl(), it.optString("anchor").takeIf { a -> a.isNotEmpty() }) }.getOrNull()
        }
        if (pending == null || connection == null) {
            file.delete() // unreadable: nothing to send
            return
        }
        val http = ServerTrust.apply(OkHttpClient.Builder(), connection).connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
        if (WipeAckClient(http).send(connection.authConfig.apiBaseUrl, pending.getString("ack"))) file.delete()
    }

    /** When this phone was last wiped by its organization, if it was (ISO-8601). */
    fun wipedAt(context: Context): String? =
        runCatching { JSONObject(File(context.noBackupFilesDir, RECORD).readText()).getString("wiped_at") }.getOrNull()

    internal class AndroidWipeSteps(
        private val app: Context,
        private val connection: ServerConnection,
        private val http: OkHttpClient,
    ) : WipeSteps {
        override fun stopCapture() = CaptureSdk.haltForWipe()

        override fun cancelWork() {
            // CaptureSdk.haltForWipe cancelled WorkManager's jobs; the sign-in notice goes too.
            SignInNotifier.cancel(app)
        }

        override fun eraseData() {
            app.databaseList().forEach { app.deleteDatabase(it) }
            val roots = listOfNotNull(app.filesDir, app.noBackupFilesDir, app.cacheDir, app.codeCacheDir, File(app.dataDir, "shared_prefs")) +
                app.getExternalFilesDirs(null).filterNotNull() + app.externalCacheDirs.filterNotNull()
            roots.forEach { root -> root.listFiles()?.forEach { it.deleteRecursively() } }
        }

        override fun eraseKeys() {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            ks.aliases().toList().forEach { runCatching { ks.deleteEntry(it) } }
        }

        override fun sendAck(ack: String): Boolean {
            val client = WipeAckClient(http)
            for (wait in longArrayOf(0, 2_000, 5_000)) {
                Thread.sleep(wait)
                if (client.send(connection.authConfig.apiBaseUrl, ack)) return true
            }
            return false
        }

        override fun keepAck(ack: String) {
            val body = JSONObject().put("origin", connection.origin.toString()).put("ack", ack)
            connection.anchorSha256?.let { body.put("anchor", it) }
            File(app.noBackupFilesDir, PENDING).writeText(body.toString())
        }

        override fun finish(command: WipeCommand) {
            File(app.noBackupFilesDir, RECORD).writeText(JSONObject().put("wiped_at", java.time.Instant.now().toString()).put("by", "remote_wipe").toString())
            notice()
            AuthGraph.reset()
            // A fresh process finds no server, no account and no data: the connect screen comes first.
            android.os.Process.killProcess(android.os.Process.myPid())
        }

        private fun notice() {
            val nm = app.getSystemService(NotificationManager::class.java) ?: return
            nm.createNotificationChannel(NotificationChannel(CHANNEL, app.getString(R.string.auth_channel_name), NotificationManager.IMPORTANCE_DEFAULT))
            val n = Notification.Builder(app, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
                .setContentTitle(app.getString(R.string.wipe_title))
                .setContentText(app.getString(R.string.wipe_text))
                .setStyle(Notification.BigTextStyle().bigText(app.getString(R.string.wipe_text)))
                .setVisibility(Notification.VISIBILITY_PUBLIC) // nothing in it to hide
                .build()
            runCatching { nm.notify(NOTICE_ID, n) }
        }
    }
}
