package fieldvoice.security

import fieldvoice.core.security.AppendSink
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StreamingFileCipherTest {
    @get:Rule val tmp = TemporaryFolder()

    private val keys by lazy { provider(tmp.root) }

    private fun cipher(recordBytes: Int = StreamingFileCipher.DEFAULT_RECORD_BYTES) = StreamingFileCipher(keys, recordBytes)

    private fun File.readPlain(aad: ByteArray, c: StreamingFileCipher = cipher()) = c.openRead(this, aad).use { it.readBytes() }

    @Test
    fun `round trip across record boundaries with uneven writes and syncs`() {
        val c = cipher(recordBytes = 1000)
        for (size in listOf(0, 1, 999, 1000, 1001, 3500, 20_000)) {
            val f = File(tmp.root, "part-$size")
            val aad = sessionAad("audio/$size.pcm.part")
            val data = bytes(size, seed = size)
            c.openAppend(f, aad).use { s ->
                var i = 0
                var step = 1
                while (i < size) {
                    val n = minOf(step, size - i)
                    s.write(data, i, n)
                    i += n
                    step = step * 3 % 1777 + 1
                    if (step % 5 == 0) assertEquals(i.toLong(), s.sync())
                }
                assertEquals(size.toLong(), s.written)
            }
            assertContentEquals(data, f.readPlain(aad, c), "size $size")
            assertEquals(size.toLong(), c.recoverTruncated(f, aad), "recover of a closed file keeps everything")
            assertContentEquals(data, f.readPlain(aad, c))
        }
    }

    @Test
    fun `ciphertext does not contain the plaintext`() {
        val f = File(tmp.root, "events.jsonl")
        val line = """{"type":"session_start","note":"secret words here"}""".repeat(50).toByteArray()
        cipher().openAppend(f, sessionAad("events.jsonl")).use { it.write(line) }
        val raw = f.readBytes()
        assertFalse(String(raw, Charsets.ISO_8859_1).contains("secret words"))
        assertContentEquals(line, f.readPlain(sessionAad("events.jsonl")))
    }

    /**
     * The ticket's truncated-file test: a PCM part written with periodic syncs, then the process dies
     * (sink never closed) and the file is cut at every position in the tail (sampled earlier on).
     * Recovery must keep a prefix of what was written, at least everything synced before the cut,
     * leave a file that reads back without error, and be idempotent.
     */
    @Test
    fun `truncated file recovers to the last whole record at every cut`() {
        val c = cipher(recordBytes = 1000)
        val aad = sessionAad("audio/0001.e1.f0.pcm.part")
        val f = File(tmp.root, "0001.e1.f0.pcm.part")
        val data = bytes(23_456, seed = 9)
        // (file length, plaintext length) after each durable point.
        val durable = mutableListOf<Pair<Long, Long>>()
        val sink: AppendSink = c.openAppend(f, aad)
        durable += f.length() to 0L
        var i = 0
        while (i < data.size) {
            val n = minOf(640, data.size - i) // 20 ms reads, like the audio pump
            sink.write(data, i, n)
            i += n
            if (i % (640 * 4) == 0) {
                val plain = sink.sync()
                durable += f.length() to plain
            }
        }
        // Process death: no close(); the open record (< 1000 bytes) never reached the file.
        val full = f.readBytes()
        val headerEnd = durable.first().first.toInt()
        val tailStart = (full.size - 3 * 1100).coerceAtLeast(0)
        val cuts = (0..full.size).filter { it <= headerEnd + 8 || it >= tailStart || it % 97 == 0 }
        for (cut in cuts) {
            f.writeBytes(full.copyOf(cut))
            val kept = c.recoverTruncated(f, aad)
            val fileAfter = f.length()
            assertTrue(fileAfter <= cut, "cut $cut: recovery must only shorten")
            val mustKeep = durable.filter { it.first <= cut }.maxOfOrNull { it.second } ?: 0L
            assertTrue(kept >= mustKeep, "cut $cut: kept $kept < synced $mustKeep")
            val plain = f.readPlain(aad, c)
            assertEquals(kept, plain.size.toLong(), "cut $cut")
            assertContentEquals(data.copyOf(plain.size), plain, "cut $cut: not a prefix")
            assertEquals(kept, c.recoverTruncated(f, aad), "cut $cut: not idempotent")
            assertEquals(fileAfter, f.length())
        }
    }

    @Test
    fun `zero-filled tail after power loss is cut, synced data stays`() {
        val aad = sessionAad("events.jsonl")
        val f = File(tmp.root, "events.jsonl")
        val data = bytes(5000)
        val s = cipher().openAppend(f, aad)
        s.write(data)
        s.sync()
        val good = f.length()
        f.appendBytes(ByteArray(4096))
        assertEquals(5000L, cipher().recoverTruncated(f, aad))
        assertEquals(good, f.length())
        assertContentEquals(data, f.readPlain(aad))
    }

    @Test
    fun `torn header and empty files recover to nothing`() {
        val aad = sessionAad("audio/0002.e1.f0.pcm.part")
        val f = File(tmp.root, "torn")
        cipher().openAppend(f, aad).close()
        val header = f.readBytes()
        for (cut in listOf(0, 2, 4, 5, header.size - 1)) {
            f.writeBytes(header.copyOf(cut))
            assertEquals(0L, cipher().recoverTruncated(f, aad), "cut $cut")
            assertEquals(0L, f.length(), "cut $cut")
            assertContentEquals(ByteArray(0), f.readPlain(aad))
        }
        assertEquals(0L, cipher().recoverTruncated(File(tmp.root, "missing"), aad))
    }

    @Test
    fun `wrong AAD or key fails and recovery leaves the file alone`() {
        val f = File(tmp.root, "0001.flac")
        val aad = sessionAad("audio/0001.flac")
        cipher().openAppend(f, aad).use { it.write(bytes(3000)) }
        val before = f.readBytes()

        // Same Session, other file name: the record AAD differs.
        val otherName = sessionAad("audio/0002.flac")
        assertFailsWith<IOException> { f.readPlain(otherName) }
        assertFailsWith<IOException> { cipher().recoverTruncated(f, otherName) }
        // Other Session: its own key (created by writing something), so the header doesn't verify.
        cipher().openAppend(File(tmp.root, "x"), sessionAad("open.json", SID2)).close()
        assertFailsWith<IOException> { cipher().recoverTruncated(f, sessionAad("audio/0001.flac", SID2)) }
        // Scope with no key at all.
        assertFailsWith<KeyUnavailableException> { f.readPlain(sessionAad("audio/0001.flac", "01JF00000000000000000000ZZ")) }
        assertContentEquals(before, f.readBytes(), "nothing was truncated")
        assertContentEquals(bytes(3000), f.readPlain(aad))
    }

    @Test
    fun `damage in the middle or reordered records are refused, not cut`() {
        val aad = sessionAad("audio/0003.e1.f0.pcm.part")
        val f = File(tmp.root, "mid")
        val c = cipher(recordBytes = 1000)
        c.openAppend(f, aad).use { it.write(bytes(5000)) }
        val good = f.readBytes()
        val recLen = (good.size - headerLen(c, aad)) / 5

        // Flip a byte in record 2 of 5.
        val flipped = good.copyOf().also { it[headerLen(c, aad) + recLen + 50] = (it[headerLen(c, aad) + recLen + 50].toInt() xor 1).toByte() }
        f.writeBytes(flipped)
        assertFailsWith<IOException> { f.readPlain(aad, c) }
        assertFailsWith<IOException> { c.recoverTruncated(f, aad) }
        assertContentEquals(flipped, f.readBytes())

        // Swap records 1 and 2 (same length): the index in the AAD catches it.
        val h = headerLen(c, aad)
        val swapped = good.copyOf().also {
            System.arraycopy(good, h + recLen, it, h, recLen)
            System.arraycopy(good, h, it, h + recLen, recLen)
        }
        f.writeBytes(swapped)
        assertFailsWith<IOException> { f.readPlain(aad, c) }

        // Drop record 1: record 2 now sits at index 1.
        f.writeBytes(good.copyOfRange(0, h) + good.copyOfRange(h + recLen, good.size))
        assertFailsWith<IOException> { f.readPlain(aad, c) }
    }

    @Test
    fun `a plaintext file from an older build is not truncated`() {
        val f = File(tmp.root, "legacy.jsonl").apply { writeText("{\"seq\":0}\n") }
        val aad = sessionAad("events.jsonl")
        cipher().openAppend(File(tmp.root, "k"), aad).close() // the scope has a key
        assertFailsWith<IOException> { cipher().recoverTruncated(f, aad) }
        assertEquals("{\"seq\":0}\n", f.readText())
    }

    @Test
    fun `shift logs use their own key and deleting a Session key shreds its files`() {
        val c = cipher()
        val shiftAad = "fv1|shift|$SID2|events.jsonl".toByteArray()
        val shiftFile = File(tmp.root, "$SID2.jsonl")
        c.openAppend(shiftFile, shiftAad).use { it.write(bytes(100)) }
        val f = File(tmp.root, "open.json")
        c.openAppend(f, sessionAad("open.json")).use { it.write(bytes(100, 2)) }

        keys.deleteKey(KeyScope.session(SID))
        assertFailsWith<KeyUnavailableException> { f.readPlain(sessionAad("open.json")) }
        assertFailsWith<KeyUnavailableException> { c.recoverTruncated(f, sessionAad("open.json")) }
        assertContentEquals(bytes(100), shiftFile.readPlain(shiftAad), "other scopes untouched")
    }

    @Test
    fun `AADs outside the fv1 rule are rejected`() {
        val f = File(tmp.root, "x")
        for (bad in listOf("", "fv1|", "fv2|$SID|a", "fv1|$SID|", "fv1|shift|$SID", "fv1|../x|a")) {
            assertFailsWith<IllegalArgumentException>(bad) { cipher().openAppend(f, bad.toByteArray()) }
        }
    }

    private fun headerLen(c: StreamingFileCipher, aad: ByteArray): Int {
        val f = File(tmp.root, "hdr-probe")
        c.openAppend(f, aad).close()
        return f.length().toInt().also { f.delete() }
    }
}
