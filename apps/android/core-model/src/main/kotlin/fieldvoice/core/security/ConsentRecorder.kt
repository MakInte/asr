package fieldvoice.core.security

/**
 * One acceptance of the consent and location notice (08 §10 "Consent", 10 §5.4): which version of the
 * notice the worker agreed to, and when (wall clock, ms since the epoch).
 */
data class ConsentRecord(val version: String, val recordedUtcMs: Long) {
    init {
        require(version.isNotBlank()) { "consent notice version is blank" }
    }
}

/**
 * Consent hook (08 §10). Onboarding calls [record] when the worker taps "I agree" on the notice; the
 * capture SDK reads [current] when a shift starts and writes its version into every Session's
 * `privacy.consent_notice_version`. Start shift is blocked until [current] matches the notice version
 * the app ships (T2.8).
 *
 * `record` is blocking (08's sketch had `suspend`): it is a single small write, and the caller needs it
 * durable before Start shift is enabled.
 */
interface ConsentRecorder {
    fun current(): ConsentRecord?

    fun record(version: String): ConsentRecord
}
