package fieldvoice.storage.db

import android.content.Context
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import fieldvoice.core.model.UlidGenerator
import fieldvoice.core.model.session.SessionPurpose
import fieldvoice.core.model.session.SessionStatus
import fieldvoice.core.model.session.Trigger
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/** Room over the framework SQLite (Robolectric). The app passes SQLCipher's factory instead (androidTest covers it). */
object DbTestSupport {
    val context: Context get() = ApplicationProvider.getApplicationContext()

    fun open(file: File): FieldVoiceDatabase = FieldVoiceDatabase.open(context, FrameworkSQLiteOpenHelperFactory(), file)

    private val ids = UlidGenerator(System::currentTimeMillis)
    fun ulid(): String = ids.next()

    fun shift(id: String = ulid()) = ShiftEntity(
        id = id, toolId = "fieldcrew", userId = "unenrolled", deviceId = "unenrolled",
        startedUtcMs = 1_800_000_000_000, startedMonoNs = 1_000_000_000, bootCount = 3, tz = "America/New_York",
        status = ShiftStatus.ACTIVE, lastHeartbeatUtcMs = 1_800_000_000_000, lastHeartbeatMonoNs = 1_000_000_000,
    )

    fun session(
        shiftId: String,
        id: String = ulid(),
        status: SessionStatus = SessionStatus.RECORDING,
        createdUtcMs: Long = 1_800_000_000_000,
        urgent: Boolean = false,
    ) = SessionEntity(
        id = id, shiftId = shiftId, toolId = "fieldcrew", purpose = SessionPurpose.REPORT, trigger = Trigger.APP_BUTTON,
        status = status, statusChangedUtcMs = createdUtcMs, createdUtcMs = createdUtcMs, createdMonoNs = 2_000_000_000,
        bootCount = 3, epochStart = 1, startFrame = 8_000, urgentHint = urgent, micRoute = "builtin",
        dirPath = "sessions/$id",
    )
}

/** Wall clock the test moves by hand. */
class TestWallClock(start: Long = 1_800_000_000_000) : () -> Long {
    private val t = AtomicLong(start)
    override fun invoke(): Long = t.get()
    fun advance(ms: Long) { t.addAndGet(ms) }
}
