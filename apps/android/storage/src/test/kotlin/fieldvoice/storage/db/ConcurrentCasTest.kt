package fieldvoice.storage.db

import androidx.test.ext.junit.runners.AndroidJUnit4
import fieldvoice.core.model.session.SessionStatus
import fieldvoice.core.model.session.SessionStatus.CLOSING
import fieldvoice.core.model.session.SessionStatus.RECORDING
import fieldvoice.core.model.session.SessionStatus.SEALED
import fieldvoice.core.model.session.SessionStatus.TRASHED
import fieldvoice.core.model.session.SessionStatus.UPLOADED
import fieldvoice.core.model.session.SessionStatus.UPLOADING
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 08 §9.3: CAS and lease under real concurrency — the in-service uploader and the WorkManager worker
 * racing for the same Session (F4), and capture racing a discard. Threads start together on a barrier;
 * every race is repeated so an interleaving bug shows up as a count mismatch.
 */
@RunWith(AndroidJUnit4::class)
class ConcurrentCasTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var db: FieldVoiceDatabase
    private lateinit var repo: SessionRepository
    private val clock = TestWallClock()
    private val illegal = mutableListOf<String>()
    private val shift = DbTestSupport.shift()

    @Before fun setUp() = runBlocking {
        db = DbTestSupport.open(tmp.newFile("fv.db").also { it.delete() })
        repo = SessionRepository(db, clock) { synchronized(illegal) { illegal += it } }
        db.shifts().upsert(shift)
    }

    @After fun tearDown() = db.close()

    private suspend fun sealedSession(): String {
        val s = DbTestSupport.session(shift.id)
        repo.createRecording(s)
        repo.transition(s.id, setOf(RECORDING), CLOSING)
        repo.seal(s.id, "a".repeat(64))
        return s.id
    }

    /** Runs [n] blocks on [n] threads released together. */
    private fun <T> race(n: Int, block: suspend (Int) -> T): List<T> = runBlocking {
        val barrier = CyclicBarrier(n)
        (0 until n).map { i ->
            async(Dispatchers.IO) {
                barrier.await()
                block(i)
            }
        }.awaitAll()
    }

    @Test fun `exactly one of many identical compare-and-sets wins`() {
        repeat(ROUNDS) {
            val id = runBlocking { sealedSession() }
            val wins = race(THREADS) { repo.transition(id, setOf(SEALED), UPLOADING) }
            assertEquals(1, wins.count { it }, "round $it")
            assertEquals(UPLOADING, runBlocking { repo.get(id)!!.status })
        }
    }

    @Test fun `discard racing the uploader leaves one consistent outcome`() {
        repeat(ROUNDS) { round ->
            val id = runBlocking { sealedSession() }
            // 0: user discards (SEALED|UPLOADING → TRASHED); 1: uploader takes it (SEALED → UPLOADING).
            val results = race(2) { i ->
                if (i == 0) repo.transition(id, setOf(SEALED, UPLOADING), TRASHED)
                else repo.transition(id, setOf(SEALED), UPLOADING)
            }
            val final = runBlocking { repo.get(id)!!.status }
            assertTrue(results[0], "round $round: discard always wins from SEALED or UPLOADING")
            assertEquals(TRASHED, final)
        }
    }

    @Test fun `the lease admits one uploader at a time`() {
        val id = runBlocking { sealedSession() }
        val holder = AtomicReference<String?>(null)
        val overlaps = AtomicInteger()
        val acquired = AtomicInteger()
        race(THREADS) { i ->
            val owner = if (i % 2 == 0) "service-$i" else "worker-$i"
            repeat(ATTEMPTS) {
                if (repo.acquireLease(id, owner)) {
                    acquired.incrementAndGet()
                    if (!holder.compareAndSet(null, owner)) overlaps.incrementAndGet()
                    yield()
                    holder.compareAndSet(owner, null)
                    check(repo.releaseLease(id, owner)) { "$owner lost a lease nobody could take" }
                }
            }
        }
        assertEquals(0, overlaps.get())
        assertTrue(acquired.get() > 0)
        assertNull(runBlocking { repo.get(id)!!.leaseOwner })
    }

    /** Both uploaders run the 08 §3.5 `syncOnce` skeleton; the Session is committed exactly once. */
    @Test fun `racing uploaders commit each session exactly once`() {
        repeat(ROUNDS) { round ->
            val id = runBlocking { sealedSession() }
            val steps = AtomicInteger()
            race(2) { i ->
                val owner = if (i == 0) "service" else "worker"
                if (!repo.acquireLease(id, owner)) return@race
                try {
                    if (repo.transition(id, setOf(SEALED), UPLOADING, leaseOwner = owner)) steps.incrementAndGet()
                    if (repo.transition(id, setOf(UPLOADING), UPLOADED, SessionPatch(committedUtcMs = clock()), owner)) {
                        steps.incrementAndGet()
                    }
                } finally {
                    repo.releaseLease(id, owner)
                }
            }
            val row = runBlocking { repo.get(id)!! }
            assertEquals(UPLOADED, row.status, "round $round")
            assertEquals(2, steps.get(), "round $round: SEALED→UPLOADING and UPLOADING→UPLOADED once each")
            assertNull(row.leaseOwner)
        }
    }

    @Test fun `an expired lease is taken over and the stale owner can no longer move the session`() {
        repeat(ROUNDS) { round ->
            val id = runBlocking { sealedSession() }
            runBlocking {
                assertTrue(repo.acquireLease(id, "stale", ttlMs = 1_000))
                assertTrue(repo.transition(id, setOf(SEALED), UPLOADING, leaseOwner = "stale"))
            }
            clock.advance(1_001)
            // The stale owner wakes up and tries to finish while the worker takes over.
            val results = race(2) { i ->
                if (i == 0) {
                    repo.transition(id, setOf(UPLOADING), UPLOADED, leaseOwner = "stale")
                } else {
                    repo.acquireLease(id, "worker") &&
                        repo.transition(id, setOf(UPLOADING), UPLOADED, leaseOwner = "worker")
                }
            }
            assertEquals(listOf(false, true), results, "round $round")
        }
    }

    @Test fun `concurrent chunk records keep exact totals`() {
        val s = DbTestSupport.session(shift.id)
        runBlocking { repo.createRecording(s) }
        race(THREADS) { i ->
            withContext(Dispatchers.IO) {
                for (seq in (1..CHUNKS).filter { it % THREADS == i }) {
                    repo.recordChunk(s.id, RecordedChunk(seq, 1, seq * 480_000L, 480_000, "audio/$seq.flac", seq.toLong(), "%064d".format(seq)))
                }
            }
        }
        val row = runBlocking { repo.get(s.id)!! }
        assertEquals(CHUNKS, row.chunkCount)
        assertEquals((1..CHUNKS).sum().toLong(), row.bytesTotal)
        assertEquals(SessionStatus.RECORDING, row.status)
        assertTrue(illegal.isEmpty())
    }

    private companion object {
        const val THREADS = 8
        const val ROUNDS = 25
        const val ATTEMPTS = 40
        const val CHUNKS = 64
    }
}
