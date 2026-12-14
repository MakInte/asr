package fieldvoice.storage.db

import android.content.Context
import androidx.room.AutoMigration
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteOpenHelper
import java.io.File

/**
 * The local index (08 §3). One SQLCipher-encrypted database, `fieldvoice.db` under `noBackupFilesDir`.
 *
 * Migrations (08 §3.4): the schema JSON of every version is exported to `storage/schemas/` and
 * committed. Additive changes use `@AutoMigration`; anything else goes in [MIGRATIONS]. There is
 * **no** destructive fallback: the queue holds unsent field reports. The migration tests run every
 * path from version 1 to [VERSION].
 */
@Database(
    version = FieldVoiceDatabase.VERSION,
    exportSchema = true,
    entities = [
        ShiftEntity::class, SessionEntity::class, AudioChunkEntity::class, SessionFileEntity::class,
        TrailPointEntity::class, ReportEntity::class, RevisionOutboxEntity::class, DraftTranscriptEntity::class,
        PushTokenEntity::class,
    ],
    autoMigrations = [
        AutoMigration(from = 1, to = 2), // revision_outbox.conflictJson (T4.5)
    ],
)
abstract class FieldVoiceDatabase : RoomDatabase() {
    abstract fun sessions(): SessionDao
    abstract fun chunks(): ChunkDao
    abstract fun files(): SessionFileDao
    abstract fun trail(): TrailDao
    abstract fun reports(): ReportDao
    abstract fun revisions(): RevisionDao
    abstract fun shifts(): ShiftDao
    abstract fun drafts(): DraftTranscriptDao
    abstract fun pushTokens(): PushTokenDao

    companion object {
        const val VERSION = 2
        const val NAME = "fieldvoice.db"

        /** Hand-written migrations, in order. Auto-migrations are declared on [Database]. */
        val MIGRATIONS: Array<Migration> = emptyArray()

        fun defaultFile(context: Context): File = File(context.noBackupFilesDir, NAME)

        /**
         * Opens the database. [openHelperFactory] is SQLCipher's in the app
         * (`AndroidSecurity.database.supportFactory()`, security-impl); tests may pass the framework one.
         * storage never sees the key.
         */
        fun open(
            context: Context,
            openHelperFactory: SupportSQLiteOpenHelper.Factory,
            file: File = defaultFile(context),
        ): FieldVoiceDatabase =
            Room.databaseBuilder(context.applicationContext, FieldVoiceDatabase::class.java, file.absolutePath)
                .openHelperFactory(openHelperFactory)
                .addMigrations(*MIGRATIONS)
                .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                .build()
    }
}
