@file:OptIn(RecordingAuthority::class)

package fieldvoice.core.audio

import fieldvoice.core.model.AudioEpoch
import fieldvoice.core.model.FramePos
import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.SessionId
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Counter pattern: the sample at frame p is p truncated to 16 bits. */
private fun pattern(p: Long): Short = p.toShort()

private val EPOCH0 = AudioEpoch(0, MonoNanos(1_000), bootCount = 3)
private val EPOCH1 = AudioEpoch(1, MonoNanos(9_000), bootCount = 3)
private val SID = SessionId("01ARZ3NDEKTSV4RRFFQ69G5FAV")

private fun PcmRing.writeCounting(frames: Int, chunk: Int = 300) {
    var left = frames
    val buf = ShortArray(chunk)
    while (left > 0) {
        val n = minOf(chunk, left)
        val base = writePos().value
        for (i in 0 until n) buf[i] = pattern(base + i)
        write(buf, 0, n)
        left -= n
    }
}

private fun assertCounting(buf: ShortArray, n: Int, from: Long) {
    for (i in 0 until n) assertEquals(pattern(from + i), buf[i], "frame ${from + i}")
}

class PcmRingTest {

    @Test fun `default ring is 8_19 s of 16 kHz mono, a power of two`() {
        val ring = PcmRing(EPOCH0)
        assertEquals(131_072, ring.capacityFrames)
        assertEquals(8.192, ring.capacityFrames / PcmRing.SAMPLE_RATE.toDouble())
        assertFailsWith<IllegalArgumentException> { PcmRing(EPOCH0, capacityFrames = 3000) }
    }

    @Test fun `reads across the wrap boundary keep the sample sequence`() {
        val ring = PcmRing(EPOCH0, capacityFrames = 1024)
        val c = ring.openAnalysisCursor("kws")
        val buf = ShortArray(77)
        var read = 0L
        repeat(40) {
            ring.writeCounting(250, chunk = 130) // chunks straddle the end of storage
            while (true) {
                val n = c.read(buf)
                assertTrue(n >= 0, "unexpected code $n")
                if (n == 0) break
                assertCounting(buf, n, read)
                read += n
            }
        }
        assertEquals(10_000L, read)
        assertEquals(FramePos(10_000), c.position)
        assertEquals(FramePos(10_000 - 1024), ring.oldest())
        assertEquals(0L, c.totalLostFrames)
    }

    @Test fun `a reader that falls behind learns how many frames it lost and resumes on valid audio`() {
        val ring = PcmRing(EPOCH0, capacityFrames = 1024)
        val c = ring.openAnalysisCursor("vad")
        ring.writeCounting(3000)
        val buf = ShortArray(256)
        assertEquals(PcmRing.OVERRUN, c.read(buf))
        val expectedJump = 3000L - 1024 + 1024 / 16
        assertEquals(expectedJump, c.lastLostFrames)
        assertEquals(FramePos(expectedJump), c.position)
        val n = c.read(buf)
        assertEquals(256, n)
        assertCounting(buf, n, expectedJump)
        // Further overruns accumulate.
        ring.writeCounting(5000)
        assertEquals(PcmRing.OVERRUN, c.read(buf))
        assertEquals(expectedJump + (8000 - 1024 + 64 - (expectedJump + 256)), c.totalLostFrames)
    }

    @Test fun `a new epoch restarts positions, ends old cursors and zeroes old samples`() {
        val ring = PcmRing(EPOCH0, capacityFrames = 1024)
        val old = ring.openAnalysisCursor("kws", FramePos(0))
        ring.writeCounting(500)
        ring.startEpoch(EPOCH1)
        assertEquals(EPOCH1, ring.epoch)
        assertEquals(FramePos(0), ring.writePos())
        assertEquals(PcmRing.EPOCH_ENDED, old.read(ShortArray(10)))
        assertEquals(0L, old.available())
        assertFalse(old.awaitAvailable(1, timeoutMs = 50))

        val fresh = ring.openAnalysisCursor("kws", FramePos(0))
        assertEquals(EPOCH1, fresh.epoch)
        assertEquals(0, fresh.read(ShortArray(10)))
        ring.writeCounting(10)
        val buf = ShortArray(10)
        assertEquals(10, fresh.read(buf))
        assertCounting(buf, 10, 0)
    }

