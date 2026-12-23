package fieldvoice.core.voice

import fieldvoice.core.assets.AssetIds
import fieldvoice.core.model.session.VoiceCommandName
import java.util.Locale

/**
 * What a scouter can tell the phone to do by voice (Rscribe T8.5, X3, APP-GDE-3). [wire] is the `voice_command`
 * session event's `command`.
 *
 * * [MarkInProgress], [MarkFixed] and [Etr] act on the crew's job (its work order, else the open fault nearest the
 *   scouter). Said right after the wake phrase ("okay Rscribe, mark fixed"), they end the report that the wake
 *   phrase opened: it held only the command ([endsReport]).
 * * [Alert] tells the crews near by of a roadblock or flooding. Like the job commands it is heard only right after
 *   the wake phrase ([needsWake]): "the road was blocked earlier" in a report is not an alert. The report goes on.
 * * [TakePhoto] opens the camera and [Asset] names the register asset the report is about, anywhere in a report;
 *   the report goes on: what the scouter says next is its content.
 */
sealed interface VoiceCommand {
    val wire: String

    data object MarkInProgress : VoiceCommand { override val wire = "mark_in_progress" }
    data object MarkFixed : VoiceCommand { override val wire = "mark_fixed" }

    /** The estimated time of restoration, [minutes] from now. */
    data class Etr(val minutes: Int) : VoiceCommand {
        init { require(minutes in 1..VoiceGrammar.MAX_ETR_MINUTES) { "ETR $minutes min out of range" } }
        override val wire get() = "etr"
    }

    data object TakePhoto : VoiceCommand { override val wire = "take_photo" }

    /** A crew alert: [type] is the API's `CrewAlertType` (`roadblock`, `flooding`). */
    data class Alert(val type: String) : VoiceCommand {
        init { require(type in VoiceGrammar.ALERT_TYPES) { "unknown alert type $type" } }
        override val wire get() = if (type == VoiceGrammar.ROADBLOCK) "road_blocked" else type
    }

    /** A register asset, by its normalized id ([AssetIds.normalize]). */
    data class Asset(val id: String) : VoiceCommand {
        init { require(id.isNotEmpty() && id == AssetIds.normalize(id)) { "asset id '$id' is not normalized" } }
        override val wire get() = "asset"
    }

    /** The `voice_command` event's `command`. */
    val eventName: VoiceCommandName
        get() = when (this) {
            MarkInProgress -> VoiceCommandName.MARK_IN_PROGRESS
            MarkFixed -> VoiceCommandName.MARK_FIXED
            is Etr -> VoiceCommandName.ETR
            TakePhoto -> VoiceCommandName.TAKE_PHOTO
            is Alert -> if (type == VoiceGrammar.ROADBLOCK) VoiceCommandName.ROAD_BLOCKED else VoiceCommandName.FLOODING
            is Asset -> VoiceCommandName.ASSET
        }

    /** It acts on the job, so the report the wake phrase opened held only the command. */
    val endsReport: Boolean get() = this is MarkInProgress || this is MarkFixed || this is Etr

    /**
     * Heard only right after the wake phrase that opened the report: it acts beyond the phone (a work order, the
     * customers' ETR, the other crews), so report speech that only mentions it must not set it off.
     */
    val needsWake: Boolean get() = endsReport || this is Alert

    /** The event's `value`: the ETR's minutes, the asset's id, the alert's type; null for the rest. */
    val value: String?
        get() = when (this) {
            is Etr -> minutes.toString()
            is Asset -> id
            is Alert -> type
            else -> null
        }
}

/**
 * The spoken forms of [VoiceCommand]s, for the keyword spotter ([phrases], [etrPhrases], [assetPhrases]: words the
 * KWS model can spell, two words or more so ordinary talk rarely says one by accident), and [parse] for text (a
 * typed line or a transcript), which is looser: any duration, digits or words, an "okay Rscribe" in front.
 */
object VoiceGrammar {
    const val ROADBLOCK = "roadblock"
    const val FLOODING = "flooding"
    val ALERT_TYPES = setOf(ROADBLOCK, FLOODING)

