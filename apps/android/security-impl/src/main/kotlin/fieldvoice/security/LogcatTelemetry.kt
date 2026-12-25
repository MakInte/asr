package fieldvoice.security

import android.util.Log
import fieldvoice.core.telemetry.DefaultRedactor
import fieldvoice.core.telemetry.Redactor
import fieldvoice.core.telemetry.Telemetry
import fieldvoice.core.telemetry.TelemetryFormat

/**
 * The [Telemetry] implementation (08 §10, 10 §4.9, T2.10): the **only** file allowed to use
 * `android.util.Log` (`checkNoAndroidLog` in `./gradlew check`). Lines are formatted and redacted by
 * [TelemetryFormat]; throwables are rendered as text with scrubbed messages instead of being handed to
 * `Log`, which would print their raw messages. Release builds strip `Log.v`/`Log.d` with R8
 * (`app-fieldcrew/proguard-rules.pro`, and this module's consumer rules).
 */
class LogcatTelemetry(
    private val tag: String = TAG,
    private val redactor: Redactor = DefaultRedactor,
) : Telemetry {
    override fun event(name: String, attrs: Map<String, Any?>) {
        Log.i(tag, TelemetryFormat.line(name, attrs, redactor))
    }

    override fun error(name: String, t: Throwable?, attrs: Map<String, Any?>) {
        val line = TelemetryFormat.line(name, attrs, redactor)
        Log.w(tag, if (t == null) line else line + "\n" + TelemetryFormat.throwable(t, redactor))
    }

    override fun debug(name: String, attrs: Map<String, Any?>) {
        Log.d(tag, TelemetryFormat.line(name, attrs, redactor))
    }

    companion object {
        const val TAG = "FieldVoice"
    }
}
