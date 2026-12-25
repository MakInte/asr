package fieldvoice.core.assets

/**
 * Asset ids as people type or say them (Rscribe T8.1), compared the way the server's verifier compares them
 * (services/api pipeline/numbers.py `normalize_id` and `id_candidates`), so a pick the phone accepts is one
 * the verifier finds in the register.
 *
 * * [normalize]: letters and digits only, upper case: "p-1001" and "P1001" are the same id.
 * * [candidates]: every id the text could contain. "pole four four one seven" gives 4417; "p one zero zero
 *   one" gives P1001 and 1001 ("oh" is 0); written ids ("P-1001") count as they are.
 */
object AssetIds {
    fun normalize(s: String): String = buildString { s.forEach { if (it.isLetterOrDigit() && it.code < 128) append(it.uppercaseChar()) } }

    fun candidates(text: String): Set<String> {
        val out = WRITTEN_ID.findAll(text).map { normalize(it.value) }.toMutableSet()
        val tokens = TOKEN.findAll(text).map { it.value }.toList()
        var i = 0
        while (i < tokens.size) {
            // Up to three spelled letters before the digits: "p one zero", "t x four oh four".
            var j = i
            while (j < tokens.size && j - i < 3 && tokens[j].length == 1 && tokens[j][0].isLetter() &&
                tokens[j].lowercase() !in setOf("a", "o")
            ) j++
            var prefix = ""
            if (j > i && j < tokens.size && isDigitToken(tokens[j])) {
                prefix = tokens.subList(i, j).joinToString("").uppercase()
                i = j
            }
            val run = StringBuilder()
            while (i < tokens.size && isDigitToken(tokens[i])) {
                run.append(DIGITS[tokens[i].lowercase()] ?: tokens[i])
                i++
            }
            if (run.length >= 2) {
                out += run.toString()
                out += prefix + run
            } else if (run.isEmpty()) {
                i++
            }
        }
        return out.filter { it.isNotEmpty() }.toSet()
    }

    /**
     * Whether what was typed or said names [externalId]: the normalized id is one of the [candidates], or the
     * typed text is a prefix of it while the worker is still typing ("44" keeps 4417 in the list).
     */
    fun matches(externalId: String, text: String): Boolean {
        val id = normalize(externalId)
        if (id.isEmpty()) return false
        val typed = normalize(text)
        if (typed.isEmpty()) return true
        val cands = candidates(text)
        return id in cands || id.startsWith(typed) || cands.any { it.length >= 2 && id.startsWith(it) } ||
            digits(id).let { d -> d.isNotEmpty() && cands.any { it == d || (it.length >= 2 && d.startsWith(it)) } }
    }

    private fun digits(id: String) = id.filter { it.isDigit() }

    private fun isDigitToken(t: String) = t.lowercase() in DIGITS || (t.all { it.isDigit() } && t.length <= 6)

    private val DIGITS = mapOf(
        "zero" to "0", "oh" to "0", "o" to "0", "one" to "1", "two" to "2", "three" to "3", "four" to "4",
        "five" to "5", "six" to "6", "seven" to "7", "eight" to "8", "nine" to "9",
    )
    private val TOKEN = Regex("""\d+(?:,\d{3})*(?:\.\d+)?|[A-Za-z]+|[^\s]""")
    private val WRITTEN_ID = Regex("""\b[A-Za-z]{0,4}[-/]?\d[\dA-Za-z-]{1,24}\b""")
}
