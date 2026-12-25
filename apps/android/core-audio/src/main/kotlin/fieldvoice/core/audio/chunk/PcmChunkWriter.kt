package fieldvoice.core.audio.chunk

import fieldvoice.core.model.SessionId
import fieldvoice.core.security.AppendSink
import fieldvoice.core.security.FileCipher

/**
 * Writes one Session's kept PCM into `audio/NNNN.e<epoch>.f<startFrame>.pcm.part` files through the
 * [FileCipher] append stream (thread T3, 08 §4.1/§4.5). A part closes after exactly [chunkFrames]
 * frames, or early when the audio stops being contiguous ([begin] at a new epoch or after an overrun)
 * or the Session ends ([endPart]). Parts are synced every [syncEveryFrames] frames (2 s by default),
 * so a crash loses at most that much plus the cipher's open segment.
 *
 * `seq` is contiguous within the Session across epochs, starting at [firstSeq]. One thread only.
 */
class PcmChunkWriter(
    private val session: SessionId,
    private val audioDir: java.io.File,
    private val cipher: FileCipher,
    private val chunkFrames: Int = CHUNK_FRAMES,
    private val syncEveryFrames: Int = 32_000,
    firstSeq: Int = 1,
) {
    init {
        require(chunkFrames > 0 && syncEveryFrames > 0 && firstSeq >= 1)
        audioDir.mkdirs()
    }

    /** Seq the next part will get. */
    var nextSeq: Int = firstSeq
        private set

    private var epoch = -1
    private var nextFrame = -1L // absolute frame (within [epoch]) the next written sample has

    private var sink: AppendSink? = null
    private var partSeq = 0
    private var partEpoch = 0
    private var partStart = 0L
    private var partFrames = 0L
    private var unsynced = 0L
    private val bytes = ByteArray(8_192)

    /** True after [begin] until [endPart]. */
    val isPositioned: Boolean get() = nextFrame >= 0

    /** Frames durable in the open part (0 if none). */
    var durableFrames: Long = 0L
        private set

    /**
     * Positions the writer at [startFrame] of [epoch]; following [write]s are those frames. Closes the
     * open part first (returned), since a part never spans a discontinuity.
     */
    fun begin(epoch: Int, startFrame: Long): ClosedPart? {
        require(epoch >= 0 && startFrame >= 0)
        val closed = endPart()
        this.epoch = epoch
        nextFrame = startFrame
        return closed
    }

    /** Appends frames that follow on from the previous ones. Returns parts closed at chunk boundaries. */
    fun write(pcm: ShortArray, off: Int = 0, len: Int = pcm.size - off): List<ClosedPart> {
        require(off >= 0 && len >= 0 && off + len <= pcm.size)
        check(isPositioned) { "begin() first" }
        var closed: MutableList<ClosedPart>? = null
        var i = off
        val end = off + len
        while (i < end) {
            val s = sink ?: openPart()
            val n = minOf(end - i, (chunkFrames - partFrames).toInt(), bytes.size / 2)
            for (j in 0 until n) {
                val v = pcm[i + j].toInt()
                bytes[2 * j] = v.toByte()
                bytes[2 * j + 1] = (v shr 8).toByte()
            }
            s.write(bytes, 0, 2 * n)
            i += n
            partFrames += n
            nextFrame += n
            unsynced += n
            if (partFrames == chunkFrames.toLong()) {
                (closed ?: ArrayList<ClosedPart>().also { closed = it }) += closePart()
            } else if (unsynced >= syncEveryFrames) {
                syncDurable()
            }
        }
        return closed ?: emptyList()
    }

    /** fsync of the open part (also called by the owner on state changes). */
    fun syncDurable() {
        val s = sink ?: return
        durableFrames = s.sync() / 2
        unsynced = 0
    }

    /** Closes the open part, if any, and leaves the writer unpositioned. */
    fun endPart(): ClosedPart? {
        val closed = if (sink != null) closePart() else null
        nextFrame = -1L
        epoch = -1
        return closed
    }

    private fun openPart(): AppendSink {
        check(nextSeq <= ChunkFiles.MAX_SEQ) { "too many chunks" }
        partSeq = nextSeq++
        partEpoch = epoch
        partStart = nextFrame
        partFrames = 0
        durableFrames = 0
        unsynced = 0
        val name = ChunkFiles.partName(partSeq, partEpoch, partStart)
        return cipher.openAppend(java.io.File(audioDir, name), ChunkFiles.aad(session, name)).also { sink = it }
    }

    private fun closePart(): ClosedPart {
        val s = sink!!
        s.close()
        sink = null
        val name = ChunkFiles.partName(partSeq, partEpoch, partStart)
        val part = ClosedPart(partSeq, partEpoch, partStart, partFrames, java.io.File(audioDir, name))
        partFrames = 0
        durableFrames = 0
        unsynced = 0
        return part
    }
}
