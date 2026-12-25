package fieldvoice.capture.sdk.review

import fieldvoice.core.audio.flac.FlacDecoder
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.storage.SessionFileStore

/** A Session's audio as one mono 16-bit buffer on its own timeline (the one word timestamps use). */
class SessionPcm(val samples: ShortArray, val sampleRate: Int) {
    val durationMs: Long get() = samples.size * 1000L / sampleRate
}

/**
 * Reads a Session's evidence audio for the review screen (08 §6.4): each chunk decrypted and decoded in
 * memory, never written out in the clear (10 §4). Chunks are joined in `seq` order, as the server
 * joins them, so a time from the transcript is a position in [SessionPcm.samples].
 */
object SessionAudio {
    /** Null when the package or any chunk is missing or unreadable (purged by retention, never sealed here). */
    fun read(store: SessionFileStore, id: SessionId): SessionPcm? = runCatching {
        val m = store.readManifest(id) ?: return null
        join(m.audio.chunks, m.audio.sampleRate) { store.readPackageFile(id, it) }
    }.getOrNull()

    /** [chunks]' FLAC files (read by their manifest path) decoded and joined; a chunk shorter than its entry says is padded with silence. */
    fun join(chunks: List<SessionManifest.ChunkEntry>, sampleRate: Int, read: (String) -> ByteArray): SessionPcm {
        val sorted = chunks.sortedBy { it.seq }
        val total = sorted.sumOf { it.frames }
        require(total <= Int.MAX_VALUE) { "too long" }
        val out = ShortArray(total.toInt())
        var at = 0
        for (c in sorted) {
            val pcm = FlacDecoder.decode(read(c.file)).pcm16()
            val n = minOf(pcm.size.toLong(), c.frames).toInt()
            System.arraycopy(pcm, 0, out, at, n)
            at += c.frames.toInt()
        }
        return SessionPcm(out, sampleRate)
    }
}