    /** 24 h: an ETR further out is a supervisor's call, made on the dashboard. */
    const val MAX_ETR_MINUTES = 24 * 60

    /** The ETRs the keyword spotter hears (a fixed list: the KWS has no numbers). Text takes any duration. */
    val ETR_MINUTES = listOf(30, 60, 90, 120, 180, 240, 300, 360, 480, 720)

    /** "ETR" said as letters; "ETA" too, since people say it for the same thing. */
    val ETR_PREFIXES = listOf("e t r", "e t a")

    /** The fixed commands' spoken forms (KWS words, lower case). */
    val phrases: Map<VoiceCommand, List<String>> = linkedMapOf(
        VoiceCommand.MarkInProgress to listOf("mark in progress", "mark it in progress"),
        VoiceCommand.MarkFixed to listOf("mark fixed", "mark it fixed", "mark as fixed"),
        VoiceCommand.TakePhoto to listOf("take photo", "take a photo", "take a picture"),
        VoiceCommand.Alert(ROADBLOCK) to listOf("road blocked", "road is blocked"),
        VoiceCommand.Alert(FLOODING) to listOf("road flooded", "flooding here"),
    )

    /** How [minutes] is said: "two hours", "an hour and a half", "thirty minutes" (KWS words). */
    fun durationForms(minutes: Int): List<String> {
        require(minutes > 0) { "minutes must be > 0" }
        val h = minutes / 60
        val m = minutes % 60
        return when {
            minutes == 30 -> listOf("thirty minutes", "half an hour")
            minutes == 60 -> listOf("one hour", "an hour")
            minutes == 90 -> listOf("ninety minutes", "an hour and a half", "one and a half hours")
            m == 30 -> listOf("${number(h)} and a half hours")
            m == 0 -> listOf("${number(h)} hours")
            h == 0 -> listOf("${number(m)} minutes")
            else -> listOf("${number(h)} hours ${number(m)} minutes")
        }
    }

    /** Every way the spotter hears an ETR of [minutes]: each prefix before each duration form. */
    fun etrPhrases(minutes: Int): List<String> = ETR_PREFIXES.flatMap { p -> durationForms(minutes).map { "$p $it" } }

    /** Asset type words the scouter says before an id ("pole 4417"); anything else is said "asset". */
    val ASSET_WORDS = mapOf(
        "pole" to "pole", "transformer" to "transformer", "switch" to "switch", "meter" to "meter",
        "tower" to "tower", "structure" to "structure", "pad" to "pad", "recloser" to "recloser",
        "fuse" to "fuse", "regulator" to "regulator", "capacitor" to "capacitor", "streetlight" to "streetlight",
        "street_light" to "streetlight", "handhole" to "handhole", "vault" to "vault",
    )

    /** The word for a register asset type: "pole" for `pole` or `wood_pole`, "asset" when none fits. */
    fun assetWord(type: String?): String {
        val t = type?.lowercase(Locale.US).orEmpty()
        ASSET_WORDS[t]?.let { return it }
        return ASSET_WORDS.entries.firstOrNull { (k, _) -> t.endsWith("_$k") || t.startsWith("${k}_") }?.value ?: "asset"
    }

    /**
     * How a scouter says asset [id] of [type]: the type word, then the id digit by digit ("pole four four one seven"),
     * with "oh" for zero as well, and in pairs when it is four digits ("pole forty four seventeen"). Letters are
     * said one by one ("p one zero zero one"). Empty when the id has no digits or more than [MAX_ID_DIGITS] of them:
     * that is too long to say, and the keyword spotter would not hold it well.
     */
    fun assetPhrases(id: String, type: String?): List<String> {
        val n = AssetIds.normalize(id)
        val digits = n.count { it.isDigit() }
        if (digits == 0 || digits > MAX_ID_DIGITS || n.any { !it.isDigit() && !it.isLetter() }) return emptyList()
        val word = assetWord(type)
        fun spell(oh: Boolean) = n.map { c ->
            if (c.isDigit()) (if (oh && c == '0') "oh" else DIGIT_WORDS[c - '0']) else c.lowercaseChar().toString()
        }.joinToString(" ")
        val forms = linkedSetOf(spell(false))
        if ('0' in n) forms += spell(true)
        if (n.length == 4 && n.all { it.isDigit() }) forms += pairs(n)
        return forms.map { "$word $it" }
    }

