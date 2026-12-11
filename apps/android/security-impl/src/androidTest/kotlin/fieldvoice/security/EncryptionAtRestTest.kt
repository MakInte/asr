package fieldvoice.security

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * T2.2 round trip on a real Keystore (10 §4.1–4.2): K_wrap → Tink keyset → per-Session key → file,
 * across a "restart" (new provider objects), plus SQLCipher with the wrapped database key.
 * Uses its own user alias and directory so it never touches the app's keys.
 */
@RunWith(AndroidJUnit4::class)
class EncryptionAtRestTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val user = "instrumented_test"
    private lateinit var root: File

    @Before
    fun setUp() {
        root = File(ctx.noBackupFilesDir, "t22-test").apply { deleteRecursively(); mkdirs() }
        KeystoreWrappingKey(ctx, user).delete()
    }

    @After
    fun tearDown() {
        TinkKeyProvider(File(root, "keys"), KeystoreWrappingKey(ctx, user), user).wipe()
        root.deleteRecursively()
        ctx.deleteDatabase(DB)
    }

    private fun provider() = TinkKeyProvider(File(root, "keys"), KeystoreWrappingKey(ctx, user), user)

    @Test
    fun fileRoundTripSurvivesRestartAndTornTail() {
        val sid = "01JF0000000000000000000000"
        val aad = "fv1|$sid|audio/0001.e1.f0.pcm.part".toByteArray()
        val f = File(root, "0001.e1.f0.pcm.part")
        val data = ByteArray(200_000) { (it * 7 + it / 300).toByte() }

        val sink = StreamingFileCipher(provider()).openAppend(f, aad)
        sink.write(data, 0, 150_000)
        assertEquals(150_000L, sink.sync())
        sink.write(data, 150_000, 50_000) // never synced: lost on "crash"
        val synced = f.length()
        f.appendBytes(ByteArray(1000)) // torn tail

        val cipher = StreamingFileCipher(provider()) // fresh objects: keys come from disk + Keystore
        val kept = cipher.recoverTruncated(f, aad)
        assertTrue("kept $kept", kept >= 150_000L)
        assertTrue(f.length() <= synced)
        val back = cipher.openRead(f, aad).use { it.readBytes() }
        assertArrayEquals(data.copyOf(back.size), back)

        val closed = File(root, "0001.flac")
        val flacAad = "fv1|$sid|audio/0001.flac".toByteArray()
        cipher.openAppend(closed, flacAad).use { it.write(data) }
        assertArrayEquals(data, StreamingFileCipher(provider()).openRead(closed, flacAad).use { it.readBytes() })

        provider().deleteKey(KeyScope.session(sid))
        try {
            StreamingFileCipher(provider()).openRead(closed, flacAad).use { it.readBytes() }
            fail("read after the Session key was deleted")
        } catch (_: KeyUnavailableException) {
        }
    }

    @Test
    fun wipeDeletesTheKeystoreKey() {
        provider().streamingKey(KeyScope.session("01JF0000000000000000000001"), create = true)
        val wrap = KeystoreWrappingKey(ctx, user)
        assertTrue(wrap.aead(create = false) != null)
        provider().wipe()
        assertNull(KeystoreWrappingKey(ctx, user).aead(create = false))
    }

    @Test
    fun sqlCipherOpensOnlyWithTheWrappedKey() {
        ctx.deleteDatabase(DB)
        val keys = SqlCipherDatabaseKeyProvider(provider())
        open(keys.supportFactory()).use { db ->
            db.execSQL("CREATE TABLE t(v TEXT)")
            db.execSQL("INSERT INTO t VALUES ('hello')")
        }
        // Reopen with a fresh provider: same key from the Keystore-wrapped file.
        open(SqlCipherDatabaseKeyProvider(provider()).supportFactory()).use { db ->
            db.query("SELECT v FROM t").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("hello", c.getString(0))
            }
        }
        // The file is not a plain SQLite database.
        val header = ctx.getDatabasePath(DB).readBytes().copyOf(16)
        assertFalse(String(header, Charsets.US_ASCII).startsWith("SQLite format 3"))
        // A wrong key can't read it.
        val wrong = net.zetetic.database.sqlcipher.SupportOpenHelperFactory(SqlCipherDatabaseKeyProvider.rawKeyLiteral(ByteArray(32)))
        try {
            open(wrong).use { it.query("SELECT count(*) FROM t").use { c -> c.moveToFirst() } }
            fail("opened with the wrong key")
        } catch (_: Exception) {
        }
    }

    private fun open(factory: SupportSQLiteOpenHelper.Factory): SupportSQLiteDatabase {
        val cfg = SupportSQLiteOpenHelper.Configuration.builder(ctx)
            .name(DB)
            .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                override fun onCreate(db: SupportSQLiteDatabase) = Unit
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            })
            .build()
        return factory.create(cfg).writableDatabase
    }

    private companion object {
        const val DB = "t22-test.db"
    }
}
