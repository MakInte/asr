package fieldvoice.app.fieldcrew.auth

import android.content.Context

/**
 * Whether to offer fingerprint sign-in (a Keycloak passkey, T6.8) after a sign-in, per person on this
 * phone. Asked until the person sets one up or says "Not now"; a browser closed half-way asks again at the
 * next sign-in. Holds no secret, only the choice.
 *
 * T8.8: a passkey is only an extra on top of the password. It isn't offered where the phone has nowhere to
 * keep one ([fieldvoice.sync.auth.PasskeySupport]), and a setup the phone couldn't finish ends the asking
 * once the person chooses to keep the password ([unavailable]).
 */
class PasskeyOffer(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun shouldOffer(subject: String): Boolean = prefs.getString(key(subject), null) == null

    fun setUp(subject: String) = prefs.edit().putString(key(subject), SET_UP).apply()

    fun declined(subject: String) = prefs.edit().putString(key(subject), DECLINED).apply()

    /** The phone couldn't keep a passkey and the person keeps the password: not asked again. */
    fun unavailable(subject: String) = prefs.edit().putString(key(subject), UNAVAILABLE).apply()

    /** True once a passkey was set up for [subject] on this phone: the sign-in copy mentions the fingerprint. */
    fun hasPasskey(subject: String): Boolean = prefs.getString(key(subject), null) == SET_UP

    private fun key(subject: String) = "passkey.$subject"

    private companion object {
        const val PREFS = "field_crew_auth"
        const val SET_UP = "set_up"
        const val DECLINED = "declined"
        const val UNAVAILABLE = "unavailable"
    }
}
