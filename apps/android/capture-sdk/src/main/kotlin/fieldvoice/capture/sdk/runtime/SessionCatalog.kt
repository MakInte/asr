package fieldvoice.capture.sdk.runtime

import fieldvoice.capture.sdk.SessionSummary
import fieldvoice.capture.sdk.session.ChunkAudioFinalizer
import fieldvoice.capture.sdk.session.LocationTrailSlices
import fieldvoice.context.sensors.trail.LocationTrail
import fieldvoice.core.audio.flac.JvmFlacEncoder
import fieldvoice.core.model.SessionId
import fieldvoice.storage.SealResult
import fieldvoice.storage.Sealer
import fieldvoice.storage.SessionFileStore

/** The sealed Sessions on this device, newest first (file-based until Room, T2.3). */
class SessionCatalog(private val store: SessionFileStore) {
    fun sealed(): List<SessionSummary> = store.list().mapNotNull { id ->
        val m = runCatching { store.readManifest(id) }.getOrNull() ?: return@mapNotNull null
        SessionSummary(
            id = id.value,
            shiftId = m.shiftId,
            createdUtcMs = m.createdUtcMs,
            durationMs = m.audio.chunks.sumOf { it.frames } * 1_000 / m.audio.sampleRate,
            chunks = m.audio.chunks.size,
            trigger = m.start.trigger.name.lowercase(),
            endReason = m.end.reason.name.lowercase(),
        )
    }.sortedByDescending { it.createdUtcMs }

    /**
     * Startup recovery (08 §2.6): seals every Session left without a manifest by a process death.
     * Uses the JVM FLAC encoder (no MediaCodec self-test at startup). Call before a shift starts.
     */
    fun recoverUnsealed(trail: LocationTrail, onError: (SessionId, Throwable) -> Unit = { _, _ -> }): Map<SessionId, SealResult> {
        val sealer = Sealer(store, ChunkAudioFinalizer(store.cipher, JvmFlacEncoder()), LocationTrailSlices(trail))
        return store.list().filterNot { store.isSealed(it) }.associateWith { id ->
            try {
                sealer.recover(id)
            } catch (t: Exception) {
                onError(id, t)
                SealResult.Unrecoverable(t.message ?: t.javaClass.simpleName)
            }
        }
    }
}