    const val MAX_ID_DIGITS = 6

    /** "4417" → "forty four seventeen"; "1001" → "ten oh one"; "4400" → "forty four hundred". */
    private fun pairs(four: String): String {
        val a = four.substring(0, 2).toInt()
        val b = four.substring(2).toInt()
        val first = if (a < 10) "oh ${DIGIT_WORDS[a]}" else number(a)
        val second = when {
            b == 0 -> "hundred"
            b < 10 -> "oh ${DIGIT_WORDS[b]}"
            else -> number(b)
        }
        return "$first $second"
    }

    /** 0..99 in words: "seven", "seventeen", "forty four". */
    fun number(n: Int): String {
        require(n in 0..99) { "only 0..99 are said here" }
        return when {
            n < 10 -> DIGIT_WORDS[n]
            n < 20 -> TEENS[n - 10]
            n % 10 == 0 -> TENS[n / 10]
            else -> "${TENS[n / 10]} ${DIGIT_WORDS[n % 10]}"
        }
    }

    /** Every word the asset phrases and durations use, for the KWS model's word table. */
    val numberWords: List<String> get() = (DIGIT_WORDS + TEENS + TENS.drop(2) + listOf("oh", "hundred")).distinct()

    // ---- text --------------------------------------------------------------------------------------

    /**
     * The command in [text], or null. Looser than the spotter: "okay Rscribe" (any spelling) in front is skipped,
     * punctuation and case don't matter, an ETR may be any duration up to [MAX_ETR_MINUTES] in words or digits
     * ("ETR 2 hours", "estimated restoration forty five minutes"), and an asset is a type word then an id
     * ("pole 4417", "pole four four one seven", "transformer t x four oh four").
     */
    fun parse(text: String): VoiceCommand? {
        val w = words(text).replace(WAKE, "").trim()
        if (w.isEmpty()) return null
        etr(w)?.let { return it }
        phrases.entries.forEach { (cmd, said) ->
            if (said.any { w == it || w.startsWith("$it ") }) return cmd
        }
        if (Regex("^(mark|set)( it| this| job| the job)?( as)? (done|complete|completed|repaired|fixed)\\b").containsMatchIn(w)) {
            return VoiceCommand.MarkFixed
        }
        if (Regex("^(mark|set)( it| this| job| the job)?( as)? (in progress|started|working)\\b").containsMatchIn(w)) {
            return VoiceCommand.MarkInProgress
        }
        if (Regex("^(take|snap)( a)? (photo|picture|pic)\\b").containsMatchIn(w)) return VoiceCommand.TakePhoto
        if (Regex("^(the )?road( is)? (blocked|closed)\\b|^road ?block\\b").containsMatchIn(w)) return VoiceCommand.Alert(ROADBLOCK)
        if (Regex("^(the )?road( is)? flooded\\b|^flooding( here)?\\b").containsMatchIn(w)) return VoiceCommand.Alert(FLOODING)
        return asset(w)
    }

    /** An ETR in [w] (already [words]): a prefix, then a duration. */
    private fun etr(w: String): VoiceCommand.Etr? {
        val m = Regex("^(e t r|etr|e t a|eta|estimated (time of )?restoration|restore(d)?( in)?|restoration( in)?)( is| of| in| at)? (.+)$")
            .find(w) ?: return null
        val minutes = duration(m.groupValues.last()) ?: return null
        return if (minutes in 1..MAX_ETR_MINUTES) VoiceCommand.Etr(minutes) else null
    }