    @Test fun `pre-roll is capped at a compiled 2 s and defaults to 0_5 s`() {
        assertEquals(2_000, PreRoll.MAX_PRE_ROLL_MS)
        assertEquals(500, PreRoll.DEFAULT_PRE_ROLL_MS)
        assertEquals(8_000, PreRoll.frames(PreRoll.DEFAULT_PRE_ROLL_MS))
        assertEquals(32_000, PreRoll.frames(2_000))
        assertEquals(32_000, PreRoll.frames(60_000), "above the cap is clamped")
        assertEquals(32_000, PreRoll.frames(Int.MAX_VALUE))
        assertEquals(0, PreRoll.frames(-5))

        val start = FramePos(100_000)
        assertEquals(FramePos(100_000 - 8_000), RecordingSession.open(SID, EPOCH0, start).keepFrom)
        assertEquals(FramePos(100_000 - 32_000), RecordingSession.open(SID, EPOCH0, start, preRollMs = 10_000).keepFrom)
        assertEquals(FramePos(0), RecordingSession.open(SID, EPOCH0, FramePos(1_000), preRollMs = 2_000).keepFrom)
    }

    @Test fun `a keep cursor never reaches further back than the clamped pre-roll`() {
        val ring = PcmRing(EPOCH0)
        ring.writeCounting(100_000, chunk = 640)
        val session = RecordingSession.open(SID, EPOCH0, FramePos(90_000), preRollMs = 9_999)
        val keep = ring.openKeepCursor(session)
        assertTrue(keep.isKeep)
        assertEquals(FramePos(90_000 - 32_000), keep.position)
        val buf = ShortArray(50_000)
        val n = keep.read(buf)
        assertEquals(100_000 - 58_000, n)
        assertCounting(buf, n, 58_000)
    }

    @Test fun `keep cursors need a live session in the ring's epoch`() {
        val ring = PcmRing(EPOCH0, capacityFrames = 1024)
        ring.writeCounting(5_000)
        val session = RecordingSession.open(SID, EPOCH0, FramePos(4_900))
        // The pre-roll start (frame 0) is gone: the keeper is told, not silently given less.
        val keep = ring.openKeepCursor(session)
        assertEquals(PcmRing.OVERRUN, keep.read(ShortArray(10)))
        assertTrue(keep.lastLostFrames > 0)

        session.revoke()
        assertEquals(PcmRing.REVOKED, keep.read(ShortArray(10)))
        assertFailsWith<IllegalStateException> { ring.openKeepCursor(session) }

        val otherEpoch = RecordingSession.open(SID, EPOCH1, FramePos(0))
        assertFailsWith<IllegalArgumentException> { ring.openKeepCursor(otherEpoch) }
    }

    @Test fun `the capability can only be minted through the opted-in factory`() {
        assertTrue(RecordingSession::class.java.declaredConstructors.filter { !it.isSynthetic }.all { java.lang.reflect.Modifier.isPrivate(it.modifiers) })
        // The ring itself has no positional read: audio leaves only through cursors.
        val sampleOut = PcmRing::class.java.methods.filter { m -> !m.isSynthetic && !m.name.endsWith("\$default") && m.parameterTypes.any { it == ShortArray::class.java } }
        assertEquals(listOf("write"), sampleOut.map { it.name }.distinct())
    }

