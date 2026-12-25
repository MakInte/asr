package fieldvoice.core.model

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UlidTest {
    private val schemaPattern = Regex("^[0-9A-HJKMNP-TV-Z]{26}$")

    @Test fun `ids match the schema pattern and encode the time`() {
        val clock = VirtualClock(wallMs = 1_765_432_100_123L)
        val gen = UlidGenerator(clock, Random(1))
        repeat(1000) {
            val id = gen.next()
            assertTrue(schemaPattern.matches(id), id)
            assertTrue(Ulid.isValid(id))
            assertEquals(clock.wallMillis(), Ulid.timeMs(id))
            clock.advanceMillis(1)
        }
    }

    @Test fun `known encoding`() {
        assertEquals("00000000000000000000000000", Ulid.encode(0, 0, 0))
        assertEquals("7" + "Z".repeat(25), Ulid.encode(Ulid.MAX_TIME_MS, 0xFFFF, -1L))
        assertEquals("01JF3Z8Q4K", Ulid.encode(Ulid.timeMs("01JF3Z8Q4K7M2N5P8R1S3T6V9W"), 0, 0).take(10))
        assertEquals("0000000001" + "0".repeat(15) + "1", Ulid.encode(1, 0, 1))
        assertEquals("0".repeat(13) + "G" + "0".repeat(12), Ulid.encode(0, 1, 0)) // bit 64 of the random part
    }

    @Test fun `ids sort by time across milliseconds`() {
        val clock = VirtualClock()
        val gen = UlidGenerator(clock, Random(2))
        val step = Random(20)
        val ids = (0 until 500).map { gen.next().also { clock.advanceMillis(step.nextLong(0, 3)) } }
        assertEquals(ids.sorted(), ids)
        assertEquals(ids.size, ids.toSet().size)
    }

    @Test fun `monotonic within the same millisecond`() {
        val clock = VirtualClock()
        val gen = UlidGenerator(clock, Random(3))
        val ids = List(10_000) { gen.next() }
        assertEquals(ids.sorted(), ids)
        assertEquals(ids.size, ids.toSet().size)
        assertTrue(ids.all { Ulid.timeMs(it) == clock.wallMillis() })
    }

    @Test fun `monotonic when the wall clock steps back`() {
        val clock = VirtualClock()
        val gen = UlidGenerator(clock, Random(4))
        val a = gen.next()
        clock.jumpWall(-60_000)
        val b = gen.next()
        assertTrue(b > a)
        assertEquals(Ulid.timeMs(a), Ulid.timeMs(b))
    }

    @Test fun `randomness overflow carries into the time`() {
        // A random source that always returns the maximum puts the first id at all-ones randomness.
        val maxRandom = object : Random() {
            override fun nextBits(bitCount: Int) = -1 ushr (32 - bitCount)
            override fun nextInt(until: Int) = until - 1
            override fun nextLong() = -1L
        }
        val gen = UlidGenerator({ 1_000L }, maxRandom)
        val a = gen.next()
        val b = gen.next()
        assertTrue(a.endsWith("Z".repeat(16)))
        assertTrue(b > a)
        assertEquals(1_001L, Ulid.timeMs(b))
    }

    @Test fun `id value classes validate`() {
        val gen = UlidGenerator(VirtualClock(), Random(5))
        assertTrue(Ulid.isValid(gen.session().value))
        assertTrue(Ulid.isValid(gen.shift().value))
        assertTrue(Ulid.isValid(gen.revision().value))
        assertFailsWith<IllegalArgumentException> { SessionId("01JF3Z8Q4K7M2N5P8R1S3T6V9I") } // I is not Crockford
        assertFailsWith<IllegalArgumentException> { ShiftId("short") }
        assertFailsWith<IllegalArgumentException> { RevisionId("81JF3Z8Q4K7M2N5P8R1S3T6V9W") } // > 128 bits
        assertFalse(Ulid.isValid("01jf3z8q4k7m2n5p8r1s3t6v9w"))
        assertEquals("srv-42", ReportId("srv-42").value)
    }
}
