package fieldvoice.capture.sdk.feedback

/**
 * Text for the bundled voice (Rscribe T7.9). sherpa-onnx 2.x reads words through a lexicon only (no espeak-ng):
 * a word the lexicon lacks is skipped, silently. Numerals and acronyms are the usual misses in our lines
 * ("line P-1007", "your ETR"), so they are spelled out first:
 *
 * - a run of 1–2 digits is a number ("12" → "twelve"); a longer run is read digit by digit, as crews read IDs
 *   ("1007" → "one zero zero seven");
 * - an all-capitals word of 2–4 letters is spelled ("ETR" → "E T R"), unless it is in [WORDS_IN_CAPS];
 * - the product name is spelled the way it is said ("Rscribe" → "are scribe");
 * - letters and digits glued together, or joined by `-`, `/` or `#`, are split ("P-1007" → "P one zero zero seven");
 *   marks other than `, . ! ? ; :` are dropped (they'd be skipped anyway).
 *
 * Only the bundled voice gets this: a system voice reads "1007" as "one thousand seven", which is fine. Each
 * [Span] keeps where its words came from in the original line, so word-start progress (the review's echo
 * guard) is reported against the text the coordinator knows.
 */
object SpokenText {
    /** A piece of the spoken text and the offset in the original line where it starts. */
    data class Span(val text: String, val sourceOffset: Int)

    /** [line] as the bundled voice should read it, one span per original token. */
    fun forLexicon(line: String): List<Span> {
        val out = ArrayList<Span>()
        for (m in TOKEN.findAll(line)) {
            val tok = m.value
            val at = m.range.first
            if (tok.isBlank()) continue
            val spoken = when {
                tok.equals("rscribe", ignoreCase = true) -> "are scribe"
                tok.all { it.isDigit() } -> digits(tok)
                tok[0].isLetter() -> letters(tok.replace('’', '\''))
                tok in PAUSES -> tok // kept: the voice pauses on them, and sentences end on some
                else -> continue // other marks ("-", "/", "#"): the lexicon has no word for them
            }
            out += Span(spoken, at)
        }
        return out
    }

    /** The spans joined into one line: punctuation hugs the word before it. */
    fun join(spans: List<Span>): String = buildString {
        for (s in spans) {
            val punct = s.text.length == 1 && !s.text[0].isLetterOrDigit()
            if (isNotEmpty() && !punct) append(' ')
            append(s.text)
        }
    }

    /**
     * [line] split into sentences for the bundled voice: each is synthesized while the one before plays.
     * A sentence ends at `.`, `!`, `?` or `;`. Empty sentences are dropped.
     */
    fun sentences(line: String): List<List<Span>> {
        val all = forLexicon(line)
        val out = ArrayList<List<Span>>()
        var cur = ArrayList<Span>()
        for (s in all) {
            cur += s
            if (s.text in ENDS) {
                if (cur.any { it.text.first().isLetterOrDigit() }) out += cur
                cur = ArrayList()
            }
        }
        if (cur.any { it.text.first().isLetterOrDigit() }) out += cur
        return out
    }

    private fun letters(tok: String): String = when {
        tok.length in 2..4 && tok.all { it.isUpperCase() } && tok !in WORDS_IN_CAPS -> tok.toCharArray().joinToString(" ")
        else -> tok
    }

    private fun digits(tok: String): String = when {
        tok.length <= 2 -> number(tok.toInt())
        else -> tok.map { DIGITS[it - '0'] }.joinToString(" ")
    }

    private fun number(n: Int): String = when {
        n < 20 -> SMALL[n]
        n % 10 == 0 -> TENS[n / 10]
        else -> TENS[n / 10] + " " + SMALL[n % 10]
    }

    /** Words, digit runs and single punctuation marks; letters and digits never share a token. */
    private val TOKEN = Regex("""\p{L}+(?:['’]\p{L}+)?|\d+|[^\s\p{L}\d]""")
    private val ENDS = setOf(".", "!", "?", ";")
    private val PAUSES = ENDS + setOf(",", ":")
    /** Capitalized words a lexicon knows as words. */
    private val WORDS_IN_CAPS = setOf("OK", "I", "A")
    private val DIGITS = listOf("zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine")
    private val SMALL = DIGITS + listOf("ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen", "nineteen")
    private val TENS = listOf("", "", "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety")
}
