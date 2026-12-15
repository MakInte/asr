package fieldvoice.capture.sdk.kws

import fieldvoice.capture.sdk.state.KeywordSetName
import fieldvoice.core.audio.PcmRing
import fieldvoice.core.model.AudioEpoch
import fieldvoice.core.model.MonoNanos
import fieldvoice.wakeword.api.ListenEvent
import fieldvoice.wakeword.sherpa.SherpaModelFiles
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** T3.2: finding the models on the device and loading them on the capture thread. */
class ListeningTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun touch(f: File) { f.parentFile.mkdirs(); f.writeText("x") }

    @Test fun `available only when every KWS file and the VAD model are present`() {
        val models = tmp.newFolder("models")
        assertFalse(Listening.available(models))
        SherpaModelFiles.gigaspeech(Listening.kwsDir(models)).all.forEach(::touch)
        assertFalse(Listening.available(models), "no VAD yet")
        touch(File(models, "vad/silero_vad.onnx"))
        assertTrue(Listening.available(models))
        File(Listening.kwsDir(models), "tokens.txt").delete()
        assertFalse(Listening.available(models))
    }

    @Test fun `the manifest names the pilot engines`() {
        assertEquals("sherpa-kws", Listening.engines.wake.id)
        assertTrue(Listening.engines.wake.modelId!!.startsWith(SherpaModelFiles.GIGASPEECH_3_3M))
        assertEquals("silero-vad", Listening.engines.vad.id)
    }

    private class CountingListener : KeywordListener {
        override val engineId = "c"; override val modelId = "c"
        var pumps = 0; var closed = false
        override fun pump(ring: PcmRing, set: KeywordSetName): List<ListenEvent> { pumps++; return emptyList() }
        override fun close() { closed = true }
    }

    private val ring = PcmRing(AudioEpoch(0, MonoNanos(0), 1), 1 shl 12)

    @Test fun `the lazy listener builds on the first real pump, once, and closes what it built`() {
        var builds = 0
        val inner = CountingListener()
        val lazy = LazyListener("c", "c") { builds++; inner }
        lazy.pump(ring, KeywordSetName.NONE)
        assertEquals(0, builds, "NONE before anything is built loads nothing")
        lazy.pump(ring, KeywordSetName.IDLE)
        lazy.pump(ring, KeywordSetName.RECORDING)
        lazy.pump(ring, KeywordSetName.NONE)
        assertEquals(1, builds)
        assertEquals(3, inner.pumps)
        lazy.close()
        assertTrue(inner.closed)
        assertFailsWith<IllegalStateException> { lazy.pump(ring, KeywordSetName.IDLE) }
    }

    @Test fun `a build failure reaches the caller`() {
        val lazy = LazyListener("c", "c") { throw UnsatisfiedLinkError("no sherpa-onnx-jni") }
        assertFailsWith<UnsatisfiedLinkError> { lazy.pump(ring, KeywordSetName.IDLE) }
    }
}
