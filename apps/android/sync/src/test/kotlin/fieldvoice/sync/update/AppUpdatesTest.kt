package fieldvoice.sync.update

import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.ApiResult
import fieldvoice.sync.api.AppRelease
import fieldvoice.sync.api.Problem
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AppUpdatesTest {
    @get:Rule val tmp = TemporaryFolder()

    private val apkBytes = ByteArray(300_000) { (it * 31 % 251).toByte() }

    private fun releaseOf(code: Long, bytes: ByteArray = apkBytes) = AppRelease(
        versionCode = code, versionName = "0.$code.0",
        sha256 = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) },
        size = bytes.size.toLong(),
    )

    private inner class FakeApi : AppReleaseApi {
        var release: AppRelease? = releaseOf(8)
        var body: ByteArray = apkBytes
        var online = true
        var cutAt: Int? = null
        var honoursRange = true
        var releaseCalls = 0
        val ranges = mutableListOf<Long>()

        override fun release(): ApiResult<AppRelease?> {
            releaseCalls++
            if (!online) return ApiFailure.Network(IOException("offline"))
            return release?.let { ApiResult.Ok(it, 200) } ?: ApiResult.Ok(null, 404)
        }

        override fun apk(from: Long, sink: (InputStream, Boolean) -> Unit): ApiResult<Unit> {
            ranges += from
            if (!online) return ApiFailure.Network(IOException("offline"))
            val partial = from > 0 && honoursRange
            val start = if (partial) from.toInt() else 0
            val end = cutAt ?: body.size
            return try {
                sink(object : InputStream() {
                    var i = start
                    override fun read(): Int = if (i >= end) {
                        if (end < body.size) throw IOException("connection reset") else -1
                    } else body[i++].toInt() and 0xff
                }, partial)
                ApiResult.Ok(Unit, if (partial) 206 else 200)
            } catch (e: IOException) {
                ApiFailure.Network(e)
            }
        }
    }

    private val api = FakeApi()
    private var now = 1_000_000L
    private fun updates(current: Long = 7) = AppUpdates(tmp.root, { api }, current, { now })

    @Test fun `the app sees a newer build number and only a newer one`() = runTest {
        assertIs<AppUpdateState.Available>(updates(current = 7).check())
        assertEquals(8, (updates(current = 7).current.value as? AppUpdateState.Available)?.release?.versionCode ?: 8)
        assertEquals(AppUpdateState.None, updates(current = 8).check(force = true))
        assertEquals(AppUpdateState.None, updates(current = 9).check(force = true))
        api.release = null
        assertEquals(AppUpdateState.None, updates(current = 7).check(force = true))
    }

    @Test fun `it asks the server twice a day at most, and keeps what it knew when offline`() = runTest {
        val u = updates()
        u.check()
        u.check()
        assertEquals(1, api.releaseCalls)
        now += AppUpdates.CHECK_EVERY_MS
        api.online = false
        assertIs<AppUpdateState.Available>(u.check())
        assertEquals(2, api.releaseCalls)
        api.online = true
        u.check(force = true)
        assertEquals(3, api.releaseCalls)
    }

    @Test fun `a broken download resumes with a range and is checked before it is ready`() = runTest {
        val u = updates()
        val release = (u.check() as AppUpdateState.Available).release
        api.cutAt = 100_000
        assertIs<DownloadResult.Failed>(u.download(release))
        assertTrue(File(tmp.root, "rscribe-8.apk.part").length() == 100_000L, "the partial file is kept to resume")
        api.cutAt = null
        val ok = assertIs<DownloadResult.Ok>(u.download(release))
        assertEquals(listOf(0L, 100_000L), api.ranges)
        assertTrue(ok.apk.readBytes().contentEquals(apkBytes))
        assertIs<AppUpdateState.Ready>(u.current.value)
        // A restart finds the checked file and offers to install at once.
        assertIs<AppUpdateState.Ready>(updates().check(force = true))
    }

    @Test fun `a server that ignores the range sends the whole file again`() = runTest {
        val u = updates()
        val release = (u.check() as AppUpdateState.Available).release
        api.cutAt = 50_000
        u.download(release)
        api.cutAt = null
        api.honoursRange = false
        assertIs<DownloadResult.Ok>(u.download(release))
    }

    @Test fun `bytes that don't match the release are never offered for install`() = runTest {
        val u = updates()
        val release = (u.check() as AppUpdateState.Available).release
        api.body = apkBytes.copyOf().also { it[10] = (it[10] + 1).toByte() }
        assertEquals(DownloadResult.Corrupt, u.download(release))
        assertFalse(File(tmp.root, "rscribe-8.apk").exists())
        assertFalse(File(tmp.root, "rscribe-8.apk.part").exists())
        assertIs<AppUpdateState.Available>(u.current.value)

        api.body = apkBytes + ByteArray(10)
        assertEquals(DownloadResult.Corrupt, u.download(release), "longer than the release says")
        assertEquals(DownloadResult.Corrupt, u.download(release.copy(sha256 = "nope")))
    }

    @Test fun `once the update is installed its file is removed`() = runTest {
        val u = updates()
        u.download((u.check() as AppUpdateState.Available).release)
        assertTrue(File(tmp.root, "rscribe-8.apk").exists())
        assertEquals(AppUpdateState.None, updates(current = 8).check())
        assertFalse(File(tmp.root, "rscribe-8.apk").exists())
    }

    @Test fun `a 404 from the server is no update, other failures change nothing`() = runTest {
        val failing = object : AppReleaseApi {
            override fun release() = ApiFailure.Http(503, null as Problem?)
            override fun apk(from: Long, sink: (InputStream, Boolean) -> Unit) = ApiFailure.Http(503, null)
        }
        val u = AppUpdates(tmp.root, { failing }, 7, { now })
        assertEquals(AppUpdateState.None, u.check())
        assertEquals(AppUpdateState.None, AppUpdates(tmp.root, { null }, 7, { now }).check(force = true))
    }
}
