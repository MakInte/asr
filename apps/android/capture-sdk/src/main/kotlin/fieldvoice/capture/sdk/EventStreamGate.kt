package fieldvoice.capture.sdk

import android.app.Activity
import android.app.Application
import android.os.Bundle

/**
 * When the device event stream (plan 0.4) stays open: while an activity of the app is started or a shift
 * runs. Outside both nothing on the phone shows server changes, and the next open or shift fetches
 * everything (the stream's first `ready`). A closed stream costs no battery; the result fetch after each
 * upload still runs from WorkManager.
 */
internal class EventStreamGate(private val open: () -> Unit, private val close: () -> Unit) {
    private var foreground = false
    private var shift = false
    private var isOpen = false

    @Synchronized fun foreground(on: Boolean) = set { foreground = on }

    @Synchronized fun shift(on: Boolean) = set { shift = on }

    private inline fun set(change: () -> Unit) {
        change()
        val want = foreground || shift
        if (want == isOpen) return
        isOpen = want
        if (want) open() else close()
    }
}

/** Counts started activities: [onChange] gets true when the first starts and false when the last stops. */
internal class ForegroundTracker(private val onChange: (Boolean) -> Unit) : Application.ActivityLifecycleCallbacks {
    private var started = 0

    override fun onActivityStarted(activity: Activity) {
        if (started++ == 0) onChange(true)
    }

    override fun onActivityStopped(activity: Activity) {
        // A configuration change stops and starts the activity again: keep the stream through it.
        if (activity.isChangingConfigurations) {
            started--
            return
        }
        if (--started == 0) onChange(false)
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}
