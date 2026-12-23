package fieldvoice.wakeword.sherpa

import fieldvoice.core.model.FramePos
import fieldvoice.wakeword.api.Keyword
import fieldvoice.wakeword.api.KeywordRole
import fieldvoice.wakeword.api.KeywordSet
import fieldvoice.wakeword.api.PilotKeywordSets
import fieldvoice.wakeword.api.VoiceCommandKeywords
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Engine logic against a scripted backend; the real model runs in [HostReplayTest]. */
class SherpaKwsEngineTest {
    /** Fires [label] once the stream has seen [atSample] samples since its last reset. */
    private class FakeStream(val keywords: String) : KwsStream {
        var fed = 0L; var resets = 0; var closed = false
        var fire: Pair<Long, KwsHit>? = null
        private var pending = 0
        override fun acceptWaveform(samples: FloatArray) { fed += samples.size; pending++ }
        override fun isReady() = pending > 0
        override fun decode() { pending-- }
        override fun keyword(): KwsHit? = fire?.takeIf { fed >= it.first }?.second?.also { fire = null }
        override fun reset() { resets++; fed = 0 }
        override fun close() { closed = true }
    }
    private class FakeBackend : KwsBackend {
        val streams = mutableListOf<FakeStream>()
        var closed = false
        override fun createStream(keywords: String) = FakeStream(keywords).also { streams += it }
        override fun close() { closed = true }
    }

    private val backend = FakeBackend()
    private val engine = SherpaKwsEngine(backend, "model-x")
    private val block = ShortArray(640)

    @Test fun `keyword lines carry tokens, boost, threshold and the id as label`() {
        engine.prepare(listOf(PilotKeywordSets.IDLE, PilotKeywordSets.RECORDING))
        assertEquals(2, backend.streams.size)
        assertEquals(
            listOf(
                "▁OKAY ▁ARE ▁S C RI B E :1.500 #0.150 @start.okay_rscribe",
                "▁OKAY ▁OUR ▁S C RI B E :1.500 #0.150 @start.okay_rscribe",
                "▁OKAY ▁ R ▁S C RI B E :1.500 #0.150 @start.okay_rscribe",
                "▁OKAY ▁FI EL D ▁ VO IC E :1.500 #0.250 @start.okay_field_voice",
            ),
            backend.streams[0].keywords.split("/"),
        )
        val rec = backend.streams[1].keywords.split("/")
        assertEquals(5 + VoiceCommandKeywords.ALL.sumOf { it.spoken.size }, rec.size)
        assertEquals("▁CAN CE L ▁RE C OR D ING :1.500 #0.350 @cancel.cancel_recording", rec[2])
    }

    @Test fun `phrases put together word by word spell as the model's own tokenizer does (T8_5)`() {
        // Every generated phrase whose words are all in the word table: the word-by-word spelling is the table's.
        var checked = 0
        GigaspeechKwsTokens.TABLE.forEach { (phrase, pieces) ->
            if (phrase.split(' ').all { it in GigaspeechKwsTokens.WORDS }) {
                assertEquals(pieces, engine.spell(phrase), phrase)
                assertEquals(pieces, SherpaKwsEngine(backend, "m", tokenTable = emptyMap()).spell(phrase), phrase)
                checked++
            }
        }
        assertTrue(checked >= 5, "only $checked phrases to compare")
        val pole = VoiceCommandKeywords.asset("P-4417", "pole")!!
        assertTrue(engine.canSpell(pole))
        assertEquals("▁PO LE ▁P ▁FOUR ▁FOUR ▁ONE ▁SE VE N", engine.spell(pole.spoken.single()))
        assertTrue(!engine.canSpell(Keyword("asset.x1", KeywordRole.COMMAND, "zork one", sounds = listOf("zork one"))))
        assertNull(engine.spell("  "))
        engine.prepare(listOf(KeywordSet("recording", PilotKeywordSets.RECORDING.keywords + pole)))
        assertTrue(backend.streams.last().keywords.endsWith("#0.300 @asset.p4417"))
    }

    @Test fun `every pilot keyword has tokens, and a phrase without tokens is refused`() {
        PilotKeywordSets.ALL.forEach { engine.keywordsString(it) }
        val odd = KeywordSet("odd", listOf(Keyword("start.zork", KeywordRole.START, "zork")))
        assertFailsWith<IllegalArgumentException> { engine.prepare(listOf(odd)) }
        engine.prepare(listOf(KeywordSet("odd", listOf(Keyword("start.zork", KeywordRole.START, "zork", tokens = "▁Z OR K")))))
        assertTrue(backend.streams.last().keywords.startsWith("▁Z OR K "))
    }

