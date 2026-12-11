package fieldvoice.capture.sdk.session

import fieldvoice.context.sensors.trail.LocationTrail
import fieldvoice.core.audio.chunk.ChunkEncoder
import fieldvoice.core.audio.chunk.ChunkRecovery
import fieldvoice.core.audio.flac.FlacEncoderBackend
import fieldvoice.core.audio.flac.JvmFlacEncoder
import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.session.SessionAudioFinalizer
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.core.model.session.TrailPoint
import fieldvoice.core.model.session.TrailSliceSource
import fieldvoice.core.security.FileCipher
import java.io.File

/**
 * The audio half of `Sealer` (08 §2.6 step a) over core-audio: recovers every PCM part (torn tail cut
 * to the last durable segment and whole frame, leftover `.flac.tmp` removed), encodes each (an existing
 * FLAC that decodes to the part is kept) and returns the manifest entries. Parts are kept; they are
 * released once Room records the hashes (T2.3).
 */
class ChunkAudioFinalizer(
    private val cipher: FileCipher,
    private val backend: FlacEncoderBackend,
    private val fallback: FlacEncoderBackend = JvmFlacEncoder(),
) : SessionAudioFinalizer {
    override fun finalizeAudio(session: SessionId, audioDir: File): List<SessionManifest.ChunkEntry> {
        if (!audioDir.isDirectory) return emptyList()
        val encoder = ChunkEncoder(session, audioDir, cipher, backend, fallback)
        return ChunkRecovery.recover(session, audioDir, cipher).map { encoder.encode(it).toManifestEntry() }
    }
}

/** `TrailStore.slice` over the in-memory [LocationTrail] (one boot only, 08 §5.2). */
class LocationTrailSlices(private val trail: LocationTrail) : TrailSliceSource {
    override fun slice(boot: Int, fromMonoNs: Long, toMonoNs: Long): List<TrailPoint> =
        trail.slice(boot, MonoNanos(fromMonoNs), MonoNanos(toMonoNs)).points
}
