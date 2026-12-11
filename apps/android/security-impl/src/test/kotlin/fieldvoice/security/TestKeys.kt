package fieldvoice.security

import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.PredefinedAeadParameters
import java.io.File

/** In-memory stand-in for the Keystore key: same role, no Android. */
class MemoryWrappingKey : WrappingKey {
    private var aead: Aead? = null
    var deleted = 0
        private set

    override fun aead(create: Boolean): Aead? {
        aead?.let { return it }
        if (!create) return null
        Tink.init()
        return KeysetHandle.generateNew(PredefinedAeadParameters.AES256_GCM, RegistryConfiguration.get())
            .getPrimitive(RegistryConfiguration.get(), Aead::class.java)
            .also { aead = it }
    }

    override fun delete() {
        aead = null
        deleted++
    }
}

const val SID = "01JF0000000000000000000000"
const val SID2 = "01JF0000000000000000000001"

fun sessionAad(name: String, sid: String = SID) = "fv1|$sid|$name".toByteArray()

fun provider(root: File, wrap: WrappingKey = MemoryWrappingKey()) = TinkKeyProvider(File(root, "keys"), wrap)

fun bytes(n: Int, seed: Int = 1) = ByteArray(n) { ((it * 31 + seed * 7) xor (it ushr 8)).toByte() }
