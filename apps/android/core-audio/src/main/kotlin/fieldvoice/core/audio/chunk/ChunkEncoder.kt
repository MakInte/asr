package fieldvoice.core.audio.chunk

import fieldvoice.core.audio.flac.FlacEncoderBackend
import fieldvoice.core.audio.flac.FlacSelfTest
import fieldvoice.core.audio.flac.JvmFlacEncoder
import fieldvoice.core.model.SessionId
import fieldvoice.core.security.FileCipher
import fieldvoice.core.security.KeyLockedException
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * Encodes closed PCM parts into `audio/NNNN.flac` (thread T4, 08 §4.5), each a native FLAC stream.
 *
 * Steps: read the part's plaintext → [backend] → decode and compare bit-exactly with the PCM (if the
 * backend's output fails, [fallback] is used for this chunk and the result says so) → sha256 over the
 * plaintext FLAC → write `NNNN.flac.tmp` through the cipher (fsync on close) → rename to `NNNN.flac`.
 *
 * Idempotent (08 §2.6 `Sealer.seal`): a FLAC that already exists and decodes to the part's PCM is
 * kept. The part is **not** deleted here: call [release] once the hash is recorded (Room, T2.3).
 */
class ChunkEncoder(
    private val session: SessionId,
    private val audioDir: File,
    private val cipher: FileCipher,
    private val backend: FlacEncoderBackend,
    private val fallback: FlacEncoderBackend = JvmFlacEncoder(),
    private val sampleRate: Int = 16_000,
) {
    /** Called when [backend]'s output failed verification and [fallback] was used (for logging). */
    var onBackendFailure: ((seq: Int, backendId: String, failure: String) -> Unit)? = null

    fun encode(part: ClosedPart): EncodedChunk {
        val pcm = readPart(part)
        val out = File(audioDir, ChunkFiles.flacName(part.seq))
        val aad = ChunkFiles.aad(session, out.name)

        if (out.exists()) {
            // Locked (hardened mode): the FLAC is fine, it just can't be read now. Don't re-encode over it.
            val existing = try { cipher.openRead(out, aad).use { it.readBytes() } } catch (e: KeyLockedException) { throw e } catch (e: IOException) { null }
            if (existing != null && FlacSelfTest.verify(existing, pcm, 0, pcm.size, sampleRate) == null) {
                return chunk(part, out, existing, encoderId = "existing")
            }
        }

        var used = backend
        var flac = try { backend.encode(pcm, 0, pcm.size, sampleRate) } catch (e: Exception) { null }
        val failure = if (flac == null) "encode threw" else FlacSelfTest.verify(flac, pcm, 0, pcm.size, sampleRate)
        if (failure != null) {
            onBackendFailure?.invoke(part.seq, backend.id, failure)
            used = fallback
            flac = fallback.encode(pcm, 0, pcm.size, sampleRate)
            FlacSelfTest.verify(flac, pcm, 0, pcm.size, sampleRate)?.let { error("fallback encoder failed for chunk ${part.seq}: $it") }
        }
        flac!!

        val tmp = File(audioDir, ChunkFiles.tmpName(part.seq))
        cipher.openAppend(tmp, aad).use { it.write(flac, 0, flac.size) }
        if (!tmp.renameTo(out)) {
            out.delete()
            if (!tmp.renameTo(out)) throw IOException("cannot rename ${tmp.name} to ${out.name}")
        }
        return chunk(part, out, flac, used.id)
    }

    /** Deletes the part once its chunk is safely recorded. */
    fun release(part: ClosedPart) {
        if (part.file.exists() && !part.file.delete()) throw IOException("cannot delete ${part.file.name}")
    }

    private fun readPart(part: ClosedPart): ShortArray {
        val n = part.frames.toInt()
        val raw = ByteArray(n * 2)
        cipher.openRead(part.file, ChunkFiles.aad(session, part.file.name)).use { DataInputStream(it).readFully(raw) }
        return ShortArray(n) { ((raw[2 * it].toInt() and 0xFF) or (raw[2 * it + 1].toInt() shl 8)).toShort() }
    }

    private fun chunk(part: ClosedPart, file: File, flac: ByteArray, encoderId: String): EncodedChunk {
        val sha = MessageDigest.getInstance("SHA-256").digest(flac).joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        return EncodedChunk(part.seq, part.epoch, part.startFrame, part.frames, file, flac.size.toLong(), sha, encoderId)
    }
}

/**
 * Crash recovery for one Session's audio directory (08 §2.6 `Sealer.recover`): every `.pcm.part` left
 * behind is cut back to its last durable cipher segment and whole frame, and returned as a
 * [ClosedPart] to encode. Leftover `.flac.tmp` files are deleted; empty parts too.
 */
object ChunkRecovery {
    fun recover(session: SessionId, audioDir: File, cipher: FileCipher): List<ClosedPart> {
        val files = audioDir.listFiles().orEmpty()
        files.filter { it.name.endsWith(".flac.tmp") }.forEach { it.delete() }
        return files.mapNotNull { f ->
            val (seq, epoch, start) = ChunkFiles.parsePart(f.name) ?: return@mapNotNull null
            val bytes = cipher.recoverTruncated(f, ChunkFiles.aad(session, f.name))
            val frames = bytes / 2
            if (frames == 0L) {
                f.delete()
                null
            } else {
                ClosedPart(seq, epoch, start, frames, f)
            }
        }.sortedBy { it.seq }
    }
}
