package fieldvoice.sync.guides

import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.ApiResult
import fieldvoice.sync.api.GuideEntry
import fieldvoice.sync.api.GuideManifest
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GuideRepositoryTest {
    @get:Rule val tmp = TemporaryFolder()

    private val pole = "gde_" + "1".repeat(32)
    private val video = "gde_" + "2".repeat(32)

    private class FakeApi : GuideApi {
        var guides = listOf<GuideEntry>()
        val bytes = mutableMapOf<Pair<String, Int>, ByteArray>()
        var online = true
        val manifestCalls = mutableListOf<String?>()
        val fetched = mutableListOf<Pair<String, Int>>()
        val etag get() = "\"" + guides.joinToString { "${it.id}:${it.version}" }.hashCode() + "\""

        override fun manifest(ifNoneMatch: String?): ApiResult<GuideManifest?> {
            manifestCalls += ifNoneMatch
            if (!online) return ApiFailure.Network(IOException("offline"))
            return if (ifNoneMatch == etag) ApiResult.Ok(null, 304) else ApiResult.Ok(GuideManifest(guides, etag), 200)
        }

        override fun content(guideId: String, version: Int, sink: (InputStream) -> Unit): ApiResult<Unit> {
            if (!online) return ApiFailure.Network(IOException("offline"))
            fetched += guideId to version
            sink(bytes.getValue(guideId to version).inputStream())
            return ApiResult.Ok(Unit, 200)
        }

        fun publish(id: String, title: String, version: Int, data: ByteArray, type: String = "application/pdf", hash: String = sha(data)) {
            bytes[id to version] = data
            guides = guides.filter { it.id != id } + GuideEntry(id, title, emptyList(), version, hash, data.size.toLong(), type)
        }
    }

    private val api = FakeApi()
    private var wifi = false
    private fun repo() = GuideRepository(tmp.root, { api }, { wifi }, { 1_000L }, largeBytes = 100)

    @Test fun `guides download once, open offline and are found by title`() = runTest {
        api.publish(pole, "Setting a pole", 1, "%PDF-pole-1".toByteArray())
        val repo = repo()
        assertEquals(GuideSync.Synced(downloaded = 1, removed = 0, waitingForWifi = 0, corrupt = 0), repo.sync())
        assertNull(api.manifestCalls.single(), "first sync has no etag")

        assertIs<GuideSync.Synced>(repo.sync())
        assertEquals(api.etag, api.manifestCalls.last(), "then If-None-Match")
        assertEquals(1, api.fetched.size, "a 304 downloads nothing")

        api.online = false
        assertIs<GuideSync.Failed>(repo.sync())
        val shelf = repo.shelf()
        assertEquals(1_000L, shelf.syncedUtcMs)
        val g = shelf.guides.single()
        assertTrue(g.ready)
        assertEquals("%PDF-pole-1", g.file!!.readText())
        assertEquals(GuideKind.PDF, g.kind)
        assertEquals(listOf(pole), repo.search("POLE set").map { it.id })
        assertEquals(emptyList(), repo.search("guying"))
        assertEquals(1, repo.search("  ").size)
    }

    @Test fun `a large update waits for wifi and the previous edition still opens`() = runTest {
        api.publish(video, "Guying video", 1, ByteArray(50) { 1 }, "video/mp4")
        val repo = repo()
        repo.sync()
        api.publish(video, "Guying video", 2, ByteArray(150) { 2 }, "video/mp4")

        assertEquals(GuideSync.Synced(downloaded = 0, removed = 0, waitingForWifi = 1, corrupt = 0), repo.sync())
        repo.shelf().guides.single().let {
            assertTrue(it.previous)
            assertEquals(50L, it.file!!.length())
            assertEquals(GuideKind.VIDEO, it.kind)
        }
        assertEquals(1, repo.shelf().waiting)

        wifi = true
        assertEquals(GuideSync.Synced(downloaded = 1, removed = 1, waitingForWifi = 0, corrupt = 0), repo.sync())
        repo.shelf().guides.single().let {
            assertFalse(it.previous)
            assertEquals(150L, it.file!!.length())
        }
        assertEquals(1, tmp.root.resolve("files").list()!!.size, "the old edition is gone")
    }

    @Test fun `a retired guide's file goes and a file that fails its hash is never kept`() = runTest {
        api.publish(pole, "Setting a pole", 1, "%PDF-pole".toByteArray())
        val repo = repo()
        repo.sync()
        api.guides = emptyList()
        api.publish(video, "Bad", 1, "tampered".toByteArray(), "text/markdown", hash = "0".repeat(64))
        api.guides = api.guides + GuideEntry("../../etc", "Escapes", emptyList(), 1, "0".repeat(64), 5, "application/pdf")

        assertEquals(GuideSync.Synced(downloaded = 0, removed = 1, waitingForWifi = 0, corrupt = 1), repo.sync())
        val shelf = repo.shelf()
        assertEquals(listOf(video), shelf.guides.map { it.id }, "a malformed id is never stored")
        assertNull(shelf.guides.single().file)
        assertEquals(0, tmp.root.resolve("files").list()!!.size)
    }

    @Test fun `with no credential nothing changes`() = runTest {
        val repo = GuideRepository(tmp.root, { null }, { true })
        assertEquals(GuideSync.Failed(ApiFailure.NoCredential), repo.sync())
        assertEquals(GuideShelf(emptyList(), null), repo.shelf())
    }

    private companion object {
        fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    }
}
