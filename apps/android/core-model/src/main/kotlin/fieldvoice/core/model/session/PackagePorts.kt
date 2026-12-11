package fieldvoice.core.model.session

import fieldvoice.core.model.SessionId
import java.io.File

/**
 * Where events go (08 §1.5). The capture service routes every event to the shift log and, while a
 * Session is recording, also to that Session's `events.jsonl`. The log assigns `seq`.
 * Thread-safe in every implementation.
 */
fun interface EventSink {
    fun emit(tMonoNs: Long, boot: Int, body: EventBody, tUtcMs: Long?)
}

/**
 * Seal step (a) of 08 §2.6, the audio half: recover every PCM part left in [audioDir] (torn tail cut
 * to the last durable segment), encode each to `NNNN.flac` (an existing FLAC that verifies is kept),
 * and return **every** chunk of the Session ordered by seq. Idempotent.
 *
 * Implemented where the FLAC encoder lives (`capture-sdk` over `core-audio`), so `storage` never sees
 * audio code (10 §0.1).
 */
fun interface SessionAudioFinalizer {
    fun finalizeAudio(session: SessionId, audioDir: File): List<SessionManifest.ChunkEntry>

    /**
     * As above, given the `chunk` events already durable in the Session's log ([logged]). Capture
     * releases a chunk's PCM part once its `chunk` event is fsynced (T2.9), so a chunk may exist only as
     * `NNNN.flac` + its logged event; an implementation that releases parts must list those too (after
     * checking the FLAC's sha256). The default ignores [logged].
     */
    fun finalizeAudio(session: SessionId, audioDir: File, logged: List<EventBody.Chunk>): List<SessionManifest.ChunkEntry> =
        finalizeAudio(session, audioDir)
}

/**
 * The location trail as the sealer sees it (08 §1.5 `TrailStore.slice`): points of [boot] with
 * `t_mono_ns` in `[fromMonoNs, toMonoNs]`. Implemented over `context-sensors`' `LocationTrail`.
 */
fun interface TrailSliceSource {
    fun slice(boot: Int, fromMonoNs: Long, toMonoNs: Long): List<TrailPoint>
}