    @Test fun `a keyword said several ways is one line per way, all under its id (T7_10)`() {
        val k = Keyword("start.okay_rscribe", KeywordRole.START, "okay rscribe", threshold = 0.2f, sounds = listOf("okay are scribe", "okay our scribe"))
        assertEquals(
            "▁OKAY ▁ARE ▁S C RI B E :1.500 #0.200 @start.okay_rscribe/▁OKAY ▁OUR ▁S C RI B E :1.500 #0.200 @start.okay_rscribe",
            engine.keywordsString(KeywordSet("idle", listOf(k))),
        )
        val unknown = k.copy(sounds = listOf("okay are scribe", "okay zork"))
        assertFailsWith<IllegalArgumentException> { engine.keywordsString(KeywordSet("idle", listOf(unknown))) }
    }

    @Test fun `a hit maps to frames of the epoch, err early, and resets the stream`() {
        engine.prepare(PilotKeywordSets.ALL)
        engine.activate("idle", FramePos(100_000), epoch = 3)
        val idle = backend.streams[0]
        val resetsBefore = idle.resets
        idle.fire = 6_400L to KwsHit("start.okay_field_voice", floatArrayOf(1.0f, 1.5f, 1.7f))

        var at = 100_000L
        val hits = (0 until 10).flatMap { engine.accept(block, 0, 640, FramePos(at)).also { at += 640 } }
        assertEquals(1, hits.size)
        val d = hits.single()
        assertEquals("start.okay_field_voice", d.keyword.id)
        assertEquals(3, d.epoch)
        assertEquals("sherpa-kws", d.engineId)
        assertEquals("model-x", d.modelId)
        assertNull(d.score, "sherpa exposes no confidence")
        assertEquals(FramePos(106_400), d.endFrame, "end = end of decoded audio")
        // span 0.7 s = 11 200 frames, margin 16 000 → clamped to the stream origin.
        assertEquals(FramePos(100_000), d.startFrame)
        assertEquals(resetsBefore + 1, idle.resets)
    }

    @Test fun `start is end minus token span minus margin when the origin is far back`() {
        engine.prepare(listOf(PilotKeywordSets.IDLE))
        engine.activate("idle", FramePos(0), 0)
        backend.streams[0].fire = 64_000L to KwsHit("start.okay_field_voice", floatArrayOf(2.0f, 2.5f))
        var at = 0L
        val d = (0 until 100).flatMap { engine.accept(block, 0, 640, FramePos(at)).also { at += 640 } }.single()
        assertEquals(FramePos(64_000), d.endFrame)
        assertEquals(FramePos(64_000 - 8_000 - 16_000), d.startFrame)
    }

    @Test fun `a non-contiguous block resets the stream at the new position`() {
        engine.prepare(listOf(PilotKeywordSets.IDLE))
        engine.activate("idle", FramePos(0), 0)
        val s = backend.streams[0]
        engine.accept(block, 0, 640, FramePos(0))
        val r = s.resets
        engine.accept(block, 0, 640, FramePos(640))
        assertEquals(r, s.resets)
        engine.accept(block, 0, 640, FramePos(5_000))
        assertEquals(r + 1, s.resets)
        assertEquals(640L, s.fed)
    }

    @Test fun `activate switches streams without reloading, labels of other sets are ignored`() {
        engine.prepare(PilotKeywordSets.ALL)
        val created = backend.streams.size
        engine.activate("recording", FramePos(0), 0)
        assertEquals("recording", engine.activeSet)
        engine.activate("review", FramePos(0), 0)
        assertEquals(created, backend.streams.size)
        // "stop recording" is a recording-set phrase: the review stream must not report it.
        backend.streams[3].fire = 0L to KwsHit("end.stop_recording", floatArrayOf())
        assertTrue(engine.accept(block, 0, 640, FramePos(0)).isEmpty())
        assertFailsWith<IllegalArgumentException> { engine.activate("nope", FramePos(0), 0) }
    }

    @Test fun `threshold boost rebuilds streams with raised thresholds and keeps the active set`() {
        engine.prepare(listOf(PilotKeywordSets.REVIEW))
        engine.activate("review", FramePos(0), 1)
        engine.setThresholdBoost(0.10f)
        assertTrue(backend.streams[0].closed)
        assertTrue(backend.streams[1].keywords.contains("#0.350 @confirm.yes_confirm"))
        assertEquals("review", engine.activeSet)
        engine.close()
        assertTrue(backend.closed && backend.streams.all { it.closed })
    }

    @Test fun `no active set means no detections`() {
        engine.prepare(PilotKeywordSets.ALL)
        assertTrue(engine.accept(block, 0, 640, FramePos(0)).isEmpty())
    }
}
