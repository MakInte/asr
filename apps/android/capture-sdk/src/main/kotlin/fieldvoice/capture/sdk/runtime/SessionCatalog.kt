package fieldvoice.capture.sdk.runtime

import fieldvoice.capture.sdk.SessionSummary
import fieldvoice.capture.sdk.session.ChunkAudioFinalizer
import fieldvoice.capture.sdk.session.LocationTrailSlices
import fieldvoice.capture.sdk.session.PartRelease
import fieldvoice.context.sensors.trail.LocationTrail
import fieldvoice.core.audio.flac.JvmFlacEncoder
import fieldvoice.core.model.SessionId
import fieldvoice.core.security.isKeyLocked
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
     * A hardened Session whose key is locked (T5.7) is left out, untouched: the next sweep after an
     * unlock seals it. It is never reported [SealResult.Unrecoverable], which would fail it.
     */
    fun recoverUnsealed(trail: LocationTrail, onError: (SessionId, Throwable) -> Unit = { _, _ -> }): Map<SessionId, SealResult> {
        val sealer = Sealer(store, ChunkAudioFinalizer(store.cipher, JvmFlacEncoder()), LocationTrailSlices(trail))
        val out = LinkedHashMap<SessionId, SealResult>()
        for (id in store.list()) {
            try {
                if (store.isSealed(id)) continue
                out[id] = sealer.recover(id).also { r ->
                    if (r is SealResult.Sealed) PartRelease.releaseSealed(store.dir(id).audio, r.manifest)
                }
            } catch (t: Exception) {
                onError(id, t)
                if (!isKeyLocked(t)) out[id] = SealResult.Unrecoverable(t.message ?: t.javaClass.simpleName)
            }
        }
        return out
    }

    /**
     * PCM parts still next to a sealed package's FLACs (left by builds before T2.9, or by a death between
     * the seal and the release): the manifest covers them, so they go. Returns how many were deleted.
     */
    fun releaseSealedParts(): Int = store.list().sumOf { id ->
        val m = runCatching { store.readManifest(id) }.getOrNull() ?: return@sumOf 0
        runCatching { PartRelease.releaseSealed(store.dir(id).audio, m) }.getOrDefault(0)
    }
}
