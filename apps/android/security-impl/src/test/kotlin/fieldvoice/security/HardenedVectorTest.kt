package fieldvoice.security

import com.google.crypto.tink.InsecureSecretKeyAccess
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.StreamingAead
import com.google.crypto.tink.TinkProtoKeysetFormat
import fieldvoice.core.model.session.SessionManifest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Test
import java.io.File
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.crypto.KeyAgreement
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * T5.8: `schemas/fixtures/hardened/session.json`, one hardened Session as the phone makes it: the upload
 * key (a test-only key pair), the manifest `enc` block, the Tink keyset it wraps and two package files in
 * the FVE1 record format (default records, and one record of several Tink segments). The server's
 * decryptor (services/api `fve1.py`, `hpke.py`) must read it back to the same bytes.
 *
 * Written once when missing (delete it to make a new one); every run checks this side still reads it.
 */
class HardenedVectorTest {
    private val file = File(System.getProperty("fieldvoice.schemasDir") ?: error("fieldvoice.schemasDir not set"), "fixtures/hardened/session.json")
    private val b64 = Base64.getEncoder()
    private val unb64 = Base64.getDecoder()

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun plain(n: Int, seed: Int) = "fLaC".toByteArray() + ByteArray(n - 4) { ((it * 131 + seed) xor (it ushr 7)).toByte() }

    private class Fixed(private val key: StreamingAead) : KeyProvider {
        override fun streamingKey(scope: KeyScope, create: Boolean) = key
        override fun deleteKey(scope: KeyScope) = Unit
        override fun dbPassphrase() = ByteArray(32)
        override fun wipe() = Unit
    }

    private fun aad(name: String) = "fv1|$SID|$name".toByteArray()

    private fun write() {
        Tink.init()
        val org = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val point = Hpke.point(org.public as ECPublicKey)
        val x = Base64.getUrlEncoder().withoutPadding().encodeToString(point.copyOfRange(1, 33))
        val y = Base64.getUrlEncoder().withoutPadding().encodeToString(point.copyOfRange(33, 65))
        val kid = Base64.getUrlEncoder().withoutPadding().encodeToString(
            MessageDigest.getInstance("SHA-256").digest("""{"crv":"P-256","kty":"EC","x":"$x","y":"$y"}""".toByteArray()),
        )
        val handle = KeysetHandle.generateNew(TinkKeyProvider.STREAMING_PARAMS, RegistryConfiguration.get())
        val keyset = TinkProtoKeysetFormat.serializeKeyset(handle, InsecureSecretKeyAccess.get())
        val key = handle.getPrimitive(RegistryConfiguration.get(), StreamingAead::class.java)
        val wrapped = Hpke.seal(point, keyset, SessionManifest.Enc.info(SID))
        val enc = SessionManifest.Enc.of(kid, Base64.getUrlEncoder().withoutPadding().encodeToString(wrapped))

        val tmp = File.createTempFile("fve1", ".bin")
        val files = buildJsonArray {
            for ((name, size, recordBytes) in listOf(Triple("audio/0001.flac", 70_000, StreamingFileCipher.DEFAULT_RECORD_BYTES), Triple("audio/0002.flac", 140_000, 1 shl 20))) {
                val p = plain(size, size)
                StreamingFileCipher(Fixed(key), recordBytes).openAppend(tmp, aad(name)).use { it.write(p) }
                add(buildJsonObject {
                    put("file", name)
                    put("bytes", p.size)
                    put("sha256", sha(p))
                    put("fve1", b64.encodeToString(tmp.readBytes()))
                })
            }
        }
        tmp.delete()
        val doc = buildJsonObject {
            put("description", "T5.8 test vector, made by apps/android security-impl HardenedVectorTest. Test-only keys: never use them for anything else.")
            put("session_id", SID)
            put("upload_key", buildJsonObject {
                put("kid", kid)
                put("jwk", buildJsonObject { put("kty", "EC"); put("crv", "P-256"); put("x", x); put("y", y) })
                put("private_pkcs8", b64.encodeToString(org.private.encoded))
            })
            put("enc", buildJsonObject {
                put("alg", enc.alg); put("kid", enc.kid); put("wrapped_dek", enc.wrappedDek)
                put("dek_format", enc.dekFormat); put("file_format", enc.fileFormat)
            })
            put("keyset", b64.encodeToString(keyset))
            put("files", files)
        }
        file.parentFile.mkdirs()
        file.writeText(Json { prettyPrint = true }.encodeToString(JsonObject.serializer(), doc) + "\n")
    }

    @Test fun `the hardened vector reads back on this side`() {
        if (!file.exists()) write()
        Tink.init()
        val doc = Json.parseToJsonElement(file.readText()).jsonObject
        val sid = doc["session_id"]!!.jsonPrimitive.content
        assertEquals(SID, sid)
        val keyset = unb64.decode(doc["keyset"]!!.jsonPrimitive.content)

        // The wrapped key opens with the upload key to exactly that keyset.
        val up = doc["upload_key"]!!.jsonObject
        val priv = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(unb64.decode(up["private_pkcs8"]!!.jsonPrimitive.content)))
        val jwk = up["jwk"]!!.jsonObject
        val dec = Base64.getUrlDecoder()
        val point = byteArrayOf(4) + dec.decode(jwk["x"]!!.jsonPrimitive.content) + dec.decode(jwk["y"]!!.jsonPrimitive.content)
        val wrapped = dec.decode(doc["enc"]!!.jsonObject["wrapped_dek"]!!.jsonPrimitive.content)
        val opened = Hpke.open(point, wrapped, SessionManifest.Enc.info(sid)) { peer ->
            KeyAgreement.getInstance("ECDH").run { init(priv); doPhase(Hpke.publicKey(peer), true); generateSecret() }
        }
        assertContentEquals(keyset, opened)

        val key = TinkProtoKeysetFormat.parseKeyset(keyset, InsecureSecretKeyAccess.get()).getPrimitive(RegistryConfiguration.get(), StreamingAead::class.java)
        val tmp = File.createTempFile("fve1", ".bin")
        for (f in doc["files"]!!.jsonArray.map { it.jsonObject }) {
            tmp.writeBytes(unb64.decode(f["fve1"]!!.jsonPrimitive.content))
            val p = StreamingFileCipher(Fixed(key)).openRead(tmp, aad(f["file"]!!.jsonPrimitive.content)).use { it.readBytes() }
            assertEquals(f["sha256"]!!.jsonPrimitive.content, sha(p))
            assertEquals(f["bytes"]!!.jsonPrimitive.content.toInt(), p.size)
        }
        tmp.delete()
    }

    private companion object {
        const val SID = "01JF0000000000000000000058"
    }
}
