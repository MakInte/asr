package fieldvoice.capture.sdk.feedback

import fieldvoice.wakeword.api.PilotKeywordSets
import org.junit.Test
import java.io.File
import kotlin.test.assertTrue

/** The spoken lines in `strings.xml` against the reducer's Speak keys and the pilot keywords. */
class SpeechLinesTest {
    private val strings = File("src/main/res/values/strings.xml").readText()
    private val lines: Map<String, String> = Regex("""<string name="fv_say_([a-z_]+)">([^<]*)</string>""")
        .findAll(strings).associate { it.groupValues[1] to it.groupValues[2] }

    @Test
    fun `every Speak key in the reducer has a line`() {
        val reducer = File("src/main/kotlin/fieldvoice/capture/sdk/state/CaptureReducer.kt").readText()
        val keys = Regex("""Speak\(\s*(?:if \([^)]*\) )?"([a-z_]+)"(?: else "([a-z_]+)")?""").findAll(reducer)
            .flatMap { m -> m.groupValues.drop(1).filter { it.isNotEmpty() } }.toSet() + speakKeys(reducer)
        assertTrue(keys.size >= 25, "found only $keys")
        val missing = keys - lines.keys
        assertTrue(missing.isEmpty(), "no fv_say_ line for $missing")
    }

    /** The keys `speakKey(reason)` returns (a blocked record or wake says why). */
    private fun speakKeys(reducer: String): Set<String> {
        val body = reducer.substringAfter("private fun speakKey(").substringBefore("\n    }")
        return Regex("""-> "([a-z_]+)"""").findAll(body).map { it.groupValues[1] }.toSet()
            .also { assertTrue(it.size >= 8, "speakKey keys: $it") }
    }

    @Test
    fun `no spoken line contains a keyword (the mic hears the speaker)`() {
        val phrases = PilotKeywordSets.ALL.flatMap { s -> s.keywords.map { it.phrase.lowercase() } }.toSet()
        assertTrue(phrases.isNotEmpty())
        for ((key, text) in lines) {
            val said = text.lowercase().replace(Regex("[^a-z' ]"), " ").replace(Regex(" +"), " ")
            phrases.firstOrNull { said.contains(it) }?.let { throw AssertionError("fv_say_$key says the keyword \"$it\": $text") }
        }
    }
}
