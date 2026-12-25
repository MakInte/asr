package fieldvoice.core.audio.chunk

import fieldvoice.core.security.AppendSink
import fieldvoice.core.security.FileCipher
import fieldvoice.core.security.truncateFile
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.zip.CRC32

/**
 * Test stand-in with the same durability shape as Tink StreamingAead (T2.2): the file is a series of
 * segments `[len u32][payload][crc32(aad, payload) u32]`, sealed when [segmentBytes] fill up or on
 * `sync()`. Bytes in the open segment are only in RAM, so a "crash" (dropping the sink without
 * closing) loses them, and a torn segment on disk fails its check and is cut by [recoverTruncated].
 * A wrong AAD fails like an authentication error.
 */
class SegmentedTestCipher(private val segmentBytes: Int = 64 * 1024) : FileCipher {
    val sinks = mutableListOf<AppendSink>()

    override fun openAppend(f: File, aad: ByteArray): AppendSink = Sink(f, aad).also { sinks += it }

    override fun openRead(f: File, aad: ByteArray): InputStream {
        val out = ByteArrayOutputStream()
        val (_, complete) = scan(f, aad) { out.write(it) }
        check(complete) { "torn or unauthenticated segment in ${f.name}" }
        return ByteArrayInputStream(out.toByteArray())
    }

    override fun recoverTruncated(f: File, aad: ByteArray): Long {
        var plain = 0L
        val (goodBytes, _) = scan(f, aad) { plain += it.size }
        truncateFile(f, goodBytes)
        return plain
    }

    /** Walks whole, authentic segments; returns (file bytes they span, whether that is the whole file). */
    private fun scan(f: File, aad: ByteArray, onPayload: (ByteArray) -> Unit): Pair<Long, Boolean> {
        val all = f.readBytes()
        val inp = DataInputStream(ByteArrayInputStream(all))
        var good = 0L
        while (good < all.size) {
            try {
                val len = inp.readInt()
                if (len < 0 || len > segmentBytes) break
                val payload = ByteArray(len).also { inp.readFully(it) }
                val crc = inp.readInt()
                if (crc != crc(aad, payload, 0, len)) break
                onPayload(payload)
                good += 8 + len
            } catch (_: EOFException) {
                break
            }
        }
        return good to (good == all.size.toLong())
    }

    private fun crc(aad: ByteArray, b: ByteArray, off: Int, len: Int) =
        CRC32().apply { update(aad); update(b, off, len) }.value.toInt()

    inner class Sink(f: File, private val aad: ByteArray) : AppendSink {
        private val out = FileOutputStream(f, false)
        private val seg = ByteArray(segmentBytes)
        private var segLen = 0
        private var closed = false
        override var written = 0L
            private set

        override fun write(src: ByteArray, off: Int, len: Int) {
            check(!closed)
            var i = off
            while (i < off + len) {
                val n = minOf(segmentBytes - segLen, off + len - i)
                System.arraycopy(src, i, seg, segLen, n)
                segLen += n
                i += n
                written += n
                if (segLen == segmentBytes) seal()
            }
        }

        override fun sync(): Long {
            check(!closed)
            if (segLen > 0) seal()
            out.fd.sync()
            return written
        }

        override fun close() {
            if (closed) return
            if (segLen > 0) seal()
            out.fd.sync()
            out.close()
            closed = true
        }

        /** Simulates process death: the open segment is lost, the file handle just goes away. */
        fun crash() {
            out.close()
            closed = true
        }

        private fun seal() {
            out.write(ByteBuffer.allocate(4).putInt(segLen).array())
            out.write(seg, 0, segLen)
            out.write(ByteBuffer.allocate(4).putInt(crc(aad, seg, 0, segLen)).array())
            segLen = 0
        }
    }
}
