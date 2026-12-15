package fieldvoice.storage

import fieldvoice.core.model.SessionId
import fieldvoice.core.model.ShiftId
import fieldvoice.core.model.session.AnchorReason
import fieldvoice.core.model.session.EventBody
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.core.model.session.LocationProvider
import fieldvoice.core.model.session.SessionEvent
import fieldvoice.core.security.PlaintextFileCipher
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EventLogTest {
    @get:Rule val tmp = TemporaryFolder()

    private val loc = EventBody.Location(41.0, -87.0, LocationProvider.FUSED, accM = 4.0)
    private val anchor = EventBody.ClockAnchor(1_765_390_000_000L, "America/Chicago", AnchorReason.PERIODIC)

    private fun lines(f: File) = f.readText().split('\n').dropLast(1)

    @Test fun `seq starts at 0, strictly increases, and every line validates`() {
        val store = SessionFileStore(tmp.root, PlaintextFileCipher)
        store.create(sampleOpen())
        store.openEventLog(SessionId(SID)).use { log ->
            repeat(50) { i -> log.append(1_000L + i, 7, if (i % 2 == 0) loc else anchor, tUtcMs = 1_765_390_000_000L + i) }
            assertEquals(50, log.nextSeq)
        }
        val ls = lines(store.dir(SessionId(SID)).events)
        assertEquals((0L until 50L).toList(), ls.map { FieldVoiceJson.decodeFromString(SessionEvent.serializer(), it).seq })
        ls.forEach { Schemas.assertValid("session-event", it) }
    }

    @Test fun `a torn last line is dropped on reopen and seq continues after the last whole line`() {
        val store = SessionFileStore(tmp.root, PlaintextFileCipher)
        val id = SessionId(SID)
        store.create(sampleOpen())
        store.openEventLog(id).use { log -> repeat(5) { log.append(1_000L + it, 7, loc) } }
        val f = store.dir(id).events
        val whole = f.readBytes()
        val torn = """{"v":1,"seq":5,"t_mono_ns":10""".toByteArray()
        f.appendBytes(torn) // crash mid-line

        store.openEventLog(id).use { log ->
            assertEquals(5, log.recovery.keptLines)
            assertEquals(torn.size.toLong(), log.recovery.droppedBytes)
            assertEquals(5, log.nextSeq)
            assertEquals(whole.toList(), f.readBytes().toList(), "recovered file = the whole lines")
            log.append(2_000L, 7, anchor)
        }
        val ls = lines(f)
        assertEquals(6, ls.size)
        assertEquals(5L, FieldVoiceJson.decodeFromString(SessionEvent.serializer(), ls.last()).seq)
        ls.forEach { Schemas.assertValid("session-event", it) }
        assertTrue(f.parentFile.listFiles()!!.none { it.name.endsWith(".tmp") })
    }

    @Test fun `a complete but garbled or non-increasing last line is dropped too`() {
        val store = SessionFileStore(tmp.root, PlaintextFileCipher)
        val id = SessionId(SID)
        store.create(sampleOpen())
        store.openEventLog(id).use { log -> repeat(3) { log.append(1_000L + it, 7, loc) } }
        val f = store.dir(id).events
        val dup = lines(f)[1]
        f.appendText(dup + "\n")
        store.openEventLog(id).use { assertEquals(3, it.nextSeq) }
        f.appendText("\u0000\u0000garbage\n")
        store.openEventLog(id).use { assertEquals(3, it.nextSeq); assertEquals(3, it.index.lines) }
    }

    @Test fun `state-class events are fsynced at once, others at most every 2 s`() {
        val cipher = CountingCipher()
        var now = 0L
        val store = SessionFileStore(tmp.root, cipher, nanoTime = { now })
        val log = store.openShiftLog(ShiftId(SHIFT))
        val base = cipher.syncs
        log.append(1, 7, loc)
        log.append(2, 7, loc)
        assertEquals(base, cipher.syncs)
        log.append(3, 7, EventBody.State("idle", "recording"))
        assertEquals(base + 1, cipher.syncs)
        now += 1_999_999_999L
        log.append(4, 7, loc)
        assertEquals(base + 1, cipher.syncs)
        now += 1
        log.append(5, 7, loc)
        assertEquals(base + 2, cipher.syncs)
        log.flush(durable = true) // nothing new since
        assertEquals(base + 2, cipher.syncs)
        log.append(6, 7, loc)
        log.flush(durable = true)
        assertEquals(base + 3, cipher.syncs)
        log.close()
        log.close()
        assertFailsWith<IllegalStateException> { log.append(7, 7, loc) }
        assertEquals("fv1|shift|$SHIFT|events.jsonl", cipher.aads["$SHIFT.jsonl"])
    }

    @Test fun `the router tees into the session log only while one is attached`() {
        val store = SessionFileStore(tmp.root, PlaintextFileCipher)
        store.create(sampleOpen())
        val shift = store.openShiftLog(ShiftId(SHIFT))
        val router = EventRouter(shift)
        router.emit(1, 7, anchor)
        val session = store.openEventLog(SessionId(SID))
        assertNull(router.attachSession(session))
        router.emit(2, 7, loc)
        router.emit(3, 7, EventBody.State("recording", "idle"))
        assertEquals(session, router.detachSession())
        router.emit(4, 7, anchor)
        shift.close()
        session.close()
        assertEquals(4, lines(File(store.shiftsDir, "$SHIFT.jsonl")).size)
        val s = store.readEvents(SessionId(SID))
        assertEquals(listOf(0L, 1L), s.map { it.seq }, "each log numbers its own lines")
        assertEquals(listOf(2L, 3L), s.map { it.tMonoNs })
    }

    @Test fun `the live copy holds exactly the file's lines, up to its cap`() {
        val store = SessionFileStore(tmp.root, PlaintextFileCipher)
        store.create(sampleOpen())
        val id = SessionId(SID)
        val live = LiveEventCopy(store.openEventLog(id))
        live.append(1, 7, EventBody.State("recording", "idle"))
        live.append(2, 7, loc, tUtcMs = 1_765_390_000_000L)
        val snap = live.snapshot()
        live.close()
        assertEquals(store.dir(id).events.readText(), String(snap), "same bytes as the log (T3.6 partial upload)")

        store.create(sampleOpen(sid = "01JF3Z8Q4K7M2N5P8R1S3T6V9X"))
        val small = LiveEventCopy(store.openEventLog(SessionId("01JF3Z8Q4K7M2N5P8R1S3T6V9X")), maxBytes = snap.size - 1)
        small.append(1, 7, EventBody.State("recording", "idle"))
        small.append(2, 7, loc, tUtcMs = 1_765_390_000_000L)
        assertEquals(1, String(small.snapshot()).count { it == '\n' }, "past the cap: whole lines from the start")
        assertEquals(2, small.nextSeq)
        small.close()
    }

    @Test fun `concurrent appends keep seq unique and increasing in file order`() {
        val store = SessionFileStore(tmp.root, PlaintextFileCipher)
        val log = store.openShiftLog(ShiftId(SHIFT))
        val go = CountDownLatch(1)
        val threads = (0 until 4).map { t -> thread { go.await(); repeat(500) { log.append(t * 1000L + it, 7, loc) } } }
        go.countDown()
        threads.forEach { it.join() }
        log.close()
        val seqs = lines(File(store.shiftsDir, "$SHIFT.jsonl")).map { FieldVoiceJson.decodeFromString(SessionEvent.serializer(), it).seq }
        assertEquals((0L until 2000L).toList(), seqs)
    }

    @Test fun `open json is written once, atomically, and immutable`() {
        val cipher = CountingCipher()
        val store = SessionFileStore(tmp.root, cipher)
        val d = store.create(sampleOpen())
        Schemas.assertValid("session-open", d.open.readText())
        assertTrue(d.audio.isDirectory)
        assertEquals("fv1|$SID|open.json", cipher.aads["open.json"])
        assertEquals(sampleOpen(), store.readOpen(d.id))
        store.create(sampleOpen()) // same body: fine
        assertFailsWith<IllegalStateException> { store.create(sampleOpen().copy(userId = "someone_else")) }
        assertEquals(listOf(d.id), store.list())
    }
}
