package fieldvoice.storage

import fieldvoice.core.model.SessionId
import fieldvoice.core.model.ShiftId
import fieldvoice.core.security.FileCipher
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * `sessions/<ulid>/` (07 §5.3, 08 §1.6):
 * ```
 * open.json       session-open body, written first, at session start
 * audio/NNNN.flac 30 s chunks (+ NNNN.e<epoch>.f<frame>.pcm.part while recording)
 * events.jsonl    append-only, seq strictly increasing
 * trail.jsonl     location slice [t_start − 90 min, t_end], written at seal
 * manifest.json   written LAST at seal; its presence (and verifying) means "sealed"
 * draft.json      the on-device draft transcript, added after the seal if it is ready before the upload
 *                 starts; the manifest is then rewritten to list it (T5.17)
 * manifest.jws    the device key's detached JWS over the manifest, made at seal (red team), with the digest
 *                 of the manifest it signs; signed again whenever the manifest is rewritten
 * withdrawn       present once the phone asked the server to cancel or discard the Session: it never
 *                 uploads again (red team)
 * ```
 */
class SessionDir(val id: SessionId, val root: File) {
    val audio: File get() = File(root, "audio")
    val open: File get() = File(root, PackageFiles.OPEN)
    val events: File get() = File(root, PackageFiles.EVENTS)
    val trail: File get() = File(root, PackageFiles.TRAIL)
    val manifest: File get() = File(root, PackageFiles.MANIFEST)
    val draft: File get() = File(root, PackageFiles.DRAFT)
    val signature: File get() = File(root, PackageFiles.MANIFEST_JWS)
    val withdrawn: File get() = File(root, PackageFiles.WITHDRAWN)

    /** AAD for a file of this Session, by its path relative to [root]. */
    fun aad(relativeName: String): ByteArray = PackageFiles.aad(id, relativeName)
}

object PackageFiles {
    const val OPEN = "open.json"
    const val EVENTS = "events.jsonl"
    const val TRAIL = "trail.jsonl"
    const val MANIFEST = "manifest.json"
    const val DRAFT = "draft.json"
    const val MANIFEST_JWS = "manifest.jws"
    const val WITHDRAWN = "withdrawn"

    /**
     * AAD = "fv1|" + session + "|" + path relative to the Session directory (10 §4.2). The same rule as
     * core-audio's `ChunkFiles.aad` ("fv1|<sid>|audio/0001.flac"), so one cipher key binds the package.
     */
    fun aad(session: SessionId, relativeName: String): ByteArray = "fv1|${session.value}|$relativeName".toByteArray()

    /** Shift logs live outside any Session: `shifts/<ulid>.jsonl`. */
    fun shiftAad(shift: ShiftId): ByteArray = "fv1|shift|${shift.value}|events.jsonl".toByteArray()
}

/** Size, sha256 (hex, over the plaintext) and `\n` count of a file. */
data class FileDigest(val bytes: Long, val sha256: String, val lines: Int)

internal object PackageIo {
    fun digest(bytes: ByteArray): FileDigest =
        FileDigest(bytes.size.toLong(), sha256Hex(bytes), bytes.count { it == '\n'.code.toByte() })

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    fun readPlain(cipher: FileCipher, f: File, aad: ByteArray): ByteArray = cipher.openRead(f, aad).use { it.readBytes() }

    /**
     * Writes [bytes] to `<f>.tmp` through the cipher (fsync on close), then renames it over [f], so [f]
     * is either absent, the old content, or the complete new content. The temp file uses [f]'s AAD.
     */
    fun writeAtomically(cipher: FileCipher, f: File, aad: ByteArray, bytes: ByteArray) {
        val tmp = File(f.parentFile, f.name + ".tmp")
        cipher.openAppend(tmp, aad).use { it.write(bytes, 0, bytes.size) }
        replace(tmp, f)
    }

    fun replace(from: File, to: File) {
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: AtomicMoveNotSupportedException) {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (e: IOException) {
            throw IOException("cannot rename ${from.name} to ${to.name}", e)
        }
    }
}
