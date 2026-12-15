package fieldvoice.core.audio.chunk

import fieldvoice.core.model.SessionId
import fieldvoice.core.model.session.EventBody
import fieldvoice.core.model.session.SessionManifest
import java.io.File

/** 30 s at 16 kHz (08 §4.5). */
const val CHUNK_FRAMES: Int = 480_000

/**
 * A PCM part that is complete: closed at a chunk boundary, at an epoch end/overrun, at session end, or
 * recovered after a crash. Raw s16le mono at 16 kHz, stored through the `FileCipher`.
 * All frames lie in one [epoch] and are contiguous from [startFrame].
 */
data class ClosedPart(val seq: Int, val epoch: Int, val startFrame: Long, val frames: Long, val file: File) {
    init {
        require(seq in 1..ChunkFiles.MAX_SEQ && epoch >= 0 && startFrame >= 0 && frames in 0..Int.MAX_VALUE / 2)
    }
}

/** A finished FLAC chunk; [bytes] and [sha256Hex] are over the plaintext FLAC (08 §4.5). */
data class EncodedChunk(
    val seq: Int,
    val epoch: Int,
    val startFrame: Long,
    val frames: Long,
    val file: File,
    val bytes: Long,
    val sha256Hex: String,
    /** Backend that produced the file (`jvm-fixed`, `mediacodec`), for logs. */
    val encoderId: String,
) {
    /** Path relative to the Session directory, as the manifest names it. */
    val name: String get() = ChunkFiles.manifestName(seq)

    fun toManifestEntry() = SessionManifest.ChunkEntry(seq, name, epoch, startFrame, frames, bytes, sha256Hex)

    fun toEvent() = EventBody.Chunk(chunkSeq = seq, epoch = epoch, startFrame = startFrame, frames = frames, sha256 = sha256Hex)
}

/** File names inside `sessions/<ulid>/audio/` and the AAD bound to each. */
object ChunkFiles {
    const val MAX_SEQ = 9_999 // manifest pattern ^audio/[0-9]{4}\.flac$
    private const val PART_SUFFIX = ".pcm.part"
    private val PART = Regex("""^(\d{4})\.e(\d+)\.f(\d+)\.pcm\.part$""")

    /**
     * Epoch and start frame are in the part's name, so a crash can't separate the audio from where
     * it belongs (the file is created with its metadata, atomically).
     */
    fun partName(seq: Int, epoch: Int, startFrame: Long) = "%04d.e%d.f%d%s".format(seq, epoch, startFrame, PART_SUFFIX)

    fun flacName(seq: Int) = "%04d.flac".format(seq)

    fun tmpName(seq: Int) = "%04d.flac.tmp".format(seq)

    fun manifestName(seq: Int) = "audio/" + flacName(seq)

    fun isPart(name: String) = name.endsWith(PART_SUFFIX)

    /** (seq, epoch, startFrame) or null if [name] isn't a part file. */
    fun parsePart(name: String): Triple<Int, Int, Long>? =
        PART.matchEntire(name)?.destructured?.let { (s, e, f) -> Triple(s.toInt(), e.toInt(), f.toLong()) }

    /** AAD = "fv1|" + session + "|audio/" + file name (10 §4.2). A temp file uses its final name's AAD. */
    fun aad(session: SessionId, fileName: String): ByteArray = "fv1|${session.value}|audio/$fileName".toByteArray()
}
