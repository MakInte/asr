package fieldvoice.sync.upload

import fieldvoice.core.model.SessionId
import fieldvoice.core.model.session.SessionDraft
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.core.model.session.SessionStatus
import fieldvoice.storage.DraftAttacher
import fieldvoice.storage.Sealer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * T5.17: a draft that is ready before the upload starts joins the package, the manifest lists it, and the
 * uploader sends it before finalize. Later, it stays on the phone.
 */
@RunWith(RobolectricTestRunner::class)
class DraftUploadTest {
    private val phone = Phone()
    private val api = FakeApi()

    @After fun tearDown() {
        api.close()
        phone.close()
    }

    private fun draft(sid: String) = SessionDraft(
        sessionId = sid, engine = SessionManifest.EngineId("sherpa-onnx-asr", "nemo-480ms-int8"), createdUtcMs = 1_765_390_050_000L,
        audioMs = 60_000, text = "transformer down", computeMs = 2_100,
        words = listOf(SessionDraft.Word("transformer", 500, 1_100, 0.9), SessionDraft.Word("down", 1_100, 1_500, 0.8)),
    )

    private fun attach(sid: String, store: Phone = phone) = runBlocking { DraftAttacher(store.repo, store.store).attach(SessionId(sid), draft(sid)) }

    private fun sync(sid: String) = runBlocking { phone.uploader(api.client()).syncOnce(sid, LeaseOwners.WORKER) }

    private fun sealed(): String = phone.record(chunks = 2).also { phone.seal(it) }

    @Test fun `a draft ready before the upload is listed in the manifest and sent before finalize`() {
        val sid = sealed()
        assertEquals(DraftAttacher.Outcome.ATTACHED, attach(sid))

        val m = phone.store.readManifest(SessionId(sid))!!
        val bytes = draft(sid).encode()
        assertEquals(SessionManifest.FileRef("draft.json", bytes.size.toLong(), sha256Hex(bytes)), m.files.draft)
        assertTrue(Sealer(phone.store, { _, _ -> emptyList() }, { _, _, _ -> emptyList() }).verify(SessionId(sid)), "the amended package still verifies")
        assertEquals(phone.store.manifestSha256(SessionId(sid)), phone.row(sid).manifestSha256)

        assertEquals(SyncOutcome.Done, sync(sid))
        assertContentEquals(bytes, api.drafts[sid])
        assertEquals(m.files.draft, api.manifests[sid]!!.files.draft)
        val order = api.log.filter { it.startsWith("PUT /sessions/$sid/draft") || it.startsWith("POST /sessions/$sid/finalize") }
        assertEquals(listOf("PUT /sessions/$sid/draft", "POST /sessions/$sid/finalize"), order)
        assertEquals(SessionStatus.UPLOADED, phone.row(sid).status)
    }

    @Test fun `once the upload has started the draft stays on the phone`() {
        val sid = sealed()
        runBlocking { phone.repo.transition(sid, setOf(SessionStatus.SEALED), SessionStatus.UPLOADING) }
        val before = phone.store.readManifest(SessionId(sid))

        assertEquals(DraftAttacher.Outcome.UPLOAD_STARTED, attach(sid))
        assertEquals(before, phone.store.readManifest(SessionId(sid)))
        assertEquals(SyncOutcome.Done, sync(sid))
        assertNull(api.drafts[sid])
    }

    @Test fun `the uploader's lease keeps the drafter out`() {
        val sid = sealed()
        runBlocking { phone.repo.acquireLease(sid, LeaseOwners.SERVICE) }
        assertEquals(DraftAttacher.Outcome.LEASED, attach(sid))
        assertNull(phone.store.readManifest(SessionId(sid))!!.files.draft)
    }

    @Test fun `a hardened Session gets no draft in its package`() {
        val enc = SessionManifest.Enc.of(kid = "K_1AGV5AdWSYdD-6bQWQqQzBdTr78zz0oELQC4VJ91c", wrappedDek = "BAAA")
        val hardened = Phone(encFor = { enc })
        try {
            val sid = hardened.record(chunks = 1).also { hardened.seal(it) }
            assertEquals(DraftAttacher.Outcome.HARDENED, attach(sid, hardened))
            assertNull(hardened.store.readManifest(SessionId(sid))!!.files.draft)
            assertTrue(!hardened.store.dir(SessionId(sid)).draft.exists())
        } finally {
            hardened.close()
        }
    }

    @Test fun `a refused draft doesn't hold up the report`() {
        val sid = sealed()
        attach(sid)
        api.failNext("/draft", 422, "schema_invalid_fields")
        assertEquals(SyncOutcome.Done, sync(sid))
        assertEquals(SessionStatus.UPLOADED, phone.row(sid).status)
        assertNull(api.drafts[sid])
    }

    @Test fun `a server without the draft route still commits the report`() {
        val sid = sealed()
        attach(sid)
        api.fault({ it.url.encodedPath.endsWith("/draft") }) { FakeApi.json(404, """{"detail":"Not Found"}""") }
        assertEquals(SyncOutcome.Done, sync(sid))
        assertEquals(SessionStatus.UPLOADED, phone.row(sid).status)
        assertEquals(1, api.log.count { it == "PUT /sessions/$sid" }, "no re-open for the draft")
    }

    @Test fun `a transient failure on the draft retries it before finalize`() {
        val sid = sealed()
        attach(sid)
        api.failNext("/draft", 503, "unavailable")
        assertIs<SyncOutcome.Retry>(sync(sid))
        assertTrue(api.finalized[sid] == null)
        assertEquals(SyncOutcome.Done, sync(sid))
        assertTrue(api.drafts[sid] != null)
        assertEquals(2, api.log.count { it == "PUT /sessions/$sid/draft" }) // the 503, then the stored one
    }

    @Test fun `a draft already on the server is not sent again`() {
        val sid = sealed()
        attach(sid)
        api.failNext("/finalize", 503, "unavailable")
        assertIs<SyncOutcome.Retry>(sync(sid))
        assertEquals(SyncOutcome.Done, sync(sid))
        assertEquals(1, api.log.count { it == "PUT /sessions/$sid/draft" })
    }
}
