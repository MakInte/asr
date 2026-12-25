package fieldvoice.security

import com.google.crypto.tink.StreamingAead
import fieldvoice.core.security.AppendSink
import fieldvoice.core.security.FileCipher
import fieldvoice.core.security.truncateFile
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.GeneralSecurityException

/**
 * [FileCipher] over Tink StreamingAead (10 §4.2), one data key per [KeyScope] taken from the AAD.
 *
 * A Tink stream can only be finished once and can't be reopened, but callers need durable points
 * every ~2 s (08 §4.5) and recovery of a torn tail. So a file is a series of **records**, each a
 * complete, independent Tink ciphertext stream:
 *
 * ```
 * file   = "FVE1" record0 record*
 * record = u32 big-endian ciphertext length ‖ Tink StreamingAead ciphertext
 * AAD(i) = file AAD ‖ 0x00 ‖ "rec" ‖ u32 big-endian i
 * ```
 *
 * Record 0 is written and fsynced at open with empty plaintext: it proves the key and the AAD, so
 * [recoverTruncated] can tell "wrong key/AAD" (throw, touch nothing) from "torn tail" (cut). Records
 * carry plaintext in order; a record is sealed when [recordBytes] fill up or on [AppendSink.sync]
 * (plus fsync). The index in the AAD stops records being dropped from the middle or reordered.
 * Dropping whole records from the end is not detectable here: the manifest's per-chunk sha256 and
 * byte counts close that end to end (10 §4.2).
 */
