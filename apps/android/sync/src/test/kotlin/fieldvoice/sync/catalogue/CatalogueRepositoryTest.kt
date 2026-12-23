package fieldvoice.sync.catalogue

import fieldvoice.core.assessment.Catalogue
import fieldvoice.core.assessment.CatalogueMaterial
import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.ApiResult
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class CatalogueRepositoryTest {
    @get:Rule val tmp = TemporaryFolder()

    private class FakeApi : CatalogueApi {
        var catalogue = Catalogue(materials = listOf(CatalogueMaterial("XARM8", "Crossarm", "each")), etag = "\"c1\"")
        var online = true
        val asked = mutableListOf<String?>()

        override fun catalogue(ifNoneMatch: String?): ApiResult<Catalogue?> {
            asked += ifNoneMatch
            if (!online) return ApiFailure.Network(IOException("offline"))
            return if (ifNoneMatch == catalogue.etag) ApiResult.Ok(null, 304) else ApiResult.Ok(catalogue, 200)
        }
    }

    private val api = FakeApi()
    private var now = 1_000L
    private fun repo() = CatalogueRepository(tmp.root, { api }, { now })

    @Test fun `the catalogue syncs once, then 304s with the etag, and survives a restart offline`() = runTest {
        val repo = repo()
        assertNull(repo.load())
        assertEquals(CatalogueSync.Synced(changed = true), repo.sync())
        assertEquals("XARM8", repo.current.value!!.materials.single().code)
        now = 2_000L
        assertEquals(CatalogueSync.Synced(changed = false), repo.sync())
        assertEquals(listOf(null, "\"c1\""), api.asked)
        assertEquals(2_000L, repo.syncedUtcMs())

        api.online = false
        val again = repo()
        assertIs<CatalogueSync.Failed>(again.sync())
        assertEquals("\"c1\"", again.current.value!!.etag)

        api.online = true
        api.catalogue = api.catalogue.copy(materials = emptyList(), etag = "\"c2\"")
        assertEquals(CatalogueSync.Synced(changed = true), again.sync())
        assertEquals(emptyList(), again.current.value!!.materials)
        assertEquals("\"c2\"", repo().load()!!.etag)
    }

    @Test fun `without a credential nothing is asked and nothing is lost`() = runTest {
        val repo = CatalogueRepository(tmp.root, { null })
        assertEquals(CatalogueSync.Failed(ApiFailure.NoCredential), repo.sync())
        assertNull(repo.current.value)
    }
}
