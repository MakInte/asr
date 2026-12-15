package fieldvoice.capture.sdk.onboarding

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import fieldvoice.core.security.ConsentRecord
import fieldvoice.core.security.ConsentRecorder

/**
 * Onboarding bookkeeping in private SharedPreferences: the accepted notice ([ConsentRecorder]), the
 * optional steps skipped, the battery checklist confirmation, the tile offer, and whether onboarding
 * ran to the end once. `data_extraction_rules.xml` excludes `sharedpref` from backup and transfer, so
 * a restored phone asks for consent again. Writes use `commit()`: consent must be on disk before Start
 * shift is enabled.
 */
@SuppressLint("ApplySharedPref") // commit(): see above
class OnboardingStore(
    context: Context,
    private val nowUtcMs: () -> Long = System::currentTimeMillis,
) : ConsentRecorder {
    private val prefs: SharedPreferences = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    override fun current(): ConsentRecord? {
        val v = prefs.getString(KEY_CONSENT_VERSION, null) ?: return null
        return ConsentRecord(v, prefs.getLong(KEY_CONSENT_UTC, 0L))
    }

    override fun record(version: String): ConsentRecord {
        val r = ConsentRecord(version, nowUtcMs())
        check(prefs.edit().putString(KEY_CONSENT_VERSION, r.version).putLong(KEY_CONSENT_UTC, r.recordedUtcMs).commit()) { "consent not saved" }
        return r
    }

    val skipped: Set<OnboardingStep>
        get() = prefs.getStringSet(KEY_SKIPPED, emptySet()).orEmpty().mapNotNull { n -> OnboardingStep.entries.firstOrNull { it.name == n } }.toSet()

    fun skip(step: OnboardingStep) {
        require(!step.required) { "$step can't be skipped" }
        prefs.edit().putStringSet(KEY_SKIPPED, (skipped + step).map { it.name }.toSet()).commit()
    }

    /** Settings › Onboarding again: skipped steps are offered once more. */
    fun reopen() {
        prefs.edit().remove(KEY_SKIPPED).putBoolean(KEY_FINISHED, false).commit()
    }

    var batteryConfirmed: Boolean
        get() = prefs.getBoolean(KEY_BATTERY_CONFIRMED, false)
        set(v) { prefs.edit().putBoolean(KEY_BATTERY_CONFIRMED, v).commit() }

    var tileOffered: Boolean
        get() = prefs.getBoolean(KEY_TILE_OFFERED, false)
        set(v) { prefs.edit().putBoolean(KEY_TILE_OFFERED, v).commit() }

    var finished: Boolean
        get() = prefs.getBoolean(KEY_FINISHED, false)
        set(v) { prefs.edit().putBoolean(KEY_FINISHED, v).commit() }

    internal companion object {
        const val PREFS = "fv_onboarding"
        const val KEY_CONSENT_VERSION = "consent_notice_version"
        const val KEY_CONSENT_UTC = "consent_recorded_utc_ms"
        const val KEY_SKIPPED = "skipped_steps"
        const val KEY_BATTERY_CONFIRMED = "battery_checklist_confirmed"
        const val KEY_TILE_OFFERED = "tile_offered"
        const val KEY_FINISHED = "finished"
    }
}
