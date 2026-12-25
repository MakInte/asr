package fieldvoice.sync.upload

import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.FileInputStream
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Android 16 job quota with a foreground service (08 §3.5, §9.3 fault matrix, F4), on a real
 * JobScheduler. With `OVERRIDE_QUOTA_ENFORCEMENT_TO_FGS_JOBS` enabled and the app in the `rare` standby
 * bucket, expedited quota runs out; an urgent upload must still run, as ordinary work
 * (`RUN_AS_NON_EXPEDITED_WORK_REQUEST`), never be dropped.
 *
 * Needs an API 36 device or emulator (`adb shell am compat` on the test package); compile-checked in CI,
 * not run there.
 */
@RunWith(AndroidJUnit4::class)
class QuotaOverrideTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val pkg = context.packageName
    private lateinit var server: MockWebServer

    private fun shell(cmd: String): String {
        val pfd: ParcelFileDescriptor = instrumentation.uiAutomation.executeShellCommand(cmd)
        return FileInputStream(pfd.fileDescriptor).use { it.readBytes().decodeToString() }.also { pfd.close() }
    }

    @Before fun setUp() {
        assumeTrue("Android 16 behaviour", Build.VERSION.SDK_INT >= 36)
        server = MockWebServer().apply { start() }
        // --no-kill: by default `am compat` force-stops the package, which is this very instrumentation process.
        shell("am compat enable --no-kill OVERRIDE_QUOTA_ENFORCEMENT_TO_FGS_JOBS $pkg")
        shell("am set-standby-bucket $pkg rare")
    }

    @After fun tearDown() {
        if (Build.VERSION.SDK_INT < 36) return
        shell("am compat reset --no-kill OVERRIDE_QUOTA_ENFORCEMENT_TO_FGS_JOBS $pkg")
        shell("am set-standby-bucket $pkg active")
        server.close()
    }

    @Test fun urgentWorkRunsAsOrdinaryWorkWhenExpeditedQuotaIsGone() {
        val wm = WorkManager.getInstance(context)
        // A probe worker per request: the real SessionSyncWorker needs the app graph; what is under test
        // here is the request shape (expedited + RUN_AS_NON_EXPEDITED) against the platform's quota.
        val requests = (1..20).map { i ->
            val base = WorkUploadScheduler.request("01JF3Z8Q4K7M2N5P8R1S3T${"%04d".format(i)}", urgent = true)
            androidx.work.OneTimeWorkRequest.Builder(ProbeWorker::class.java)
                .setInputData(workDataOf("url" to server.url("/probe/$i").toString()))
                .setConstraints(base.workSpec.constraints)
                .setExpedited(base.workSpec.outOfQuotaPolicy)
                .build()
        }
        repeat(requests.size) { server.enqueue(MockResponse.Builder().code(204).build()) }
        requests.forEach { wm.enqueue(it) }

        val end = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(5)
        while (System.currentTimeMillis() < end && requests.any { wm.getWorkInfoById(it.id).get()?.state != WorkInfo.State.SUCCEEDED }) {
            Thread.sleep(500)
        }
        assertTrue(requests.all { wm.getWorkInfoById(it.id).get()?.state == WorkInfo.State.SUCCEEDED }, "every urgent upload ran")
        assertEquals(requests.size, server.requestCount)
    }

    class ProbeWorker(ctx: android.content.Context, params: androidx.work.WorkerParameters) : androidx.work.CoroutineWorker(ctx, params) {
        override suspend fun doWork(): Result {
            val url = inputData.getString("url") ?: return Result.failure()
            okhttp3.OkHttpClient().newCall(okhttp3.Request.Builder().url(url).build()).execute().use { }
            return Result.success()
        }

        override suspend fun getForegroundInfo(): androidx.work.ForegroundInfo =
            androidx.work.ForegroundInfo(
                1,
                androidx.core.app.NotificationCompat.Builder(applicationContext, "probe").setSmallIcon(android.R.drawable.stat_sys_upload).build(),
            )
    }
}
