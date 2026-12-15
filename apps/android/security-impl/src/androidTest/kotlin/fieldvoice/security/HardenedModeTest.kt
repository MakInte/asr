package fieldvoice.security

import android.content.Context
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.crypto.tink.InsecureSecretKeyAccess
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.StreamingAead
import com.google.crypto.tink.TinkProtoKeysetFormat
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.core.security.KeyLockedException
import fieldvoice.core.security.UploadRecipient
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import javax.crypto.KeyAgreement

/**
 * T5.7 on a real Keystore (API 35+), with a PIN the test sets and removes: with the phone locked, a
 * Session is captured and is ready to upload (the key this process made writes and reads, and the org's
 * wrap of it opens the files); a restarted process, the playback path, can't open the key until the PIN
 * is entered, and then can.
 */
@RunWith(AndroidJUnit4::class)
class HardenedModeTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val screen = TestLockScreen(ctx)
    private val root = File(ctx.noBackupFilesDir, "t57-keys")
    private val files = File(ctx.cacheDir, "t57-files")
    private val wrapping = KeystoreWrappingKey(ctx, USER)
    private val read by lazy { KeystoreReadKey(ctx, USER) }
    private val org: KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val upload = UploadRecipient("k".repeat(43), Hpke.point(org.public as ECPublicKey))

    /** A new provider over the same files and Keystore keys: what a new process sees. */
    private fun provider() = TinkKeyProvider(root, wrapping, USER, hardened = HardenedKeys(read) { upload })

    private fun aad(name: String) = "fv1|$SID|$name".toByteArray()

    @Before
    fun setUp() {
        assumeTrue("hardened mode is API 35+", Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM)
        clean()
        screen.set()
    }

    @After
    fun tearDown() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) return
        clean()
        screen.restore()
    }

    private fun clean() {
        root.deleteRecursively()
        files.deleteRecursively()
        wrapping.delete()
        read.delete()
    }

    @Test
    fun captureAndUploadWhileLockedPlaybackOnlyAfterUnlock() {
        read.publicKey() // made at app start, while unlocked
        val audio = ByteArray(300_000) { (it * 7 + (it ushr 9)).toByte() }
        files.mkdirs()
        val chunk = File(files, "0001.flac.enc")

        screen.lock()
        assertTrue(screen.deviceLocked)

        // Capture, locked: the Session key is made and sealed with public keys only.
        val capture = provider()
        StreamingFileCipher(capture).openAppend(chunk, aad("audio/0001.flac")).use { it.write(audio) }
        assertTrue(File(root, "keysets/$USER.dek/session-$SID.hpke").isFile)
        assertFalse(File(root, "keysets/$USER.dek/session-$SID.pb").exists())

        // Upload, locked, same process: the plaintext path (today) reads with the key capture made …
        assertArrayEquals(audio, StreamingFileCipher(capture).openRead(chunk, aad("audio/0001.flac")).use { it.readBytes() })
        // … and the manifest's enc block opens, with the org's key, to the key that reads the files (T5.8's path).
        val enc = capture.uploadWrap(KeyScope.session(SID))!!
        assertEquals(upload.kid, enc.kid)
        val keyset = Hpke.open(upload.publicKey, Base64.getUrlDecoder().decode(enc.wrappedDek), SessionManifest.Enc.info(SID)) { peer ->
            KeyAgreement.getInstance("ECDH").run {
                init(org.private)
                doPhase(Hpke.publicKey(peer), true)
                generateSecret()
            }
        }
        val serverKey = TinkProtoKeysetFormat.parseKeyset(keyset, InsecureSecretKeyAccess.get())
            .getPrimitive(RegistryConfiguration.get(), StreamingAead::class.java)
        assertArrayEquals(audio, StreamingFileCipher(Fixed(serverKey)).openRead(chunk, aad("audio/0001.flac")).use { it.readBytes() })

        // Playback, locked, from a new process: K_read refuses.
        val later = provider()
        try {
            StreamingFileCipher(later).openRead(chunk, aad("audio/0001.flac")).use { it.readBytes() }
            fail("read a hardened key while locked")
        } catch (e: KeyLockedException) {
            // expected
        }
        assertTrue(chunk.length() > audio.size) // nothing was cut or rewritten

        // The PIN opens it.
        screen.unlockWithPin()
        assertArrayEquals(audio, StreamingFileCipher(later).openRead(chunk, aad("audio/0001.flac")).use { it.readBytes() })

        // Locked again: the key opened for playback wasn't kept.
        screen.lock()
        try {
            StreamingFileCipher(later).openRead(chunk, aad("audio/0001.flac")).use { it.readBytes() }
            fail("an unwrapped hardened key outlived the unlock")
        } catch (e: KeyLockedException) {
            // expected
        }
        screen.unlockWithPin()
    }

    /** The server side of the test: one known key for every scope. */
    private class Fixed(private val key: StreamingAead) : KeyProvider {
        override fun streamingKey(scope: KeyScope, create: Boolean) = key
        override fun deleteKey(scope: KeyScope) = Unit
        override fun dbPassphrase() = ByteArray(32)
        override fun wipe() = Unit
    }

    private companion object {
        const val USER = "t57test"
        const val SID = "01JF0000000000000000000057"
    }
}