class StreamingFileCipher(
    private val keys: KeyProvider,
    private val recordBytes: Int = DEFAULT_RECORD_BYTES,
) : FileCipher {
    init {
        require(recordBytes in 1..MAX_RECORD_BYTES)
    }

    override fun openAppend(f: File, aad: ByteArray): AppendSink {
        val key = checkNotNull(keys.streamingKey(KeyScope.fromAad(aad), create = true))
        return Sink(f, key, aad.copyOf(), recordBytes)
    }

    override fun openRead(f: File, aad: ByteArray): InputStream {
        val key = existingKey(aad)
        val raf = RandomAccessFile(f, "r")
        try {
            if (raf.length() == 0L) return ByteArrayInputStream(ByteArray(0)).also { raf.close() }
            val r = RecordReader(raf, key, aad)
            r.readHeader()
            when (r.verifyNext(0)) {
                RecordReader.Next.OK -> Unit
                RecordReader.Next.END, RecordReader.Next.TORN -> throw IOException("${f.name}: torn header; run recoverTruncated")
                RecordReader.Next.BAD -> throw IOException("${f.name}: wrong key or AAD")
            }
            return RecordStream(r, f.name)
        } catch (e: Throwable) {
            raf.close()
            throw e
        }
    }

    override fun recoverTruncated(f: File, aad: ByteArray): Long {
        if (!f.exists()) return 0L
        val key = existingKey(aad)
        var keep: Long
        var plain = 0L
        RandomAccessFile(f, "r").use { raf ->
            val len = raf.length()
            if (len < MAGIC.size) {
                keep = 0L // crash while creating the file
            } else {
                val r = RecordReader(raf, key, aad)
                r.readHeader()
                when (r.verifyNext(0)) {
                    RecordReader.Next.END, RecordReader.Next.TORN -> return truncate(f, 0L, 0L)
                    RecordReader.Next.BAD -> throw IOException("${f.name}: wrong key or AAD; not truncating")
                    RecordReader.Next.OK -> Unit
                }
                var index = 1
                while (true) {
                    val start = raf.filePointer
                    val next = r.verifyNext(index)
                    if (next == RecordReader.Next.OK) {
                        plain += r.lastPlain.size
                        index++
                        continue
                    }
                    // A complete record that fails authentication with more data after it is damage in
                    // the middle, not a torn tail: refuse rather than cut good records.
                    if (next == RecordReader.Next.BAD && raf.filePointer < len) {
                        throw IOException("${f.name}: record $index fails authentication mid-file; not truncating")
                    }
                    keep = start
                    break
                }
            }
        }
        return truncate(f, keep, plain)
    }

    private fun truncate(f: File, keep: Long, plain: Long): Long {
        if (f.length() != keep) truncateFile(f, keep)
        return plain
    }

    private fun existingKey(aad: ByteArray): StreamingAead {
        val scope = KeyScope.fromAad(aad)
        return keys.streamingKey(scope, create = false) ?: throw KeyUnavailableException("no data key for $scope")
    }

    private class Sink(f: File, private val key: StreamingAead, private val aad: ByteArray, recordBytes: Int) : AppendSink {
        private val out = FileOutputStream(f, false)
        private val buf = ByteArray(recordBytes)
        private var bufLen = 0
        private var index = 0
        private var closed = false
        override var written: Long = 0L
            private set

        init {
            try {
                out.write(MAGIC)
                seal(ByteArray(0), 0)
                out.fd.sync()
            } catch (e: Throwable) {
                out.close()
                throw e
            }
        }

        override fun write(src: ByteArray, off: Int, len: Int) {
            check(!closed) { "sink closed" }
            require(off >= 0 && len >= 0 && off + len <= src.size)
            var i = off
            val end = off + len
            while (i < end) {
                val n = minOf(buf.size - bufLen, end - i)
                System.arraycopy(src, i, buf, bufLen, n)
                bufLen += n
                i += n
                written += n
                if (bufLen == buf.size) flushRecord()
            }
        }

        override fun sync(): Long {
            check(!closed) { "sink closed" }
            flushRecord()
            out.fd.sync()
            return written
        }

        override fun close() {
            if (closed) return
            try {
                flushRecord()
                out.fd.sync()
            } finally {
                out.close()
                closed = true
            }
        }

        private fun flushRecord() {
            if (bufLen == 0) return
            seal(buf, bufLen)
            bufLen = 0
        }

        private fun seal(plain: ByteArray, len: Int) {
            val ct = ByteArrayOutputStream(len + OVERHEAD_SLACK)
            key.newEncryptingStream(ct, recordAad(aad, index)).use { it.write(plain, 0, len) }
            out.write(ByteBuffer.allocate(4).putInt(ct.size()).array())
            ct.writeTo(out)
            index++
        }
    }

    /** Sequential record parser over [raf]; leaves the file pointer after the record it looked at. */
    private class RecordReader(private val raf: RandomAccessFile, private val key: StreamingAead, private val aad: ByteArray) {
        enum class Next { OK, END, TORN, BAD }

        var lastPlain: ByteArray = ByteArray(0)
            private set

        fun close() = raf.close()

        fun readHeader() {
            val m = ByteArray(MAGIC.size)
            try {
                raf.readFully(m)
            } catch (_: EOFException) {
                throw IOException("not a FieldVoice encrypted file")
            }
            if (!m.contentEquals(MAGIC)) throw IOException("not a FieldVoice encrypted file")
        }

        fun verifyNext(index: Int): Next {
            val remaining = raf.length() - raf.filePointer
            if (remaining == 0L) return Next.END
            if (remaining < 4) return Next.TORN.also { raf.seek(raf.length()) }
            val n = raf.readInt()
            if (n <= 0 || n > MAX_RECORD_CIPHERTEXT || n > raf.length() - raf.filePointer) return Next.TORN
            val ct = ByteArray(n).also(raf::readFully)
            return try {
                lastPlain = key.newDecryptingStream(ByteArrayInputStream(ct), recordAad(aad, index)).use { it.readBytes() }
                Next.OK
            } catch (_: GeneralSecurityException) {
                Next.BAD
            } catch (_: IOException) {
                // Tink reports authentication failures inside a stream as IOException.
                Next.BAD
            }
        }
    }

    /** Decrypts record by record as the caller reads; a torn or forged record fails the read. */
    private class RecordStream(private val r: RecordReader, private val name: String) : InputStream() {
        private var cur = ByteArray(0)
        private var pos = 0
        private var index = 1
        private var eof = false

        override fun read(): Int {
            if (!fill()) return -1
            return cur[pos++].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (!fill()) return -1
            val n = minOf(len, cur.size - pos)
            System.arraycopy(cur, pos, b, off, n)
            pos += n
            return n
        }

        override fun close() = r.close()

        private fun fill(): Boolean {
            while (pos == cur.size) {
                if (eof) return false
                when (r.verifyNext(index)) {
                    RecordReader.Next.OK -> {
                        cur = r.lastPlain
                        pos = 0
                        index++
                    }
                    RecordReader.Next.END -> {
                        eof = true
                        return false
                    }
                    RecordReader.Next.TORN -> throw IOException("$name: torn record $index; run recoverTruncated")
                    RecordReader.Next.BAD -> throw IOException("$name: record $index fails authentication")
                }
            }
            return true
        }
    }

    companion object {
        /** Plaintext per record: 64 KiB minus Tink's header and tag, so a full record is one segment. */
        const val DEFAULT_RECORD_BYTES = 64 * 1024 - 64
        private const val MAX_RECORD_BYTES = 1 shl 20
        private const val OVERHEAD_SLACK = 128
        private const val MAX_RECORD_CIPHERTEXT = MAX_RECORD_BYTES + 64 * 1024
        private val MAGIC = byteArrayOf('F'.code.toByte(), 'V'.code.toByte(), 'E'.code.toByte(), '1'.code.toByte())

        internal fun recordAad(fileAad: ByteArray, index: Int): ByteArray =
            ByteBuffer.allocate(fileAad.size + 4 + 4).put(fileAad).put(0).put("rec".toByteArray()).putInt(index).array()
    }
}
