package fieldvoice.core.security

/**
 * Database key hook (08 §10, 10 §4.1). The Room database is SQLCipher; its key is 32 random bytes
 * wrapped by the Keystore wrapping key (`security-impl`). Pure JVM here so `core-model` stays free of
 * androidx.sqlite: `security-impl`'s implementation also hands out the `SupportSQLiteOpenHelper.Factory`
 * that `storage` passes to `Room.databaseBuilder(...).openHelperFactory(...)` (T2.3).
 *
 * If the key is lost (Keystore entry gone, app data restored without it) the database can't be opened:
 * the caller drops it and rebuilds the index from the Session files (08 §3.4) if their keys survive.
 */
interface DatabaseKeyProvider {
    /** A fresh copy of the raw 32-byte database key; the caller zeroes it after use. */
    fun passphrase(): ByteArray
}
