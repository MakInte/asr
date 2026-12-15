package fieldvoice.capture.sdk.runtime

/**
 * F6 / 08 §2.5 E13: Android 14+ lets the worker swipe the ongoing notification away. The first swipe in
 * a shift re-posts a compact notification; a second one is respected (no more re-posts, no updates) and
 * the home screen shows a banner instead. One instance per shift.
 */
class NotificationDismissals {
    enum class Action { REPOST_COMPACT, HIDE }

    var count: Int = 0
        private set

    /** True once the worker dismissed it twice: the service stops updating the notification. */
    val hidden: Boolean get() = count >= 2

    fun onDismissed(): Action = if (++count == 1) Action.REPOST_COMPACT else Action.HIDE
}
