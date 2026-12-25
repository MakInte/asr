package fieldvoice.storage.db

import androidx.test.ext.junit.runners.AndroidJUnit4
import fieldvoice.core.security.KeyLockedException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The transcript check's row (Rscribe T7.6): awaiting → checked → sent, and its content sealed in hardened mode. */
@RunWith(AndroidJUnit4::class)
class SubmissionOutboxTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var db: FieldVoiceDatabase
    private val clock = TestWallClock()
    private val sid = DbTestSupport.ulid()

    @Before fun setUp() {
        db = DbTestSupport.open(tmp.newFile("fv.db").also { it.delete() })
    }

    @After fun tearDown() = db.close()

    @Test fun `a check waits, is submitted once, then sent and settled`() = runBlocking {
        val repo = SessionRepository(db, clock)
        assertTrue(repo.storeCheck(sid, """{"v":1}""", dueUtcMs = 5_000))
        clock.advance(1_000)
        assertFalse(repo.storeCheck(sid, """{"v":2}""", dueUtcMs = 6_000), "a refetch refreshes the waiting row")
        repo.check(sid)!!.run {
            assertEquals(CheckState.AWAITING, state)
            assertEquals("""{"v":2}""", transcriptJson)
            assertEquals(6_000L, dueUtcMs)
        }
        assertEquals(listOf(sid), repo.observeCheckVoiceQueue().first().map { it.sessionId })

        assertTrue(repo.submitCheck(sid, "pole leaning", "[]", """["p1"]""", "KEY"))
        assertFalse(repo.submitCheck(sid, "other words", "[]", "[]", "KEY2"), "a check is made once")
        assertFalse(repo.storeCheck(sid, """{"v":3}""", null))
        repo.check(sid)!!.run {
            assertEquals(CheckState.PENDING, state)
            assertEquals("pole leaning", verifiedText)
            assertEquals("KEY", idempotencyKey)
            assertEquals("""{"v":2}""", transcriptJson, "the transcript checked is kept")
            assertEquals(VoiceReviewState.DONE, voiceState)
        }
        assertTrue(repo.observeCheckVoiceQueue().first().isEmpty(), "a checked transcript isn't read out")
        assertEquals(1, repo.queueCounts().revisions)

        assertEquals(listOf(sid), repo.pendingChecks().map { it.sessionId })
        assertTrue(repo.checkSending(sid))
        assertTrue(repo.checkRetryLater(sid, "network"))
        assertTrue(repo.checkSending(sid))
        assertTrue(repo.checkSettled(sid, CheckState.ACKED))
        assertFalse(repo.checkSettled(sid, CheckState.FAILED, "late"), "settled once")
        repo.check(sid)!!.run {
            assertEquals(CheckState.ACKED, state)
            assertEquals(2, attempts)
        }
        assertTrue(repo.pendingChecks().isEmpty())
    }

    @Test fun `the server stopping the wait expires only an unchecked transcript`() = runBlocking {
        val repo = SessionRepository(db, clock)
        repo.storeCheck(sid, "{}", 1)
        assertTrue(repo.checkExpired(sid, "verify_timed_out"))
        assertFalse(repo.submitCheck(sid, "x", "[]", "[]", "K"))
        assertEquals(CheckState.EXPIRED, repo.check(sid)!!.state)
        assertEquals(1, repo.deleteCheck(sid))
        assertNull(repo.check(sid))
    }

    @Test fun `the voice path counts its readings and leaves a deferred check for the screen`() = runBlocking {
        val repo = SessionRepository(db, clock)
        repo.storeCheck(sid, "{}", 1)
        assertTrue(repo.checkVoiced(sid))
        assertTrue(repo.checkVoiceDeferred(sid, voiceAgain = true))
        assertEquals(1, repo.observeCheckVoiceQueue().first().single().voiceAttempts)
        assertTrue(repo.checkVoiceDeferred(sid, voiceAgain = false))
        assertTrue(repo.observeCheckVoiceQueue().first().isEmpty())
        assertEquals(CheckState.AWAITING, repo.check(sid)!!.state, "still waiting for the screen")
    }

    @Test fun `hardened mode seals the words and opens them after a restart once unlocked`() = runBlocking {
        val keys = TestFieldKeys()
        val plain = SessionRepository(db, clock)
        plain.storeCheck(sid, """{"heard":"pole leaning"}""", 1)   // written before hardened mode was on
        val first = SessionRepository(db, clock, keys.cipher())
        assertEquals(1, first.sealPlaintext())
        first.submitCheck(sid, "pole leaning badly", """[{"segment":0}]""", "[]", "K")
        val raw = db.openHelper.readableDatabase.query("SELECT transcriptJson || verifiedText || editsJson FROM submission_outbox")
            .use { it.moveToFirst(); it.getString(0) }
        assertFalse("pole" in raw || "segment" in raw, raw)

        keys.locked = true
        val restarted = SessionRepository(db, clock, keys.cipher())
        assertFailsWith<KeyLockedException> { restarted.pendingChecks() }
        keys.locked = false
        restarted.pendingChecks().single().run {
            assertEquals("pole leaning badly", verifiedText)
            assertEquals("""{"heard":"pole leaning"}""", transcriptJson)
        }
    }
}
