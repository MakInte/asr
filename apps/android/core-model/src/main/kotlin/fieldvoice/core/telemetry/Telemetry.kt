package fieldvoice.core.telemetry

/**
 * Logging / telemetry hook (08 §10, 10 §4.9, T2.10): used everywhere instead of `android.util.Log`
 * (a source check in `./gradlew check` bans `Log` outside `security-impl`'s `LogcatTelemetry`).
 *
 * There is no free-text message on purpose. An event is a fixed snake_case [name] and attributes; the
 * implementation runs every string attribute and every throwable message through a [Redactor], and
 * renders other objects by their class name only (a `toString()` could hold a transcript). Callers
 * still must never pass transcripts, phrases heard, coordinates, user names or tokens (08 §10).
 */
interface Telemetry {
    /** Something worth keeping in a release build's log (logcat info level). */
    fun event(name: String, attrs: Map<String, Any?> = emptyMap())

    /** A failure. [t] is rendered with its messages redacted; null when there is no throwable. */
    fun error(name: String, t: Throwable?, attrs: Map<String, Any?> = emptyMap())

    /** Development detail: logcat debug level, which R8 strips from release builds (08 §10). */
    fun debug(name: String, attrs: Map<String, Any?> = emptyMap()) {}

    companion object {
        /** Drops everything (tests, and before the SDK is configured). */
        val NONE: Telemetry = object : Telemetry {
            override fun event(name: String, attrs: Map<String, Any?>) {}
            override fun error(name: String, t: Throwable?, attrs: Map<String, Any?>) {}
        }
    }
}

/** Free text from our own code (exception messages, status strings) on its way to a log (08 §10). */
fun interface Redactor {
    fun scrub(s: String): String
}

/**
 * Turns events into log lines: `name k=v k=v`. Pure, so the rules are unit tested on the JVM; the
 * Android implementation only hands the result to logcat.
 */
object TelemetryFormat {
    private val NAME = Regex("[a-z][a-z0-9_.]{0,63}")
    private val KEY = Regex("[a-z][a-z0-9_]{0,31}")
    const val MAX_VALUE = 160
    const val MAX_FRAMES = 12

    fun line(name: String, attrs: Map<String, Any?>, redactor: Redactor): String = buildString {
        append(if (NAME.matches(name)) name else "invalid_event")
        for ((k, v) in attrs) {
            append(' ').append(if (KEY.matches(k)) k else "invalid_key").append('=').append(value(v, redactor))
        }
    }

    /**
     * Only numbers, booleans, enums and (scrubbed, one-line, truncated) strings pass through. Any other
     * object is its class name; a fractional number with ≥ 4 decimals goes through the [Redactor]
     * (it could be a coordinate).
     */
    fun value(v: Any?, redactor: Redactor): String = when (v) {
        null -> "null"
        is Boolean, is Int, is Long, is Short, is Byte -> v.toString()
        is Float, is Double -> redactor.scrub(v.toString())
        is Enum<*> -> v.name
        is CharSequence -> text(v.toString(), redactor)
        else -> "<${v::class.simpleName ?: "object"}>"
    }

    /** A throwable and its causes: class, scrubbed message, the first [MAX_FRAMES] frames of each. */
    fun throwable(t: Throwable, redactor: Redactor): String = buildString {
        var cur: Throwable? = t
        val seen = HashSet<Throwable>()
        var first = true
        while (cur != null && seen.add(cur)) {
            if (!first) append("\nCaused by: ")
            first = false
            append(cur.javaClass.name)
            cur.message?.let { append(": ").append(text(it, redactor)) }
            val frames = cur.stackTrace
            frames.take(MAX_FRAMES).forEach { append("\n\tat ").append(it.toString()) }
            if (frames.size > MAX_FRAMES) append("\n\t... ").append(frames.size - MAX_FRAMES).append(" more")
            cur = cur.cause
        }
    }

    private fun text(s: String, redactor: Redactor): String {
        val one = redactor.scrub(s).replace(Regex("\\s+"), " ").trim()
        return if (one.length <= MAX_VALUE) one else one.take(MAX_VALUE) + "…"
    }
}
