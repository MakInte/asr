package fieldvoice.capture.sdk.review

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.PlaybackParams
import android.os.Handler
import android.os.Looper
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.review.PlaybackController
import fieldvoice.core.model.review.PlaybackState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * [PlaybackController] over a static [AudioTrack]: the whole Session (a few MB of PCM at most) decoded
 * by [read] into memory, never to a file. Position is polled on the main looper while playing.
 *
 * Main thread only, except [load] (which switches to IO for the decode).
 */
class AndroidPlaybackController(
    private val read: (SessionId) -> SessionPcm?,
) : PlaybackController {
    private val _state = MutableStateFlow(PlaybackState())
    override val state: StateFlow<PlaybackState> = _state.asStateFlow()

    private var track: AudioTrack? = null
    private var frames = 0
    private var rate = 16_000
    private val main = Handler(Looper.getMainLooper())
    private val poll = object : Runnable {
        override fun run() {
            val t = track ?: return
            val head = t.playbackHeadPosition
            if (head >= frames) {
                t.stop()
                _state.value = _state.value.copy(playing = false, positionMs = ms(frames))
                return
            }
            _state.value = _state.value.copy(positionMs = ms(head))
            main.postDelayed(this, POLL_MS)
        }
    }

    override suspend fun load(session: SessionId): Boolean {
        val pcm = withContext(Dispatchers.IO) { read(session) } ?: return false.also { _state.value = PlaybackState() }
        release()
        if (pcm.samples.isEmpty()) return false
        val t = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(pcm.sampleRate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(pcm.samples.size * 2)
            .build()
        t.write(pcm.samples, 0, pcm.samples.size)
        track = t
        frames = pcm.samples.size
        rate = pcm.sampleRate
        _state.value = PlaybackState(loaded = true, durationMs = pcm.durationMs, speed = _state.value.speed)
        return true
    }

    override fun playFrom(offsetMs: Long) {
        val t = track ?: return
        main.removeCallbacks(poll)
        if (t.playState != AudioTrack.PLAYSTATE_STOPPED) t.pause()
        // A static track that played to its end must be stopped and reloaded before it plays again.
        t.stop()
        t.reloadStaticData()
        t.playbackHeadPosition = frame(offsetMs)
        t.play()
        _state.value = _state.value.copy(playing = true, positionMs = ms(frame(offsetMs)))
        main.post(poll)
    }

    override fun pause() {
        val t = track ?: return
        main.removeCallbacks(poll)
        if (t.playState == AudioTrack.PLAYSTATE_PLAYING) t.pause()
        _state.value = _state.value.copy(playing = false, positionMs = ms(t.playbackHeadPosition.coerceAtMost(frames)))
    }

    override fun seekBy(deltaMs: Long) {
        val to = (_state.value.positionMs + deltaMs).coerceIn(0, ms(frames))
        if (_state.value.playing) playFrom(to) else _state.value = _state.value.copy(positionMs = to)
    }

    override fun setSpeed(x: Float) {
        _state.value = _state.value.copy(speed = x)
        track?.let { t -> runCatching { t.playbackParams = PlaybackParams().setSpeed(x).setPitch(1f) } }
    }

    override fun release() {
        main.removeCallbacks(poll)
        track?.release()
        track = null
        frames = 0
        _state.value = PlaybackState(speed = _state.value.speed)
    }

    private fun frame(ms: Long) = (ms.coerceAtLeast(0) * rate / 1000).toInt().coerceAtMost(frames)
    private fun ms(frame: Int) = frame * 1000L / rate

    private companion object {
        const val POLL_MS = 50L
    }
}
