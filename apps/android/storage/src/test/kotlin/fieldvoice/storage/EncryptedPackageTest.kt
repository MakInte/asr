package fieldvoice.storage

import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.aead.PredefinedAeadParameters
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.ShiftId
import fieldvoice.core.model.session.EventBody
import fieldvoice.core.model.session.LocationProvider
import fieldvoice.security.StreamingFileCipher
import fieldvoice.security.TinkKeyProvider
import fieldvoice.security.WrappingKey
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** T2.2: the package writer over the real Tink cipher (keys wrapped by an in-memory stand-in for K_wrap). */
class EncryptedPackageTest {
    @get:Rule val tmp = TemporaryFolder()

    private val wrap = object : WrappingKey {
        private val aead: Aead by lazy {
            AeadConfig.register()
            KeysetHandle.generateNew(PredefinedAeadParameters.AES256_GCM, RegistryConfiguration.get())
                .getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        }
        override fun aead(create: Boolean) = aead
        override fun delete() = Unit
    }

    private fun store() = SessionFileStore(File(tmp.root, "data"), StreamingFileCipher(TinkKeyProvider(File(tmp.root, "keys"), wrap)))

    private val loc = EventBody.Location(41.0, -87.0, LocationProvider.FUSED, accM = 4.0)

    @Test fun `event log survives process death with a torn encrypted tail and continues its seq`() {
        val id = SessionId(SID)
        store().apply {
            create(sampleOpen())
            val log = openEventLog(id)
            repeat(20) { log.append(1_000L + it, 7, loc) }
            log.flush(true)
            // Process death: no close. Then the file system leaves junk after the last fsync.
            dir(id).events.appendBytes(ByteArray(300) { 7 })
        }
        val raw = store().dir(id).events.readBytes()
        assertFalse(String(raw, Charsets.ISO_8859_1).contains("\"seq\""), "events.jsonl is not plaintext")

        val s = store() // "restart": new cipher and key provider objects
        assertEquals(sampleOpen(), s.readOpen(id))
        s.openEventLog(id).use { log ->
            assertEquals(20, log.recovery.keptLines)
            assertEquals(20, log.nextSeq)
            log.append(5_000L, 7, loc)
        }
        assertEquals((0L..20L).toList(), s.readEvents(id).map { it.seq })
    }

    @Test fun `shift log and Session files use separate keys`() {
        val s = store()
        s.create(sampleOpen())
        s.openShiftLog(ShiftId(SHIFT)).use { it.append(1L, 7, loc) }
        s.openEventLog(SessionId(SID)).use { it.append(1L, 7, loc) }
        val dek = File(tmp.root, "keys/keysets/local.dek").list()!!.sorted()
        assertEquals(listOf("session-$SID.pb", "shift-$SHIFT.pb"), dek)
    }
}
