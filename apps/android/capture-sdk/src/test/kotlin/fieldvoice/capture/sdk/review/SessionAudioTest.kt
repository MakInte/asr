package fieldvoice.capture.sdk.review

import fieldvoice.core.audio.flac.JvmFlacEncoder
import fieldvoice.core.model.session.SessionManifest
import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class SessionAudioTest {
    @Test fun `chunks are joined in seq order, whatever their epoch's start frame`() {
        val a = ShortArray(1600) { (it % 100).toShort() }
        val b = ShortArray(800) { (-it).toShort() }
        val files = mapOf("audio/0001.flac" to JvmFlacEncoder().encode(a), "audio/0002.flac" to JvmFlacEncoder().encode(b))
        // The second chunk is the first of a new epoch (start frame 0 again) and listed first.
        val chunks = listOf(
            SessionManifest.ChunkEntry(2, "audio/0002.flac", epoch = 1, startFrame = 0, frames = 800, bytes = 0, sha256 = ""),
            SessionManifest.ChunkEntry(1, "audio/0001.flac", epoch = 0, startFrame = 0, frames = 1600, bytes = 0, sha256 = ""),
        )
        val pcm = SessionAudio.join(chunks, 16_000) { files.getValue(it) }
        assertEquals(2400, pcm.samples.size)
        assertEquals(150, pcm.durationMs)
        assertContentEquals(a + b, pcm.samples)
    }
}
