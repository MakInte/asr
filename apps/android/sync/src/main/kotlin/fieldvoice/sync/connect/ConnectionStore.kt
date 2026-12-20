package fieldvoice.sync.connect

import fieldvoice.core.security.SecretStore
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** The connection in force, and whether this phone's user may change it. */
data class CurrentConnection(val connection: ServerConnection, val changeable: Boolean, val managed: Boolean)

/**
 * Keeps the chosen [ServerConnection] in the encrypted secret store, beside the registration it leads to,
 * and decides which one applies:
 *
 * 1. Once the phone is registered, the saved one: tokens, the device key's registration and the pinned
 *    receipt key belong to that server. A managed configuration that names another is ignored
 *    ([managedIgnored]); moving a registered phone means clearing the app's data.
 * 2. Else a valid managed configuration (the device manager's), saved so it holds when the device manager
 *    goes quiet. The user can't change it.
 * 3. Else the one the user saved.
 * 4. Else the build's default (debug builds: the dev stack through `adb reverse`).
 */
class ConnectionStore(private val store: SecretStore) {
    fun saved(): ServerConnection? {
        val origin = runCatching { store.get(ORIGIN) }.getOrNull()?.toHttpUrlOrNull() ?: return null
        val anchor = runCatching { store.get(ANCHOR) }.getOrNull()
        return runCatching { ServerConnection(origin, anchor) }.getOrNull()
    }

    fun save(connection: ServerConnection) {
        store.put(ORIGIN, connection.origin.toString())
        connection.anchorSha256?.let { store.put(ANCHOR, it) } ?: store.remove(ANCHOR)
    }

    fun current(managed: ServerConnection?, registered: Boolean, buildDefault: ServerConnection?): CurrentConnection? {
        val saved = saved()
        if (registered && saved != null) return CurrentConnection(saved, changeable = false, managed = managed == saved)
        if (managed != null) {
            if (managed != saved) save(managed)
            return CurrentConnection(managed, changeable = false, managed = true)
        }
        if (saved != null) return CurrentConnection(saved, changeable = !registered, managed = false)
        return buildDefault?.let { CurrentConnection(it, changeable = !registered, managed = false) }
    }

    /** A managed configuration that can't apply because the phone is registered elsewhere. */
    fun managedIgnored(managed: ServerConnection?, registered: Boolean): Boolean {
        val saved = saved()
        return managed != null && registered && saved != null && managed != saved
    }

    companion object {
        private const val ORIGIN = "server.origin"
        private const val ANCHOR = "server.anchor_sha256"
    }
}
