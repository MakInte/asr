package fieldvoice.core.audio.android

import androidx.test.ext.junit.runners.AndroidJUnit4
import fieldvoice.core.audio.flac.FlacDecoder
import fieldvoice.core.audio.flac.FlacSelfTest
import fieldvoice.core.audio.flac.JvmFlacEncoder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Device check of the MediaCodec FLAC backend (T1.4). Not run in CI (no device); compiled by
 * `:core-audio:compileDebugAndroidTestKotlin`. Run with `./gradlew :core-audio:connectedDebugAndroidTest`.
 * The log line is the M1 data point for choosing the default backend.
 */
@RunWith(AndroidJUnit4::class)
class MediaCodecFlacEncoderTest {
    @Test fun selfTestPasses() {
        val r = FlacSelfTest.run(MediaCodecFlacEncoder())
        android.util.Log.i("FlacSelfTest", r.toLogString())
        assertTrue(r.toLogString(), r.passed)
    }

    @Test fun fullChunkDecodesBitExactly() {
        val pcm = FlacSelfTest.signal(480_000)
        val flac = MediaCodecFlacEncoder().encode(pcm)
        val d = FlacDecoder.decode(flac)
        assertEquals(480_000L, d.info.totalSamples)
        assertTrue(d.md5Matches)
        assertArrayEquals(pcm, d.pcm16())
        val jvm = JvmFlacEncoder().encode(pcm)
        android.util.Log.i("FlacSelfTest", "30s chunk: mediacodec=${flac.size} jvm=${jvm.size} pcm=${pcm.size * 2}")
    }

    @Test fun chooseLogsBothBackends() {
        val (chosen, results) = FlacSelfTest.choose(listOf(MediaCodecFlacEncoder()))
        results.forEach { android.util.Log.i("FlacSelfTest", it.toLogString()) }
        assertEquals("mediacodec", chosen.id)
    }
}
