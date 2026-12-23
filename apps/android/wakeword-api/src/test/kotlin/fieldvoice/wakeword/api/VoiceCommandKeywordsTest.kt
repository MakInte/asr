package fieldvoice.wakeword.api

import fieldvoice.core.voice.VoiceCommand
import fieldvoice.core.voice.VoiceGrammar
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VoiceCommandKeywordsTest {
    @Test fun `one keyword per command and ETR, each reading back as its command`() {
        val ids = VoiceCommandKeywords.ALL.map { it.id }
        assertEquals(ids.distinct(), ids)
        assertTrue("command.mark_fixed" in ids && "command.mark_in_progress" in ids && "command.take_photo" in ids)
        assertTrue("command.road_blocked" in ids && "command.flooding" in ids && "command.etr_120" in ids)
        assertEquals(VoiceGrammar.phrases.size + VoiceGrammar.ETR_MINUTES.size, ids.size)
        VoiceCommandKeywords.ALL.forEach { k ->
            val cmd = VoiceCommandKeywords.command(k)
            assertTrue(cmd != null, k.id)
            k.spoken.forEach { said -> assertEquals(cmd, VoiceGrammar.parse(said), "${k.id}: '$said'") }
        }
        assertEquals(VoiceCommand.Etr(120), VoiceCommandKeywords.command(VoiceCommandKeywords.ETR.first { it.id == "command.etr_120" }))
        assertEquals("ETR two hours", VoiceCommandKeywords.ETR.first { it.id == "command.etr_120" }.phrase)
    }

    @Test fun `each group carries its own threshold and boost (job commands, alerts, the rest)`() {
        VoiceCommandKeywords.ALL.forEach { k ->
            val c = VoiceCommandKeywords.command(k)!!
            val (t, b) = when {
                c.endsReport -> VoiceCommandKeywords.JOB_THRESHOLD to VoiceCommandKeywords.JOB_BOOST
                c is VoiceCommand.Alert -> VoiceCommandKeywords.ALERT_THRESHOLD to VoiceCommandKeywords.ALERT_BOOST
                else -> VoiceCommandKeywords.THRESHOLD to VoiceCommandKeywords.BOOST
            }
            assertEquals(t, k.threshold, k.id)
            assertEquals(b, k.boost, k.id)
        }
    }

    @Test fun `assets as keywords`() {
        val k = VoiceCommandKeywords.asset("P-4417", "wood_pole")!!
        assertEquals("asset.p4417", k.id)
        assertEquals("pole P4417", k.phrase)
        assertEquals(KeywordRole.COMMAND, k.role)
        assertEquals(listOf("pole p four four one seven"), k.spoken)
        assertEquals(VoiceCommand.Asset("P4417"), VoiceCommandKeywords.command(k))
        assertEquals(VoiceCommand.Asset("4417"), VoiceCommandKeywords.command(VoiceCommandKeywords.asset("4417", "pole")!!))
        assertNull(VoiceCommandKeywords.asset("ABC", "pole"), "nothing to say")
        assertNull(VoiceCommandKeywords.asset("12345678", "pole"), "too long to say")
    }

    @Test fun `other keywords are not commands`() {
        assertNull(VoiceCommandKeywords.command(PilotKeywordSets.START))
        assertNull(VoiceCommandKeywords.command(Keyword("command.nope", KeywordRole.COMMAND, "no such command")))
        assertNull(VoiceCommandKeywords.command(Keyword("other.mark_fixed", KeywordRole.COMMAND, "mark fixed")))
    }
}
