package fieldvoice.core.security

import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.RandomAccessFile

/**
 * File encryption hook (08 §10). Every file that holds Session content (PCM parts, FLAC chunks, event
 * logs) is written and read through it. The real implementation is `security-impl`'s
 * `StreamingFileCipher` (Tink StreamingAead, one key per Session/shift chosen from the AAD, T2.2);
 * [PlaintextFileCipher] passes bytes through and is for tests only.
 *
 * Contract every implementation must keep (the chunk writer's crash safety relies on it, 08 §2.6/§4.5):
 * - **Append with durable segments.** [openAppend] starts a stream; bytes written are durable once
 *   [AppendSink.sync] returns (the open segment is sealed and the file fsynced).
 * - **Torn-tail recovery.** After a crash, [recoverTruncated] cuts the file back to the last whole
 *   (authenticated) segment and returns how many plaintext bytes survive. Everything up to the last
 *   completed [AppendSink.sync] must survive; bytes after it may be lost.
 * - The [aad] binds a file to its place (session + logical name). Pass the same value for writing
 *   and reading, and keep it when a file is written under a temporary name and renamed.
 */
interface FileCipher {
    /** Starts a new stream at [f], replacing any existing file. */
    fun openAppend(f: File, aad: ByteArray): AppendSink

    /** Plaintext of a complete (closed or recovered) file. */
    fun openRead(f: File, aad: ByteArray): InputStream

    /** Truncates a torn file to its last whole segment. Returns the plaintext bytes left. */
    fun recoverTruncated(f: File, aad: ByteArray): Long
}

/** Writer side of [FileCipher.openAppend]. One thread at a time. */
interface AppendSink : Closeable {
    /** Plaintext bytes accepted so far (not necessarily durable). */
    val written: Long

    fun write(src: ByteArray, off: Int = 0, len: Int = src.size - off)

    /** Makes everything written so far durable. Returns the durable plaintext length (= [written]). */
    fun sync(): Long

    /** Final segment + fsync. Idempotent. */
    override fun close()
}

/**
 * No-op cipher for tests (the app uses `security-impl` since T2.2): the file holds the plaintext. A "segment" is whatever reached the file;
 * a torn tail is any partial write, which the callers (e.g. PCM parts) trim to their own unit.
 */
object PlaintextFileCipher : FileCipher {
    override fun openAppend(f: File, aad: ByteArray): AppendSink = Sink(f)

    override fun openRead(f: File, aad: ByteArray): InputStream = f.inputStream().buffered()

    override fun recoverTruncated(f: File, aad: ByteArray): Long = if (f.exists()) f.length() else 0L

    private class Sink(f: File) : AppendSink {
        private val out = FileOutputStream(f, false)
        private var closed = false
        override var written: Long = 0L
            private set

        override fun write(src: ByteArray, off: Int, len: Int) {
            check(!closed) { "sink closed" }
            out.write(src, off, len)
            written += len
        }

        override fun sync(): Long {
            check(!closed) { "sink closed" }
            out.flush()
            out.fd.sync()
            return written
        }

        override fun close() {
            if (closed) return
            out.flush()
            out.fd.sync()
            out.close()
            closed = true
        }
    }
}

/** Truncates [f] to [length] bytes (helper for [FileCipher.recoverTruncated] implementations). */
fun truncateFile(f: File, length: Long) {
    RandomAccessFile(f, "rw").use { raf ->
        raf.setLength(length)
        raf.fd.sync()
    }
}