    /**
     * Minutes in a spoken or written duration: "two hours", "2 hours", "2h", "an hour and a half", "two and a half
     * hours", "1.5 hours", "ninety minutes", "half an hour", "one hour thirty minutes". Null when it isn't one.
     */
    fun duration(text: String): Int? {
        var w = words(text).replace(Regex("\\b(about|around|roughly|maybe)\\b"), " ").replace(Regex(" +"), " ").trim()
        if (w.isEmpty()) return null
        w = w.replace(Regex("(\\d)(h|hr|hrs)\\b"), "$1 hours").replace(Regex("(\\d)(m|min|mins)\\b"), "$1 minutes")
        if (Regex("^(a )?half (an )?hour$").matches(w)) return 30
        if (Regex("^(an|a|one) hour and a half$").matches(w)) return 90
        val tokens = w.split(' ')
        var total = 0.0
        var amount: Double? = null
        var i = 0
        var any = false
        while (i < tokens.size) {
            val t = tokens[i]
            when {
                t == "and" && tokens.getOrNull(i + 1) == "a" && tokens.getOrNull(i + 2) == "half" -> {
                    amount = (amount ?: return null) + 0.5
                    i += 3
                    continue
                }
                t == "and" -> Unit
                t in HOUR_WORDS -> { total += (amount ?: return null) * 60; amount = null; any = true }
                t in MINUTE_WORDS -> { total += (amount ?: return null); amount = null; any = true }
                else -> {
                    val (n, used) = numberAt(tokens, i) ?: return null
                    amount = n
                    i += used
                    continue
                }
            }
            i++
        }
        if (amount != null || !any) return null
        return total.toInt().takeIf { it > 0 && it.toDouble() == total }
    }

    /** A number at [tokens][i]: digits ("90", "1.5"), "a"/"an", or words up to 99 ("forty five"). (value, tokens used). */
    private fun numberAt(tokens: List<String>, i: Int): Pair<Double, Int>? {
        val t = tokens[i]
        t.toDoubleOrNull()?.let { return it to 1 }
        if (t == "a" || t == "an") return 1.0 to 1
        TENS.indexOf(t).takeIf { it >= 2 }?.let { tens ->
            val unit = tokens.getOrNull(i + 1)?.let { DIGIT_WORDS.indexOf(it) }?.takeIf { it > 0 }
            return if (unit != null) (tens * 10 + unit).toDouble() to 2 else (tens * 10).toDouble() to 1
        }
        TEENS.indexOf(t).takeIf { it >= 0 }?.let { return (10 + it).toDouble() to 1 }
        DIGIT_WORDS.indexOf(t).takeIf { it >= 0 }?.let { return it.toDouble() to 1 }
        return null
    }

    /** An asset in [w]: a type word, then an id ("pole 4417", "pole four four one seven"). */
    private fun asset(w: String): VoiceCommand.Asset? {
        val m = Regex("^(?:asset|${ASSET_WORDS.values.toSet().joinToString("|")})(?: number| id| no)? (.+)$").find(w) ?: return null
        val rest = m.groupValues[1]
        val ids = AssetIds.candidates(rest).filter { c -> c.any { it.isDigit() } }
        // The longest reading is the whole id ("p one zero zero one" → P1001 over 1001).
        val id = ids.maxWithOrNull(compareBy({ it.length }, { it })) ?: return null
        return VoiceCommand.Asset(id)
    }

    /** Lower case, letters, digits and dots only, single spaces; "okay" spellings unified. */
    private fun words(s: String): String =
        s.lowercase(Locale.US).replace("'", "").replace(Regex("[^a-z0-9.]+"), " ").replace(Regex("\\.(?!\\d)"), " ")
            .replace(Regex(" +"), " ").trim()

    private val HOUR_WORDS = setOf("hour", "hours", "hr", "hrs", "h")
    private val MINUTE_WORDS = setOf("minute", "minutes", "min", "mins", "m")

    private val WAKE = Regex("^(ok|okay)( are| our| r| ar)? ?(scribe|rscribe|describe|field voice)\\b ?")

    private val DIGIT_WORDS = listOf("zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine")
    private val TEENS = listOf(
        "ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen", "nineteen",
    )
    private val TENS = listOf("", "ten", "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety")
}
