package fieldvoice.storage.db

import android.content.Context
import androidx.room.AutoMigration
import androidx.room.Database
import androidx.room.DeleteTable
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.AutoMigrationSpec
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import java.io.File

/**
 * v14 drops `push_token` (Rscribe T8.9): the FCM token store. FCM was replaced by the appliance's event
 * stream (plan 0.4), so nothing wrote or read it.
 */
@DeleteTable(tableName = "push_token")
class DropPushToken : AutoMigrationSpec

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
        MetricPointEntity::class, FaultCacheEntity::class, PhotoEntity::class,
        CrewAlertCacheEntity::class, WorkOrderCacheEntity::class, BriefingCacheEntity::class,
        SubmissionOutboxEntity::class, DispatchMessageEntity::class,
    ],
    autoMigrations = [
        AutoMigration(from = 1, to = 2), // revision_outbox.conflictJson (T4.5)
        AutoMigration(from = 2, to = 3), // session.receiptJws, ackedUtcMs, shreddedUtcMs (T5.5)
        AutoMigration(from = 3, to = 4), // metric_point; session.sealedUtcMs, speechEndUtcMs (T5.18)
        AutoMigration(from = 4, to = 5), // trail_point.sealed (red team: hardened mode seals fixes)
        AutoMigration(from = 5, to = 6), // fault_cache (T6.12)
        AutoMigration(from = 6, to = 7), // photo (T6.10)
        AutoMigration(from = 7, to = 8), // photo.layer, photo.drawingOf (T6.11)
        AutoMigration(from = 8, to = 9), // crew_alert_cache (T6.15)
        AutoMigration(from = 9, to = 10), // work_order_cache (T6.19)
        AutoMigration(from = 10, to = 11), // briefing_cache (T6.35)
        AutoMigration(from = 11, to = 12), // submission_outbox (Rscribe T7.6)
        AutoMigration(from = 12, to = 13), // dispatch_message (Rscribe T7.17)
        AutoMigration(from = 13, to = 14, spec = DropPushToken::class), // Rscribe T8.9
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
    abstract fun metrics(): MetricPointDao
    abstract fun faults(): FaultCacheDao
    abstract fun photos(): PhotoDao
    abstract fun crewAlerts(): CrewAlertCacheDao
    abstract fun workOrders(): WorkOrderCacheDao
    abstract fun briefing(): BriefingCacheDao
    abstract fun submissions(): SubmissionDao
    abstract fun messages(): DispatchMessageDao

    companion object {
        const val VERSION = 14
        const val NAME = "fieldvoice.db"

        /** Hand-written migrations, in order. Auto-migrations are declared on [Database]. */
        val MIGRATIONS: Array<Migration> = emptyArray()

        /** `PRAGMA secure_delete = ON` at open. A pragma that returns a row, so it is run as a query. */
        internal object SecureDelete : RoomDatabase.Callback() {
            override fun onOpen(db: SupportSQLiteDatabase) {
                db.query("PRAGMA secure_delete = ON").use { it.moveToFirst() }
            }
        }

        fun defaultFile(context: Context): File = File(context.noBackupFilesDir, NAME)

        /**
         * Opens the database. [openHelperFactory] is SQLCipher's in the app
         * (`AndroidSecurity.database.supportFactory()`, security-impl); tests may pass the framework one.
         * storage never sees the key.
         *
         * `secure_delete` (10 §4.10) is set on every open: SQLite then zeroes the content of deleted rows
         * instead of leaving it in free pages. It is a per-connection setting; Room writes only through
         * the connection that [RoomDatabase.Callback.onOpen] configures, and deleting is a write.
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
                .addCallback(SecureDelete)
                .build()
    }
}
