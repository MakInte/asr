package fieldvoice.sync.api

import okio.BufferedSource

/** One Server-Sent Events message. [type] is `message` when the server named none; [id] is null when it sent none. */
data class SseEvent(val type: String, val data: String, val id: String?)

/**
 * Reads a `text/event-stream` body (WHATWG HTML §9.2.6): `field: value` lines, a blank line ends a message,
 * lines starting with `:` are comments (the server's heartbeat), `data` lines join with `\n`. [lastEventId]
 * keeps the last `id` seen, as the spec's "last event ID buffer" does, and [retryMs] the last `retry`.
 * Blocking: each [next] reads until a message ends or the body does.
 */
class SseReader(private val source: BufferedSource) {
    var lastEventId: String? = null
        private set
    var retryMs: Long? = null
        private set

    /** The next message, or null at the end of the body. A message cut off by the end of the body is dropped. */
    fun next(): SseEvent? {
        var type: String? = null
        val data = StringBuilder()
        var hasData = false
        var idThisMessage: String? = null
        while (true) {
            val line = source.readUtf8Line() ?: return null
            if (line.isEmpty()) {
                if (!hasData) {
                    type = null
                    continue
                }
                return SseEvent(type ?: "message", data.toString(), idThisMessage ?: lastEventId)
            }
            if (line.startsWith(":")) continue
            val colon = line.indexOf(':')
            val field = if (colon < 0) line else line.substring(0, colon)
            var value = if (colon < 0) "" else line.substring(colon + 1)
            if (value.startsWith(" ")) value = value.substring(1)
            when (field) {
                "event" -> type = value
                "data" -> {
                    if (hasData) data.append('\n')
                    data.append(value)
                    hasData = true
                }
                "id" -> if ('\u0000' !in value) {
                    lastEventId = value
                    idThisMessage = value
                }
                "retry" -> value.toLongOrNull()?.takeIf { it >= 0 && value.all(Char::isDigit) }?.let { retryMs = it }
            }
        }
    }
}
