package fieldvoice.security

import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KeyProviderTest {
    @get:Rule val tmp = TemporaryFolder()

    private val keyRoot get() = File(tmp.root, "keys")

    @Test
    fun `keys survive a restart with the same wrapping key`() {
        val wrap = MemoryWrappingKey()
        val f = File(tmp.root, "events.jsonl")
        StreamingFileCipher(provider(tmp.root, wrap)).openAppend(f, sessionAad("events.jsonl")).use { it.write(bytes(777)) }
        val pass = provider(tmp.root, wrap).dbPassphrase()

        val again = provider(tmp.root, wrap)
        assertContentEquals(bytes(777), StreamingFileCipher(again).openRead(f, sessionAad("events.jsonl")).use { it.readBytes() })
        assertContentEquals(pass, again.dbPassphrase())
        assertEquals(32, pass.size)
    }

    @Test
    fun `layout on disk holds only wrapped keys`() {
        val p = provider(tmp.root)
        assertNull(p.streamingKey(KeyScope.session(SID), create = false))
        assertNotNull(p.streamingKey(KeyScope.session(SID), create = true))
        assertNotNull(p.streamingKey(KeyScope.shift(SID2), create = true))
        val pass = p.dbPassphrase()
        val files = keyRoot.walkTopDown().filter { it.isFile }.map { it.relativeTo(keyRoot).path }.sorted().toList()
        assertEquals(
            listOf("db.key.enc", "keysets/local.dek/session-$SID.pb", "keysets/local.dek/shift-$SID2.pb", "keysets/local.pb"),
            files,
        )
        val db = File(keyRoot, "db.key.enc").readBytes()
        assertFalse(db.toList().windowed(8).contains(pass.copyOf(8).toList()), "database key stored wrapped")
    }

    @Test
    fun `a lost wrapping key makes everything unavailable and overwrites nothing`() {
        provider(tmp.root).apply {
            streamingKey(KeyScope.session(SID), create = true)
            dbPassphrase()
        }
        val before = keyRoot.walkTopDown().filter { it.isFile }.associate { it.path to it.readBytes().toList() }
        val other = provider(tmp.root, MemoryWrappingKey()) // a fresh Keystore: the old key is gone
        assertFailsWith<KeyUnavailableException> { other.streamingKey(KeyScope.session(SID), create = false) }
        assertFailsWith<KeyUnavailableException> { other.dbPassphrase() }
        val after = keyRoot.walkTopDown().filter { it.isFile }.associate { it.path to it.readBytes().toList() }
        assertEquals(before, after)
    }

    @Test
    fun `swapping data key files between scopes is detected`() {
        val wrap = MemoryWrappingKey()
        val p = provider(tmp.root, wrap)
        p.streamingKey(KeyScope.session(SID), create = true)
        p.streamingKey(KeyScope.session(SID2), create = true)
        val dek = File(keyRoot, "keysets/local.dek")
        File(dek, "session-$SID2.pb").copyTo(File(dek, "session-$SID.pb"), overwrite = true)
        assertFailsWith<KeyUnavailableException> { provider(tmp.root, wrap).streamingKey(KeyScope.session(SID), create = false) }
    }

    @Test
    fun `wipe removes every key including the wrapping key`() {
        val wrap = MemoryWrappingKey()
        val p = provider(tmp.root, wrap)
        p.streamingKey(KeyScope.session(SID), create = true)
        val old = p.dbPassphrase()
        p.wipe()
        assertEquals(1, wrap.deleted)
        assertTrue(keyRoot.walkTopDown().none { it.isFile })
        assertNull(p.streamingKey(KeyScope.session(SID), create = false))
        assertFalse(old.contentEquals(p.dbPassphrase()))
    }

    @Test
    fun `key scopes come from the AAD`() {
        assertEquals("session-$SID", KeyScope.fromAad("fv1|$SID|audio/0001.flac".toByteArray()).name)
        assertEquals("session-$SID", KeyScope.fromAad("fv1|$SID|manifest.json".toByteArray()).name)
        assertEquals("shift-$SID2", KeyScope.fromAad("fv1|shift|$SID2|events.jsonl".toByteArray()).name)
        assertEquals("photo-$SID2", KeyScope.fromAad("fv1|photo|$SID2|image".toByteArray()).name)
        assertFailsWith<IllegalArgumentException> { KeyScope.fromAad("fv1|photo|$SID2".toByteArray()) }
    }

    @Test
    fun `a photo's key is its own, and deleting it leaves the Session's`() {
        val p = provider(tmp.root)
        val f = File(tmp.root, "p.fve")
        StreamingFileCipher(p).openAppend(f, "fv1|photo|$SID2|image".toByteArray()).use { it.write(bytes(300)) }
        p.streamingKey(KeyScope.session(SID), create = true)
        p.deleteKey(KeyScope.photo(SID2))
        assertNull(p.streamingKey(KeyScope.photo(SID2), create = false))
        assertNotNull(p.streamingKey(KeyScope.session(SID), create = false))
    }

    @Test
    fun `SQLCipher gets a raw 32-byte key literal`() {
        val key = ByteArray(32) { it.toByte() }
        assertEquals("x'000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f'", String(SqlCipherDatabaseKeyProvider.rawKeyLiteral(key)))
        assertFailsWith<IllegalArgumentException> { SqlCipherDatabaseKeyProvider.rawKeyLiteral(ByteArray(16)) }
    }
}
