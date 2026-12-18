package fieldvoice.sync.support

import fieldvoice.core.telemetry.Redactor
import fieldvoice.sync.api.SupportQueueState
import fieldvoice.sync.api.SupportTicketRequest

/**
 * Builds what "Report a problem" sends (T6.21, support-ticket.schema.json): the worker's description, app
 * and Android versions, the newest log lines and upload-queue counts. Never audio, a transcript or a
 * location: the request type has no field for them, and every log line goes through the [Redactor] again
 * (it was redacted when it was logged; this guards lines from any other source). The worker's own
 * description is sent as typed, since they wrote it for support.
 */
object SupportBundle {
    const val MAX_DESCRIPTION = 4000
    const val MAX_LINES = 200
    const val MAX_LINE = 2000
    private val VERSION = Regex("[0-9A-Za-z][0-9A-Za-z.+_-]{0,31}")

    fun build(
        description: String,
        appVersion: String,
        sdkInt: Int,
        logLines: List<String>,
        queue: SupportQueueState,
        redactor: Redactor,
    ): SupportTicketRequest {
        val text = description.trim()
        require(text.isNotEmpty()) { "an empty description" }
        return SupportTicketRequest(
            description = text.take(MAX_DESCRIPTION),
            // The schema's pattern; a build name it doesn't fit (a space, a suffix) is cut to what does.
            appVersion = VERSION.find(appVersion)?.value ?: "unknown",
            osVersion = sdkInt.coerceIn(10, 999).toString(),
            logs = logLines.takeLast(MAX_LINES).map { redactor.scrub(it).take(MAX_LINE) },
            queue = queue,
        )
    }
}
