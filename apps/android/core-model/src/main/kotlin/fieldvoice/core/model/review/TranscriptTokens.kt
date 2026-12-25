package fieldvoice.core.model.review

/**
 * A segment's words as the worker sees them and as the server counts them (`fix_words`): its text split
 * on whitespace. The segment's timed [Word]s may cover only some of them (the server sends low-confidence
 * and anchor words), so each timed word is matched, in order, to the token it spells; the rest get a time
 * interpolated between their timed neighbours (or the segment's ends), so any word can be played from.
 */
data class Token(
    val index: Int,
    val text: String,
    /** Start on the Session timeline: the word's own when [timed], else interpolated. */
    val startMs: Long,
    val endMs: Long,
    /** The ASR confidence, when a timed word carries one. */
    val conf: Double?,
    val timed: Boolean,
)

object TranscriptTokens {
    /** Below this a word is marked uncertain on screen (04 §2.3 item 4). */
    const val LOW_CONFIDENCE = 0.6

    private val WS = Regex("\\s+")

    fun split(text: String): List<String> = text.split(WS).filter { it.isNotEmpty() }

    fun of(seg: Segment): List<Token> {
        val texts = split(seg.text)
        if (texts.isEmpty()) return emptyList()
        val words = seg.words.orEmpty()
        // Match each timed word to the next token spelling it (greedy, in order; an unmatched word is skipped).
        val match = arrayOfNulls<Word>(texts.size)
        var from = 0
        for (w in words) {
            val key = norm(w.w)
            val at = (from until texts.size).firstOrNull { norm(texts[it]) == key } ?: continue
            match[at] = w
            from = at + 1
        }
        val starts = LongArray(texts.size)
        val known = BooleanArray(texts.size) { match[it] != null }
        for (i in texts.indices) match[i]?.let { starts[i] = it.tMs }
        // Interpolate the rest between the timed neighbours, by character count (a word's share of the speech).
        var i = 0
        while (i < texts.size) {
            if (known[i]) { i++; continue }
            val gapStart = i
            while (i < texts.size && !known[i]) i++
            val left = if (gapStart == 0) seg.startMs else match[gapStart - 1]!!.let { it.endMs ?: it.tMs }
            val right = if (i == texts.size) seg.endMs else starts[i]
            val span = (right - left).coerceAtLeast(0)
            val weights = (gapStart until i).map { texts[it].length + 1 }
            val total = weights.sum().coerceAtLeast(1)
            var acc = 0
            for ((k, idx) in (gapStart until i).withIndex()) {
                starts[idx] = left + span * acc / total
                acc += weights[k]
            }
        }
        return texts.indices.map { k ->
            val w = match[k]
            val end = w?.endMs ?: if (k + 1 < texts.size) starts[k + 1] else seg.endMs
            Token(k, texts[k], starts[k], maxOf(end, starts[k]), w?.conf, w != null)
        }
    }

    private fun norm(s: String) = s.lowercase().trim { !it.isLetterOrDigit() }
}
