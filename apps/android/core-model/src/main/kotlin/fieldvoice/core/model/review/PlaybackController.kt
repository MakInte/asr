package fieldvoice.core.model.review

import fieldvoice.core.model.SessionId
import kotlinx.coroutines.flow.StateFlow

/**
 * The review screen's evidence audio (08 §1.2 port, 04 §2.3 item 5). Positions are milliseconds on the
 * Session's own timeline, the one word timestamps (`Word.tMs`) use: frame 0 of the recording.
 *
 * [load] decrypts and decodes the Session's audio off the caller's thread; the rest are cheap and safe
 * on the main thread. Nothing plays until [playFrom] is called.
 */
interface PlaybackController {
    /** False when the Session's audio is not on the phone (purged, never recorded here, unreadable). */
    suspend fun load(session: SessionId): Boolean

    fun playFrom(offsetMs: Long)
    fun pause()
    fun seekBy(deltaMs: Long)
    fun setSpeed(x: Float)
    fun release()

    val state: StateFlow<PlaybackState>
}

data class PlaybackState(
    val loaded: Boolean = false,
    val playing: Boolean = false,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val speed: Float = 1f,
)
