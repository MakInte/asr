package fieldvoice.security

import com.google.crypto.tink.InsecureSecretKeyAccess
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.StreamingAead
import com.google.crypto.tink.TinkProtoKeysetFormat
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.core.security.KeyLockedException
import fieldvoice.core.security.UploadRecipient
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import javax.crypto.KeyAgreement
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun p256(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

private fun ecdh(kp: KeyPair, peer: ByteArray): ByteArray = KeyAgreement.getInstance("ECDH").run {
    init(kp.private)
    doPhase(Hpke.publicKey(peer), true)
    generateSecret()
}

/** K_read without Android: the private half refuses while [locked], as `setUnlockedDeviceRequired` does. */
class MemoryReadKey : ReadKey {
    private var kp: KeyPair? = null
    var locked = false
    var agreements = 0
        private set

    override fun publicKey(): ByteArray = Hpke.point((kp ?: p256().also { kp = it }).public as ECPublicKey)

    override fun agree(peer: ByteArray): ByteArray {
        if (locked) throw KeyLockedException("locked")
        agreements++
        return ecdh(checkNotNull(kp), peer)
    }

    override fun delete() {
        kp = null
    }
}

/** T5.7, 10 §4.3: hardened Session keys are sealed to K_read and the org's upload key. */
class HardenedKeyProviderTest {
    @get:Rule val tmp = TemporaryFolder()

    private val wrap = MemoryWrappingKey()
    private val read = MemoryReadKey()
    private val org = p256()
    private val orgKey = UploadRecipient("k".repeat(43), Hpke.point(org.public as ECPublicKey))
    private var pinned: UploadRecipient? = orgKey
    private val dekDir get() = File(tmp.root, "keys/keysets/${KeystoreWrappingKey.DEFAULT_USER}.dek")

    /** A new provider over the same files: what a process restart sees. */
    private fun provider() = TinkKeyProvider(File(tmp.root, "keys"), wrap, hardened = HardenedKeys(read) { pinned })

    private fun write(p: KeyProvider, name: String, data: ByteArray, sid: String = SID): File =
        File(tmp.root, "$sid-${name.replace('/', '_')}").also { f -> StreamingFileCipher(p).openAppend(f, sessionAad(name, sid)).use { it.write(data) } }

    private fun readBack(p: KeyProvider, f: File, name: String, sid: String = SID) =
        StreamingFileCipher(p).openRead(f, sessionAad(name, sid)).use { it.readBytes() }

    @Test fun `capture writes while locked, a restarted process reads only after unlock`() {
        read.locked = true
        val p = provider()
        val f = write(p, "audio/0001.flac", bytes(200_000))
        assertContentEquals(bytes(200_000), readBack(p, f, "audio/0001.flac")) // same process: the key it made
        assertEquals(0, read.agreements)

        val restarted = provider()
        assertFailsWith<KeyLockedException> { readBack(restarted, f, "audio/0001.flac") }
        assertFailsWith<KeyLockedException> { StreamingFileCipher(restarted).recoverTruncated(f, sessionAad("audio/0001.flac")) }
        assertTrue(f.length() > 200_000, "a locked recovery must not cut anything")

        read.locked = false
        assertContentEquals(bytes(200_000), readBack(restarted, f, "audio/0001.flac"))
        assertEquals(setOf("$SCOPE.hpke"), dekDir.list()!!.toSet())
    }

    @Test fun `a key opened with K_read is not kept, so locking again closes it`() {
        val f = write(provider(), "events.jsonl", bytes(500))
        val later = provider()
        readBack(later, f, "events.jsonl")
        read.locked = true
        assertFailsWith<KeyLockedException> { readBack(later, f, "events.jsonl") }
    }

    @Test fun `the upload wrap opens with the org key to the key that reads the files`() {
        read.locked = true
        val p = provider()
        val f = write(p, "audio/0001.flac", bytes(70_000, 3))
        val enc = assertNotNull(p.uploadWrap(KeyScope.session(SID)))
        assertEquals(SessionManifest.Enc.ALG, enc.alg)
        assertEquals(orgKey.kid, enc.kid)

        // What the server does (T5.8): HPKE-open with its private key, then read the FVE1 records.
        val keyset = Hpke.open(orgKey.publicKey, Base64.getUrlDecoder().decode(enc.wrappedDek), SessionManifest.Enc.info(SID)) { ecdh(org, it) }
        val aead = TinkProtoKeysetFormat.parseKeyset(keyset, InsecureSecretKeyAccess.get()).getPrimitive(RegistryConfiguration.get(), StreamingAead::class.java)
        val server = object : KeyProvider {
            override fun streamingKey(scope: KeyScope, create: Boolean) = aead
            override fun deleteKey(scope: KeyScope) = Unit
            override fun dbPassphrase() = ByteArray(32)
            override fun wipe() = Unit
        }
        assertContentEquals(bytes(70_000, 3), readBack(server, f, "audio/0001.flac"))
    }

    @Test fun `shift logs and Sessions made before an upload key is pinned stay baseline`() {
        pinned = null
        val p = provider()
        write(p, "events.jsonl", bytes(10))
        assertNull(p.uploadWrap(KeyScope.session(SID)))
        pinned = orgKey
        val shift = File(tmp.root, "shift.jsonl")
        StreamingFileCipher(p).openAppend(shift, "fv1|shift|$SID2|shift.jsonl".toByteArray()).use { it.write(bytes(10)) }
        assertEquals(setOf("$SCOPE.pb", "shift-$SID2.pb"), dekDir.list()!!.toSet())

        read.locked = true
        val f = write(provider(), "events.jsonl", bytes(10), sid = SID) // existing baseline key: still readable locked
        assertContentEquals(bytes(10), readBack(provider(), f, "events.jsonl"))
    }

    @Test fun `deleting the key shreds a hardened Session`() {
        val p = provider()
        val f = write(p, "events.jsonl", bytes(100))
        p.deleteKey(KeyScope.session(SID))
        assertFalse(File(dekDir, "$SCOPE.hpke").exists())
        assertNull(p.uploadWrap(KeyScope.session(SID)))
        assertFailsWith<KeyUnavailableException> { readBack(provider(), f, "events.jsonl") }
    }

    @Test fun `a sealed key moved to another Session doesn't open`() {
        val p = provider()
        write(p, "events.jsonl", bytes(100))
        val f2 = write(p, "events.jsonl", bytes(100, 2), sid = SID2)
        File(dekDir, "$SCOPE.hpke").copyTo(File(dekDir, "session-$SID2.hpke"), overwrite = true)
        // Not locked: damaged (KeyUnavailableException and KeyLockedException are distinct types).
        assertFailsWith<KeyUnavailableException> { readBack(provider(), f2, "events.jsonl", sid = SID2) }
    }

    @Test fun `wipe deletes K_read too`() {
        val p = provider()
        val before = read.publicKey()
        write(p, "events.jsonl", bytes(10))
        p.wipe()
        assertFalse(before.contentEquals(read.publicKey()))
    }

    private companion object {
        const val SCOPE = "session-$SID"
    }
}
