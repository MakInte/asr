package fieldvoice.core.voice

import fieldvoice.core.voice.VoiceCommand.Alert
import fieldvoice.core.voice.VoiceCommand.Asset
import fieldvoice.core.voice.VoiceCommand.Etr
import fieldvoice.core.voice.VoiceCommand.MarkFixed
import fieldvoice.core.voice.VoiceCommand.MarkInProgress
import fieldvoice.core.voice.VoiceCommand.TakePhoto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VoiceGrammarTest {
    @Test
    fun `the plan's examples parse`() {
        assertEquals(MarkInProgress, VoiceGrammar.parse("mark in progress"))
        assertEquals(MarkFixed, VoiceGrammar.parse("mark fixed"))
        assertEquals(Etr(120), VoiceGrammar.parse("ETR two hours"))
        assertEquals(TakePhoto, VoiceGrammar.parse("take photo"))
        assertEquals(Asset("4417"), VoiceGrammar.parse("pole 4417"))
        assertEquals(Alert(VoiceGrammar.ROADBLOCK), VoiceGrammar.parse("road blocked"))
        assertEquals(Alert(VoiceGrammar.FLOODING), VoiceGrammar.parse("flooding"))
    }

    @Test
    fun `a bare word is not a command`() {
        // "fixed" alone is said in reports all the time ("the fuse was fixed"); the phone needs "mark fixed".
        listOf("fixed", "photo", "pole", "two hours", "progress", "", "   ").forEach { assertNull(VoiceGrammar.parse(it), it) }
    }

    @Test
    fun `the wake phrase in front, case and punctuation don't matter`() {
        assertEquals(MarkFixed, VoiceGrammar.parse("Okay Rscribe, mark fixed."))
        assertEquals(MarkFixed, VoiceGrammar.parse("OK are scribe mark it fixed"))
        assertEquals(TakePhoto, VoiceGrammar.parse("okay rscribe — Take a photo!"))
        assertEquals(Etr(90), VoiceGrammar.parse("E.T.R. ninety minutes"))
    }

    @Test
    fun `looser forms of the job commands`() {
        assertEquals(MarkFixed, VoiceGrammar.parse("mark as fixed"))
        assertEquals(MarkFixed, VoiceGrammar.parse("mark job complete"))
        assertEquals(MarkFixed, VoiceGrammar.parse("set it done"))
        assertEquals(MarkInProgress, VoiceGrammar.parse("mark it in progress"))
        assertEquals(MarkInProgress, VoiceGrammar.parse("mark started"))
        assertEquals(TakePhoto, VoiceGrammar.parse("take a picture of the crossarm"))
        assertEquals(TakePhoto, VoiceGrammar.parse("snap a pic"))
        assertEquals(Alert(VoiceGrammar.ROADBLOCK), VoiceGrammar.parse("road is closed at elm"))
        assertEquals(Alert(VoiceGrammar.FLOODING), VoiceGrammar.parse("the road is flooded"))
    }

    @Test
    fun `ETR durations in words or digits`() {
        mapOf(
            "ETR two hours" to 120, "etr 2 hours" to 120, "ETR 2h" to 120, "ETA an hour" to 60,
            "ETR half an hour" to 30, "ETR an hour and a half" to 90, "ETR two and a half hours" to 150,
            "ETR 1.5 hours" to 90, "ETR forty five minutes" to 45, "ETR 45 min" to 45,
            "ETR one hour thirty minutes" to 90, "estimated restoration four hours" to 240,
            "estimated time of restoration is about three hours" to 180, "restore in twelve hours" to 720,
            "ETR in 20 minutes" to 20, "ETR twenty four hours" to 1440,
        ).forEach { (said, min) -> assertEquals(Etr(min), VoiceGrammar.parse(said), said) }
    }

    @Test
    fun `an ETR that isn't one`() {
        listOf("ETR", "ETR soon", "ETR two", "ETR twenty five hours", "ETR hours", "ETR zero minutes", "ETR 0.1 minutes")
            .forEach { assertNull(VoiceGrammar.parse(it), it) }
        assertFailsWith<IllegalArgumentException> { Etr(0) }
        assertFailsWith<IllegalArgumentException> { Etr(VoiceGrammar.MAX_ETR_MINUTES + 1) }
    }

    @Test
    fun `assets by type word, spelled or written`() {
        assertEquals(Asset("4417"), VoiceGrammar.parse("pole four four one seven"))
        assertEquals(Asset("P1001"), VoiceGrammar.parse("pole p one zero zero one"))
        assertEquals(Asset("P1001"), VoiceGrammar.parse("pole P-1001"))
        assertEquals(Asset("TX404"), VoiceGrammar.parse("transformer t x four oh four"))
        assertEquals(Asset("4417"), VoiceGrammar.parse("pole number 4417"))
        assertEquals(Asset("77"), VoiceGrammar.parse("asset seven seven"))
        assertNull(VoiceGrammar.parse("pole leaning"))
        assertNull(VoiceGrammar.parse("pole 7"), "one digit is not an id")
    }

    @Test
    fun `duration forms the spotter hears`() {
        assertEquals(listOf("thirty minutes", "half an hour"), VoiceGrammar.durationForms(30))
        assertEquals(listOf("one hour", "an hour"), VoiceGrammar.durationForms(60))
        assertEquals(listOf("ninety minutes", "an hour and a half", "one and a half hours"), VoiceGrammar.durationForms(90))
        assertEquals(listOf("two hours"), VoiceGrammar.durationForms(120))
        assertEquals(listOf("twelve hours"), VoiceGrammar.durationForms(720))
        assertEquals(listOf("two and a half hours"), VoiceGrammar.durationForms(150))
        assertEquals(listOf("forty five minutes"), VoiceGrammar.durationForms(45))
        assertEquals(listOf("e t r two hours", "e t a two hours"), VoiceGrammar.etrPhrases(120))
    }

    @Test
    fun `every form the spotter hears parses back to its own command`() {
        VoiceGrammar.ETR_MINUTES.forEach { min ->
            VoiceGrammar.etrPhrases(min).forEach { assertEquals(Etr(min), VoiceGrammar.parse(it), it) }
        }
        VoiceGrammar.phrases.forEach { (cmd, said) -> said.forEach { assertEquals(cmd, VoiceGrammar.parse(it), it) } }
        listOf("4417" to "pole", "P1001" to "pole", "1001" to "wood_pole", "TX404" to "transformer", "20" to null).forEach { (id, type) ->
            VoiceGrammar.assetPhrases(id, type).filterNot { pairs(it) }.forEach { assertEquals(Asset(id), VoiceGrammar.parse(it), it) }
        }
    }

    /** "forty four seventeen": the text parser reads digits, not pairs; only the spotter hears these. */
    private fun pairs(s: String) = Regex("\\b(ten|eleven|twelve|teen|ty|hundred)\\b|teen\\b|ty\\b").containsMatchIn(s)

    @Test
    fun `asset phrases`() {
        assertEquals(
            listOf("pole four four one seven", "pole forty four seventeen"),
            VoiceGrammar.assetPhrases("4417", "pole"),
        )
        assertEquals(
            listOf("pole one zero zero one", "pole one oh oh one", "pole ten oh one"),
            VoiceGrammar.assetPhrases("1001", "wood_pole"),
        )
        assertEquals(listOf("pole four four zero zero", "pole four four oh oh", "pole forty four hundred"),
            VoiceGrammar.assetPhrases("4400", "pole"))
        assertEquals(listOf("transformer t x four zero four", "transformer t x four oh four"), VoiceGrammar.assetPhrases("tx-404", "transformer"))
        assertEquals(listOf("asset seven seven"), VoiceGrammar.assetPhrases("77", "thing"))
        assertTrue(VoiceGrammar.assetPhrases("ABC", "pole").isEmpty(), "no digits")
        assertTrue(VoiceGrammar.assetPhrases("1234567", "pole").isEmpty(), "too long to say")
    }

    @Test
    fun `asset words`() {
        assertEquals("pole", VoiceGrammar.assetWord("pole"))
        assertEquals("pole", VoiceGrammar.assetWord("wood_pole"))
        assertEquals("transformer", VoiceGrammar.assetWord("pad_transformer"))
        assertEquals("streetlight", VoiceGrammar.assetWord("street_light"))
        assertEquals("asset", VoiceGrammar.assetWord(null))
        assertEquals("asset", VoiceGrammar.assetWord("conductor"))
    }

    @Test
    fun `numbers to ninety nine`() {
        assertEquals("seven", VoiceGrammar.number(7))
        assertEquals("seventeen", VoiceGrammar.number(17))
        assertEquals("forty", VoiceGrammar.number(40))
        assertEquals("forty four", VoiceGrammar.number(44))
        assertFailsWith<IllegalArgumentException> { VoiceGrammar.number(100) }
    }

    @Test
    fun `wire names and values`() {
        assertEquals("mark_in_progress" to null, MarkInProgress.wire to MarkInProgress.value)
        assertEquals("mark_fixed", MarkFixed.wire)
        assertEquals("etr" to "120", Etr(120).wire to Etr(120).value)
        assertEquals("take_photo", TakePhoto.wire)
        assertEquals("road_blocked" to "roadblock", Alert(VoiceGrammar.ROADBLOCK).let { it.wire to it.value })
        assertEquals("flooding", Alert(VoiceGrammar.FLOODING).wire)
        assertEquals("asset" to "4417", Asset("4417").let { it.wire to it.value })
        assertTrue(MarkFixed.endsReport && MarkInProgress.endsReport && Etr(30).endsReport)
        assertTrue(!TakePhoto.endsReport && !Asset("1").endsReport && !Alert("flooding").endsReport)
        assertTrue(MarkFixed.needsWake && Etr(30).needsWake && Alert("roadblock").needsWake)
        assertTrue(!TakePhoto.needsWake && !Asset("1").needsWake)
        // The event's enum spells each wire name the same way.
        listOf(MarkInProgress, MarkFixed, Etr(5), TakePhoto, Alert("roadblock"), Alert("flooding"), Asset("12")).forEach { c ->
            assertEquals(c.wire, fieldvoice.core.model.session.FieldVoiceJson.encodeToString(
                fieldvoice.core.model.session.VoiceCommandName.serializer(), c.eventName).trim('"'), c.wire)
        }
        assertFailsWith<IllegalArgumentException> { Asset("p-1") }
        assertFailsWith<IllegalArgumentException> { Alert("fire") }
    }
}
