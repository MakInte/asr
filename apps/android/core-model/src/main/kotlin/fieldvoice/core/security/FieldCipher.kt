package fieldvoice.core.security

import java.io.IOException

/**
 * Column encryption for the Session content the database holds (red team, 10 §4.3): report text and
 * fields, the revision outbox, the on-device draft transcript and trail fixes. The database itself is
 * SQLCipher under a key that opens whenever the app runs, locked phone included, so in hardened mode
 * those columns are sealed again at the application layer under a key only an unlocked device opens
 * (`security-impl`'s `SealedFieldCipher`, over `K_read`).
 *
 * Like the hardened audio, sealing needs no secret: a locked phone still stores what it captures or
 * fetches. Opening a value written by an earlier process needs the device unlocked; one written by this
 * process opens with the key it made (so the hands-free review and the outbox keep working while locked).
 *
 * [aad] binds a value to its row and column, so a sealed value can't be moved to another row.
 */
interface FieldCipher {
    /** Whether new values are sealed now (hardened mode on). Off: values are stored as given. */
    fun sealing(): Boolean

    /** Seals [plain]. Works while the device is locked. */
    fun seal(plain: ByteArray, aad: ByteArray): ByteArray

    /**
     * Opens a value [seal] made. [KeyLockedException] when it needs the device unlocked;
     * [SealedFieldException] when it doesn't authenticate (tampered, moved, or the key is gone).
     */
    fun open(sealed: ByteArray, aad: ByteArray): ByteArray
}

/** A sealed column value that doesn't open: changed, moved to another row, or its key is gone. */
class SealedFieldException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** Baseline mode: nothing is sealed, and a sealed value (hardened mode once on, now off) can't be opened. */
object PlaintextFieldCipher : FieldCipher {
    override fun sealing(): Boolean = false

    override fun seal(plain: ByteArray, aad: ByteArray): ByteArray = throw UnsupportedOperationException("hardened mode is off")

    override fun open(sealed: ByteArray, aad: ByteArray): ByteArray = throw SealedFieldException("a sealed value needs hardened mode")
}
