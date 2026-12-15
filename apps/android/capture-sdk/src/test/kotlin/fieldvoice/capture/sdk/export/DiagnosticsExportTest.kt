package fieldvoice.capture.sdk.export

import fieldvoice.core.model.SessionId
import fieldvoice.core.model.ShiftId
import fieldvoice.core.security.AppendSink
import fieldvoice.core.security.FileCipher
import fieldvoice.storage.PackageFiles
import fieldvoice.storage.SessionFileStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.CRC32
import java.util.zip.ZipInputStream

class DiagnosticsExportTest {
    @get:Rule val tmp = TemporaryFolder()

    /**
     * XOR "encryption" keyed by the AAD, with the AAD's CRC up front: reading with the wrong AAD fails,
     * so the export must use each file's own AAD. Files named in [tornAfter] fail after that many bytes
     * (a log still open for append).
     */
    private class AadCipher(private val tornAfter: Map<String, Int> = emptyMap()) : FileCipher {
        private fun key(aad: ByteArray) = CRC32().apply { update(aad) }.value
        override fun openAppend(f: File, aad: ByteArray): AppendSink {
            val k = key(aad)
            val out = f.outputStream()
            out.write(java.nio.ByteBuffer.allocate(8).putLong(k).array())
            return object : AppendSink {
                override fun write(src: ByteArray, off: Int, len: Int) =
                    out.write(ByteArray(len) { (src[off + it].toInt() xor k.toInt()).toByte() })
                override val written: Long get() = 0
                override fun sync(): Long = 0
                override fun close() = out.close()
            }
        }
        override fun openRead(f: File, aad: ByteArray): InputStream {
            val all = f.readBytes()
            val k = key(aad)
            if (java.nio.ByteBuffer.wrap(all, 0, 8).long != k) throw IOException("authentication failed")
            val plain = ByteArray(all.size - 8) { (all[it + 8].toInt() xor k.toInt()).toByte() }
            val limit = tornAfter[f.name] ?: return ByteArrayInputStream(plain)
            return object : FilterInputStream(ByteArrayInputStream(plain)) {
                var n = 0
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (n >= limit) throw IOException("torn record")
                    val r = super.read(b, off, minOf(len, limit - n))
                    if (r > 0) n += r
                    return r
                }
            }
        }
        override fun recoverTruncated(f: File, aad: ByteArray): Long = f.length()
    }

    private val sid = SessionId("01HZY3V8Q6W4N2K7M5P9R0T1XA")
    private val shift = ShiftId("01HZY3V8Q6W4N2K7M5P9R0T1XB")

    private fun write(cipher: FileCipher, f: File, aad: ByteArray, bytes: ByteArray) {
        f.parentFile.mkdirs()
        cipher.openAppend(f, aad).use { it.write(bytes, 0, bytes.size) }
    }

    private fun unzip(bytes: ByteArray): Map<String, ByteArray> = buildMap {
        ZipInputStream(ByteArrayInputStream(bytes)).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                put(e.name, z.readBytes())
            }
        }
    }

    @Test
    fun `sessions and shift logs come out decrypted with an index, live logs partial`() {
        val cipher = AadCipher(tornAfter = mapOf("${shift.value}.jsonl" to 10))
        val store = SessionFileStore(tmp.root, cipher)
        val root = store.dir(sid).root
        val flac = ByteArray(5000) { (it * 7).toByte() }
        write(cipher, File(root, "open.json"), PackageFiles.aad(sid, "open.json"), "{\"open\":1}\n".toByteArray())
        write(cipher, File(root, "events.jsonl"), PackageFiles.aad(sid, "events.jsonl"), "{\"seq\":0}\n".toByteArray())
        write(cipher, File(root, "audio/0001.flac"), PackageFiles.aad(sid, "audio/0001.flac"), flac)
        File(root, "manifest.json.tmp").writeText("half-written")
        write(cipher, File(store.shiftsDir, "${shift.value}.jsonl"), PackageFiles.shiftAad(shift), "{\"seq\":0}\n{\"seq\":1}\n".toByteArray())

        val out = ByteArrayOutputStream()
        val summary = DiagnosticsExport(store).write(out, meta = mapOf("build_type" to "bench"), extras = mapOf("logcat.txt" to { "bench_sample seq=0".toByteArray() }))
        val zip = unzip(out.toByteArray())

        assertEquals(1, summary.sessions)
        assertEquals(1, summary.shiftLogs)
        assertEquals("{\"open\":1}\n", String(zip.getValue("sessions/${sid.value}/open.json")))
        assertEquals("{\"seq\":0}\n", String(zip.getValue("sessions/${sid.value}/events.jsonl")))
        assertArrayEquals(flac, zip.getValue("sessions/${sid.value}/audio/0001.flac"))
        assertFalse(zip.keys.any { it.endsWith(".tmp") })
        // The shift log is still being appended: its readable part is kept and marked partial.
        assertEquals("{\"seq\":0}\n", String(zip.getValue("shifts/${shift.value}.jsonl")))
        assertEquals("bench_sample seq=0", String(zip.getValue("logcat.txt")))

        val index = Json.parseToJsonElement(String(zip.getValue(DiagnosticsExport.INDEX))).jsonObject
        assertEquals("fieldvoice-export@1", index.getValue("format").jsonPrimitive.content)
        assertEquals("bench", index.getValue("meta").jsonObject.getValue("build_type").jsonPrimitive.content)
        val statuses = index.getValue("entries").jsonArray.associate { it.jsonObject.getValue("path").jsonPrimitive.content to it.jsonObject.getValue("status").jsonPrimitive.content }
        assertEquals("partial", statuses["shifts/${shift.value}.jsonl"])
        assertEquals("ok", statuses["sessions/${sid.value}/audio/0001.flac"])
        assertEquals(1, summary.partial)
        assertEquals(0, summary.failed)
    }

    @Test
    fun `an unreadable file is listed as failed and left out, the rest still exported`() {
        val cipher = AadCipher()
        val store = SessionFileStore(tmp.root, cipher)
        val root = store.dir(sid).root
        write(cipher, File(root, "open.json"), PackageFiles.aad(sid, "open.json"), "{}\n".toByteArray())
        // Written under another Session's AAD: authentication fails.
        write(cipher, File(root, "trail.jsonl"), "fv1|other|trail.jsonl".toByteArray(), "x\n".toByteArray())
        val out = ByteArrayOutputStream()
        val summary = DiagnosticsExport(store).write(out)
        val zip = unzip(out.toByteArray())
        assertTrue("sessions/${sid.value}/open.json" in zip)
        assertFalse("sessions/${sid.value}/trail.jsonl" in zip)
        assertEquals(1, summary.failed)
        assertEquals("IOException", summary.entries.single { it.status == DiagnosticsExport.Status.FAILED }.error)
    }

    @Test
    fun `a fresh export file replaces older ones`() {
        val dir = tmp.newFolder("export")
        File(dir, "fieldvoice-export-1.zip").writeText("old")
        val f = DiagnosticsExport.freshFile(dir, 2)
        assertEquals("fieldvoice-export-2.zip", f.name)
        assertFalse(File(dir, "fieldvoice-export-1.zip").exists())
    }
}
