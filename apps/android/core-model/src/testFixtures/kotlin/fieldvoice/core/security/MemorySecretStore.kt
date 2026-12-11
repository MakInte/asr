package fieldvoice.core.security

import java.io.IOException

/** In-memory [SecretStore] for tests. [failReads] makes every stored value unreadable, like a lost wrapping key. */
class MemorySecretStore : SecretStore {
    private val values = linkedMapOf<String, String>()
    var failReads = false

    @Synchronized
    override fun get(name: String): String? {
        SecretStore.checkName(name)
        val v = values[name] ?: return null
        if (failReads) throw IOException("secret $name unreadable")
        return v
    }

    @Synchronized
    override fun put(name: String, value: String) {
        values[SecretStore.checkName(name)] = value
    }

    @Synchronized
    override fun remove(name: String) {
        values.remove(name)
    }

    @Synchronized
    fun names(): Set<String> = values.keys.toSet()
}
