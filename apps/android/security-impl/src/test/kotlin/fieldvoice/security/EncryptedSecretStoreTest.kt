package fieldvoice.security

import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EncryptedSecretStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private val wrap = MemoryWrappingKey()
    private fun store(dir: File = File(tmp.root, "secrets")) = EncryptedSecretStore(dir, wrap)

    @Test fun `values round-trip across instances and are not stored in clear`() {
        val token = "eyJhbGciOiJSUzI1NiJ9.refresh-token-value"
        store().put("auth.upload", """{"refreshToken":"$token"}""")
        assertEquals("""{"refreshToken":"$token"}""", store().get("auth.upload"))
        val raw = File(tmp.root, "secrets/auth.upload.enc").readBytes()
        assertEquals("FVS1", raw.copyOfRange(0, 4).decodeToString())
        assertFalse(String(raw, Charsets.ISO_8859_1).contains("refresh-token-value"))
        assertNull(store().get("auth.read"))
        assertFalse(File(tmp.root, "secrets/auth.upload.enc.tmp").exists())
    }

    @Test fun `put replaces, remove deletes, clear deletes everything`() {
        val s = store()
        s.put("auth.read", "a")
        s.put("auth.read", "b")
        assertEquals("b", s.get("auth.read"))
        s.remove("auth.read")
        assertNull(s.get("auth.read"))
        s.remove("auth.read")
        s.put("device.id", "d")
        s.clear()
        assertNull(s.get("device.id"))
    }

    @Test fun `swapped files, a lost wrapping key and garbage are unreadable, not silently empty`() {
        val s = store()
        s.put("auth.read", "read-rt")
        s.put("auth.upload", "upload-rt")
        val dir = File(tmp.root, "secrets")
        File(dir, "auth.read.enc").copyTo(File(dir, "auth.upload.enc"), overwrite = true)
        assertFailsWith<KeyUnavailableException> { s.get("auth.upload") } // AAD binds the value to its name
        File(dir, "device.id.enc").writeText("plain")
        assertFailsWith<KeyUnavailableException> { s.get("device.id") }
        wrap.delete()
        assertFailsWith<KeyUnavailableException> { s.get("auth.read") }
    }

    @Test fun `names are file-name safe`() {
        assertFailsWith<IllegalArgumentException> { store().put("../x", "v") }
        assertFailsWith<IllegalArgumentException> { store().get("Auth") }
        assertTrue(runCatching { store().put("a.b_c-1", "v") }.isSuccess)
    }

    @Test fun `ES256 DER signatures convert to the 64-byte JOSE form`() {
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        repeat(50) { i ->
            val data = "proof-$i".toByteArray()
            val der = Signature.getInstance("SHA256withECDSA").run { initSign(pair.private); update(data); sign() }
            val jose = Es256.derToJose(der)
            assertEquals(64, jose.size)
            val ok = Signature.getInstance("SHA256withECDSAinP1363Format").run { initVerify(pair.public); update(data); verify(jose) }
            assertTrue(ok, "signature $i")
        }
        assertFailsWith<IllegalArgumentException> { Es256.derToJose(ByteArray(10)) }
    }
}