    @Test fun `toString never shows samples`() {
        val ring = PcmRing(EPOCH0, capacityFrames = 1024)
        ring.write(ShortArray(1024) { 12_345 })
        val session = RecordingSession.open(SID, EPOCH0, FramePos(1000))
        val texts = listOf(ring, ring.openAnalysisCursor("kws"), ring.openKeepCursor(session), session).map { it.toString() }
        texts.forEach { assertFalse("12345" in it, it); assertTrue(it.length < 200, it) }
    }

    @Test fun `concurrent writer and readers see continuous samples or an explicit overrun`() {
        val ring = PcmRing(EPOCH0)
        // Phase 1 writes as fast as the CPU allows (torn reads would show up here); phase 2 writes at
        // 200x real time so the fast readers keep up and verify long continuous stretches.
        val burst = 2_000_000L
        val total = burst + 4_000_000L
        val pacedFramesPerSec = 200L * PcmRing.SAMPLE_RATE
        val block = 640
        val errors = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val done = java.util.concurrent.atomic.AtomicBoolean(false)

        class Reader(val label: String, val chunk: Int, val stallEvery: Int) : Thread(label) {
            var read = 0L; var lost = 0L; var overruns = 0
            override fun run() {
                val c = ring.openAnalysisCursor(label, FramePos(0))
                val buf = ShortArray(chunk)
                var reads = 0
                while (true) {
                    val from = c.position.value
                    val n = c.read(buf)
                    when {
                        n > 0 -> {
                            for (i in 0 until n) if (buf[i] != pattern(from + i)) {
                                errors += "$label frame ${from + i}: ${buf[i]} != ${pattern(from + i)}"; return
                            }
                            read += n
                            if (stallEvery > 0 && ++reads % stallEvery == 0) sleep(if (chunk == 4096) 20L else 2L)
                        }
                        n == PcmRing.OVERRUN -> { overruns++; lost += c.lastLostFrames }
                        n == 0 -> if (done.get() && c.available() == 0L) break else c.awaitAvailable(1, 5)
                        else -> { errors += "$label code $n"; return }
                    }
                }
                if (read + lost != total) errors += "$label read $read + lost $lost != $total"
                if (lost != c.totalLostFrames) errors += "$label lost bookkeeping"
            }
        }

        val readers = listOf(Reader("kws", 640, 0), Reader("vad", 512, 0), Reader("slow", 4096, 1), Reader("tiny", 97, 50))
        readers.forEach { it.start() }
        val writer = Thread {
            val buf = ShortArray(block)
            var p = 0L
            var pacedFrom = 0L
            while (p < total) {
                if (p == burst) pacedFrom = System.nanoTime()
                if (p > burst) {
                    val due = pacedFrom + (p - burst) * 1_000_000_000L / pacedFramesPerSec
                    while (System.nanoTime() < due) Thread.onSpinWait()
                }
                for (i in 0 until block) buf[i] = pattern(p + i)
                ring.write(buf, 0, block)
                p += block
            }
            done.set(true)
        }
        writer.start()
        writer.join(120_000)
        readers.forEach { it.join(120_000) }
        assertTrue(errors.isEmpty(), errors.take(5).joinToString("\n"))
        assertEquals(FramePos(total), ring.writePos())
        assertTrue(readers.first { it.label == "slow" }.overruns > 0, "slow reader should have been lapped")
        // The paced phase is easy to keep up with: the fast readers must have checked most of it.
        readers.filter { it.label in setOf("kws", "vad") }.forEach { r ->
            assertTrue(r.read > total - burst, "${r.label} verified only ${r.read} frames")
        }
    }

    @Test fun `awaitAvailable wakes when the writer publishes`() {
        val ring = PcmRing(EPOCH0, capacityFrames = 1024)
        val c = ring.openAnalysisCursor("kws")
        val t = Thread { Thread.sleep(20); ring.writeCounting(640, chunk = 640) }
        t.start()
        assertTrue(c.awaitAvailable(640, timeoutMs = 5_000))
        t.join()
        assertFalse(c.awaitAvailable(641, timeoutMs = 10))
    }
}
