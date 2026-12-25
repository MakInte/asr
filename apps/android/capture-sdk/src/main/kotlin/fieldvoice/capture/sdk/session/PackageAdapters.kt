package fieldvoice.capture.sdk.session

import fieldvoice.context.sensors.trail.LocationTrail
import fieldvoice.core.audio.chunk.ChunkEncoder
import fieldvoice.core.audio.chunk.ChunkFiles
import fieldvoice.core.audio.chunk.ChunkRecovery
import fieldvoice.core.audio.flac.FlacEncoderBackend
import fieldvoice.core.audio.flac.JvmFlacEncoder
import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.session.EventBody
import fieldvoice.core.model.session.SessionAudioFinalizer
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.core.model.session.TrailPoint
import fieldvoice.core.model.session.TrailSliceSource
import fieldvoice.core.security.FileCipher
import fieldvoice.core.security.KeyLockedException
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * The audio half of `Sealer` (08 §2.6 step a) over core-audio: recovers every PCM part (torn tail cut
 * to the last durable segment and whole frame, leftover `.flac.tmp` removed), encodes each (an existing
 * FLAC that decodes to the part is kept) and returns the manifest entries.
 *
 * Capture releases a part once its `chunk` event is durable (T2.9, [PartRelease]), so a chunk can also
 * be just `NNNN.flac` plus its logged event: those are listed from [finalizeAudio]'s `logged` events
 * after the FLAC's plaintext sha256 is checked against the event (a mismatch leaves the seq out, so the
 * sealer reports the package as unrecoverable instead of sealing wrong audio).
 */
class ChunkAudioFinalizer(
    private val cipher: FileCipher,
    private val backend: FlacEncoderBackend,
    private val fallback: FlacEncoderBackend = JvmFlacEncoder(),
) : SessionAudioFinalizer {
    override fun finalizeAudio(session: SessionId, audioDir: File): List<SessionManifest.ChunkEntry> =
        finalizeAudio(session, audioDir, emptyList())

    override fun finalizeAudio(session: SessionId, audioDir: File, logged: List<EventBody.Chunk>): List<SessionManifest.ChunkEntry> {
        if (!audioDir.isDirectory) return emptyList()
        val encoder = ChunkEncoder(session, audioDir, cipher, backend, fallback)
        val fromParts = ChunkRecovery.recover(session, audioDir, cipher).map { encoder.encode(it).toManifestEntry() }.associateBy { it.seq }
        val released = logged.filter { it.chunkSeq !in fromParts }.mapNotNull { e -> releasedChunk(session, audioDir, e) }
        return (fromParts.values + released).sortedBy { it.seq }
    }

    private fun releasedChunk(session: SessionId, audioDir: File, e: EventBody.Chunk): SessionManifest.ChunkEntry? {
        val sha = e.sha256 ?: return null
        val f = File(audioDir, ChunkFiles.flacName(e.chunkSeq))
        if (!f.isFile) return null
        // Locked (hardened mode) is not "missing": rethrow so sealing waits for an unlock instead of dropping the chunk.
        val plain = try { cipher.openRead(f, ChunkFiles.aad(session, f.name)).use { it.readBytes() } } catch (e: KeyLockedException) { throw e } catch (_: IOException) { return null }
        if (sha256Hex(plain) != sha) return null
        return SessionManifest.ChunkEntry(e.chunkSeq, ChunkFiles.manifestName(e.chunkSeq), e.epoch, e.startFrame, e.frames, plain.size.toLong(), sha)
    }
}

/**
 * Releasing PCM parts (T2.6 left them all on disk). A part goes once its chunk is durable: the FLAC is
 * written and verified **and** its `chunk` event is fsynced in the Session log (capture, per chunk), or
 * the sealed manifest lists the chunk (recovery, retention). The sealer then rebuilds the chunk from the
 * FLAC and the logged event ([ChunkAudioFinalizer]).
 */
object PartRelease {
    /** Deletes every part of a sealed package whose seq the [manifest] lists with an existing FLAC. Returns the count. */
    fun releaseSealed(audioDir: File, manifest: SessionManifest): Int {
        val sealed = manifest.audio.chunks.map { it.seq }.toSet()
        return audioDir.listFiles().orEmpty().count { f ->
            val seq = ChunkFiles.parsePart(f.name)?.first ?: return@count false
            seq in sealed && File(audioDir, ChunkFiles.flacName(seq)).isFile && f.delete()
        }
    }
}

private fun sha256Hex(b: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it.toInt() and 0xFF) }

/** `TrailStore.slice` over the in-memory [LocationTrail] (one boot only, 08 §5.2). */
class LocationTrailSlices(private val trail: LocationTrail) : TrailSliceSource {
    override fun slice(boot: Int, fromMonoNs: Long, toMonoNs: Long): List<TrailPoint> =
        trail.slice(boot, MonoNanos(fromMonoNs), MonoNanos(toMonoNs)).points
}
