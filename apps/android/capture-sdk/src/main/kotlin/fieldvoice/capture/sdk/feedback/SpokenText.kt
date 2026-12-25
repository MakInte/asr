package fieldvoice.capture.sdk.feedback

/**
 * Text for the bundled voice (Rscribe T7.9). sherpa-onnx 2.x reads words through a lexicon only (no espeak-ng):
 * a word the lexicon lacks is skipped, silently. Numerals and acronyms are the usual misses in our lines
 * ("line P-1007", "your ETR"), so they are spelled out first:
 *
 * - a quantity (a number before a unit: "550 feet", "1.4 miles", "1,200 meters", "10 minutes") is read as a
 *   number ("five hundred fifty", "one point four");
 * - any other run of 1–2 digits is a number ("12" → "twelve"); a longer one is read digit by digit, as crews
 *   read IDs ("1007" → "one zero zero seven");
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
        val tokens = TOKEN.findAll(line).toList()
        for ((i, m) in tokens.withIndex()) {
            val tok = m.value
            val at = m.range.first
            if (tok.isBlank()) continue
            val spoken = when {
                tok.equals("rscribe", ignoreCase = true) -> "are scribe"
                tok[0].isDigit() && tokens.getOrNull(i + 1)?.value?.lowercase() in UNITS -> quantity(tok)
                tok[0].isDigit() && ('.' in tok || ',' in tok) -> quantity(tok)
                tok[0].isDigit() -> digits(tok)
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
     * [line] split into pieces for the bundled voice: each is synthesized while the one before plays, so the
     * first piece's synthesis is the wait before the line starts. A piece ends at `.`, `!`, `?` or `;`, or at a
     * comma once it has [CLAUSE_WORDS] words. Empty pieces are dropped.
     */
    fun sentences(line: String): List<List<Span>> {
        val all = forLexicon(line)
        val out = ArrayList<List<Span>>()
        var cur = ArrayList<Span>()
        for (s in all) {
            cur += s
            val words = cur.sumOf { c -> if (c.text.first().isLetterOrDigit()) c.text.count { it == ' ' } + 1 else 0 }
            if (s.text in ENDS || (s.text == "," && words >= CLAUSE_WORDS)) {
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

    /** "1,200" → "one thousand two hundred"; "1.4" → "one point four"; past 999 999 digit by digit. */
    private fun quantity(tok: String): String {
        val whole = tok.substringBefore('.').replace(",", "")
        val frac = tok.substringAfter('.', "")
        val n = whole.toLongOrNull()
        val head = if (n == null || n > 999_999) digits(whole) else cardinal(n.toInt())
        return if (frac.isEmpty()) head else head + " point " + frac.map { DIGITS[it - '0'] }.joinToString(" ")
    }

    private fun cardinal(n: Int): String = when {
        n >= 1000 -> listOfNotNull(cardinal(n / 1000) + " thousand", (n % 1000).takeIf { it > 0 }?.let(::cardinal)).joinToString(" ")
        n >= 100 -> listOfNotNull(SMALL[n / 100] + " hundred", (n % 100).takeIf { it > 0 }?.let(::number)).joinToString(" ")
        else -> number(n)
    }

    private fun number(n: Int): String = when {
        n < 20 -> SMALL[n]
        n % 10 == 0 -> TENS[n / 10]
        else -> TENS[n / 10] + " " + SMALL[n % 10]
    }

    /**
     * Words, numbers (with thousands commas or a decimal point) and single punctuation marks; letters and digits
     * never share a token.
     */
    private val TOKEN = Regex("""\p{L}+(?:['’]\p{L}+)?|\d{1,3}(?:,\d{3})+(?:\.\d+)?|\d+(?:\.\d+)?|[^\s\p{L}\d]""")
    /** Words after a number that make it a quantity. */
    private val UNITS = setOf(
        "foot", "feet", "ft", "mile", "miles", "mi", "meter", "meters", "metres", "m", "km", "kilometers", "yard", "yards",
        "second", "seconds", "minute", "minutes", "min", "hour", "hours", "percent", "volts", "kv", "amps", "degrees",
        "poles", "spans", "customers", "homes",
    )
    private val ENDS = setOf(".", "!", "?", ";")
    /** A long sentence is cut at its first comma after this many words (a shorter wait for the first sound). */
    private const val CLAUSE_WORDS = 6
    private val PAUSES = ENDS + setOf(",", ":")
    /** Capitalized words a lexicon knows as words. */
    private val WORDS_IN_CAPS = setOf("OK", "I", "A")
    private val DIGITS = listOf("zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine")
    private val SMALL = DIGITS + listOf("ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen", "nineteen")
    private val TENS = listOf("", "", "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety")
}
