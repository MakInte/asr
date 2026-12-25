package fieldvoice.capture.sdk.stt

import fieldvoice.core.model.SessionId
import fieldvoice.core.model.session.SessionDraft
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.storage.db.DraftTranscriptEntity
import fieldvoice.wakeword.api.DraftAsr
import fieldvoice.wakeword.api.DraftTranscript
import fieldvoice.wakeword.api.DraftWord
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class DraftTranscriberTest {
    private val id = SessionId("01JF0000000000000000000000")
    private val words = listOf(DraftWord("gas", 400, 700, 0.9f), DraftWord("leak", 700, 1_100, null))

    private inner class Engine : DraftAsr {
        override val id = "sherpa-onnx-asr"
        override val modelId = "m/int8"
        var fed: ShortArray? = null
        var closed = false
        override fun transcribe(pcm: ShortArray): DraftTranscript {
            fed = pcm
            return DraftTranscript("gas leak", words, id, modelId, audioMs = 2_000, computeMs = 500)
        }
        override fun close() { closed = true }
    }

    private class Rig(
        val pcm: ShortArray? = ShortArray(32_000),
        var stored: DraftTranscriptEntity? = null,
        val hot: Boolean = false,
    ) {
        var loads = 0
        var lastEngine: DraftAsr? = null
        val attached = mutableListOf<SessionDraft>()
        var attachResult: () -> String = { "attached" }
    }

    private fun transcriber(r: Rig, engine: () -> DraftAsr = { Engine() }) = DraftTranscriber(
        engine = { r.loads++; engine().also { r.lastEngine = it } },
        audio = { r.pcm },
        existing = { r.stored != null },
        save = { r.stored = it },
        tooHot = { r.hot },
        nowUtcMs = { 1_700_000_000_000 },
        attach = { r.attached += it; r.attachResult() },
    )

    @Test fun `a sealed Session's audio becomes a stored draft, and the model is closed after`() {
        val r = Rig()
        val o = transcriber(r).run(id)
        assertIs<DraftTranscriber.Outcome.Saved>(o)
        val e = r.lastEngine as Engine
        assertEquals(32_000, e.fed!!.size)
        assertTrue(e.closed)
        val d = r.stored!!
        assertEquals(DraftTranscriptEntity(id.value, "sherpa-onnx-asr", "m/int8", "gas leak", d.wordsJson, 1_700_000_000_000), d)
        assertEquals(words, DraftStt.words(d.wordsJson))
        assertFalse("text" in d.wordsJson, "words only, no duplicate of the text")
    }

    @Test fun `an existing draft is kept and the model is never loaded`() {
        val old = DraftTranscriptEntity(id.value, "e", "m", "old", "[]", 1)
        val r = Rig(stored = old)
        assertEquals(DraftTranscriber.Outcome.Skipped("exists"), transcriber(r).run(id))
        assertEquals(old, r.stored)
        assertEquals(0, r.loads)
    }

    @Test fun `a hot phone makes no draft (08 E17)`() {
        val r = Rig(hot = true)
        assertEquals(DraftTranscriber.Outcome.Skipped("thermal"), transcriber(r).run(id))
        assertEquals(0, r.loads)
    }

    @Test fun `unreadable audio (purged, or hardened while locked) makes no draft`() {
        val r = Rig(pcm = null)
        assertEquals(DraftTranscriber.Outcome.Skipped("audio_unreadable"), transcriber(r).run(id))
        assertEquals(DraftTranscriber.Outcome.Skipped("no_audio"), transcriber(Rig(pcm = ShortArray(0))).run(id))
        assertEquals(0, r.loads)
    }

    @Test fun `the model is closed even when transcription fails`() {
        val r = Rig()
        var closed = false
        val failing = object : DraftAsr {
            override val id = "x"
            override val modelId = "y"
            override fun transcribe(pcm: ShortArray): DraftTranscript = error("onnxruntime")
            override fun close() { closed = true }
        }
        runCatching { transcriber(r) { failing }.run(id) }.also { assertTrue(it.isFailure) }
        assertTrue(closed)
        assertEquals(null, r.stored)
    }

    @Test fun `telemetry carries sizes and times, never words`() {
        val t = DraftTranscript("gas leak by the north gate", words, "sherpa-onnx-asr", "m/int8", audioMs = 2_000, computeMs = 500)
        val f = DraftTranscriber.fields(DraftTranscriber.Outcome.Saved(t, "attached"))
        assertEquals(
            mapOf("outcome" to "saved", "model" to "m/int8", "audio_ms" to 2_000L, "compute_ms" to 500L, "rtf" to "0.250", "words" to 2, "package" to "attached"),
            f,
        )
        assertFalse(f.values.any { it.toString().contains("gas") })
        assertEquals(mapOf("outcome" to "skipped", "reason" to "thermal"), DraftTranscriber.fields(DraftTranscriber.Outcome.Skipped("thermal")))
    }

    @Test fun `the saved draft is offered to the package as draft_json (T5_17)`() {
        val r = Rig()
        val o = transcriber(r).run(id)
        assertEquals("attached", (o as DraftTranscriber.Outcome.Saved).packaged)
        val d = r.attached.single()
        assertEquals(
            SessionDraft(
                sessionId = id.value, engine = SessionManifest.EngineId("sherpa-onnx-asr", "m/int8"), createdUtcMs = 1_700_000_000_000,
                audioMs = 2_000, text = "gas leak", computeMs = 500,
                words = listOf(SessionDraft.Word("gas", 400, 700, 0.9), SessionDraft.Word("leak", 700, 1_100, null)),
            ),
            d,
        )
    }

    @Test fun `a package that can't take the draft still leaves the preview`() {
        val r = Rig().apply { attachResult = { throw java.io.IOException("disk") } }
        val o = transcriber(r).run(id)
        assertEquals("failed", (o as DraftTranscriber.Outcome.Saved).packaged)
        assertTrue(r.stored != null)
    }

    @Test fun `draft json words keep to the schema`() {
        val long = "x".repeat(200)
        val t = DraftTranscript("$long ok", listOf(DraftWord(long, 0, 10, 1.2f), DraftWord("", 10, 20, null), DraftWord("ok", 20, 30, 0.33333f)),
            "e", "m", audioMs = 30, computeMs = 1)
        val d = DraftStt.sessionDraft(id, t, 5)
        assertEquals(listOf(128, 2), d.words.map { it.w.length })
        assertEquals(listOf(1.0, 0.333), d.words.map { it.conf })
        assertEquals(d.words.joinToString(" ") { it.w }, d.text)
    }
}
