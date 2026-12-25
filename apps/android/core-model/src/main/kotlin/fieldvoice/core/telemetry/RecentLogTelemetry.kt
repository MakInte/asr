package fieldvoice.core.telemetry

/**
 * Keeps the newest [capacity] log lines in memory for "Report a problem" (T6.21), and passes every event
 * on to [inner]. A line is what [TelemetryFormat] makes of the event, so it is already redacted; a
 * throwable adds only its class names, never its message. Nothing is written to disk.
 */
class RecentLogTelemetry(
    private val inner: Telemetry,
    private val redactor: Redactor = DefaultRedactor,
    private val capacity: Int = CAPACITY,
) : Telemetry {
    private val lines = ArrayDeque<String>()

    override fun event(name: String, attrs: Map<String, Any?>) {
        inner.event(name, attrs)
        keep(TelemetryFormat.line(name, attrs, redactor))
    }

    override fun error(name: String, t: Throwable?, attrs: Map<String, Any?>) {
        inner.error(name, t, attrs)
        val line = TelemetryFormat.line(name, attrs, redactor)
        keep(if (t == null) line else "$line error=${causes(t)}")
    }

    override fun debug(name: String, attrs: Map<String, Any?>) = inner.debug(name, attrs)

    /** The kept lines, oldest first. */
    fun recent(): List<String> = synchronized(lines) { lines.toList() }

    private fun keep(line: String) = synchronized(lines) {
        lines.addLast(line)
        while (lines.size > capacity) lines.removeFirst()
    }

    private fun causes(t: Throwable): String {
        val seen = HashSet<Throwable>()
        return generateSequence(t) { it.cause }.takeWhile { seen.add(it) }.joinToString("<") { it.javaClass.simpleName }
    }

    companion object {
        const val CAPACITY = 200
    }
}
