package fieldvoice.core.security

/**
 * UI exposure hook (08 §10, 10 §4.7, SEC-12): whether content screens set `FLAG_SECURE` and opt out
 * of the Recents screenshot. On by default; an org may turn it off for training videos (10 §4.7).
 */
fun interface ScreenPolicy {
    fun secureWindow(): Boolean

    companion object {
        val SECURE = ScreenPolicy { true }
    }
}

/** Org option `lockscreen_detail` (10 §9 managed config): what a content notification shows on the lock screen. */
enum class LockScreenDetail { NONE, TYPE_ONLY }

/**
 * Lock-screen text (10 §2.6, SEC-13, 08 §6.6). Every notification that can carry content
 * is `VISIBILITY_PRIVATE` with a public version built from these strings only: the report type at
 * most, never a transcript, place, name or time. Status notifications without content use [GENERIC].
 */
object LockScreenText {
    const val GENERIC = "FieldVoice"
    const val REVIEW_GENERIC = "Report needs review"

    /** The public title of a review notification (M4): "Hazard report needs review", or generic. */
    fun reviewTitle(reportTypeLabel: String?, detail: LockScreenDetail): String {
        val label = reportTypeLabel?.trim()?.takeIf { TYPE_LABEL.matches(it) }
        return if (detail == LockScreenDetail.TYPE_ONLY && label != null) "$label report needs review" else REVIEW_GENERIC
    }

    /** A report type label is a short configured name ("Hazard", "Outage"), not free text. */
    private val TYPE_LABEL = Regex("[A-Za-z][A-Za-z /&-]{0,31}")
}
