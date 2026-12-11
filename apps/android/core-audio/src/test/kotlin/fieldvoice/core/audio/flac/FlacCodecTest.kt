package fieldvoice.core.audio.flac

import fieldvoice.core.audio.fixture.TestAudio
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FlacCodecTest {
    private val enc = JvmFlacEncoder()

    private fun roundTrip(pcm: ShortArray, encoder: JvmFlacEncoder = enc): DecodedFlac {
        val bytes = encoder.encode(pcm)
        assertNull(FlacSelfTest.verify(bytes, pcm, 0, pcm.size))
        val d = FlacDecoder.decode(bytes)
        assertContentEquals(pcm, d.pcm16())
        return d
    }

    @Test fun `bit-exact round trip of varied signals`() {
        val rnd = Random(42)
        val signals = listOf(
            TestAudio.sine(3_000),
            TestAudio.zeros(1_000),
            TestAudio.quietNonZero(2_000),
            TestAudio.counting(1_500, from = -20_000),
            ShortArray(20_000) { rnd.nextInt(-32768, 32768).toShort() }, // white noise → verbatim
            ShortArray(9_000) { if (it % 2 == 0) Short.MAX_VALUE else Short.MIN_VALUE }, // worst case for fixed predictors
            FlacSelfTest.signal(),
        )
        for (s in signals) roundTrip(s)
    }

    @Test fun `odd lengths and tiny streams`() {
        for (n in listOf(0, 1, 2, 3, 4, 5, 15, 16, 17, 255, 256, 257, 4095, 4096, 4097, 8192 + 13)) {
            val pcm = ShortArray(n) { (it * 37 % 1000 - 500).toShort() }
            val d = roundTrip(pcm)
            assertEquals(n.toLong(), d.info.totalSamples)
            assertEquals((n + 4095) / 4096, d.frames.size)
        }
    }

    @Test fun `other block sizes round trip`() {
        val pcm = FlacSelfTest.signal()
        for (bs in listOf(16, 192, 576, 1152, 1000, 4608, 65535)) roundTrip(pcm, JvmFlacEncoder(blockSize = bs))
    }

    @Test fun `STREAMINFO carries total samples, block sizes, frame sizes and the MD5 of the PCM`() {
        val pcm = TestAudio.sine(5_000) // 80 000 frames → 19 full blocks + 2 176
        val bytes = enc.encode(pcm)
        assertContentEquals(FlacStream.MAGIC, bytes.copyOfRange(0, 4))
        assertEquals(0x80, bytes[4].toInt() and 0xFF) // last block, STREAMINFO
        val d = FlacDecoder.decode(bytes)
        val i = d.info
        assertEquals(80_000L, i.totalSamples)
        assertEquals(16_000, i.sampleRate)
        assertEquals(1, i.channels)
        assertEquals(16, i.bitsPerSample)
        assertEquals(4096, i.minBlockSize)
        assertEquals(4096, i.maxBlockSize)
        assertEquals(d.frames.minOf { it.bytes }, i.minFrameSize)
        assertEquals(d.frames.maxOf { it.bytes }, i.maxFrameSize)
        assertEquals(2_176, d.frames.last().blockSize)
        // MD5 computed independently of FlacStream.md5Pcm16.
        val le = ByteArray(pcm.size * 2).also { b -> pcm.forEachIndexed { k, s -> b[2 * k] = s.toByte(); b[2 * k + 1] = (s.toInt() shr 8).toByte() } }
        assertContentEquals(MessageDigest.getInstance("MD5").digest(le), i.md5)
        assertTrue(d.md5Matches)
    }

    @Test fun `compresses speech-like audio`() {
        val pcm = TestAudio.sine(30_000, hz = 220.0, amplitude = 4_000)
        assertTrue(enc.encode(pcm).size < pcm.size * 2 / 3)
    }

    @Test fun `decoder rejects corruption`() {
        val bytes = enc.encode(TestAudio.sine(1_000))
        val bad = bytes.copyOf().also { it[it.size / 2] = (it[it.size / 2].toInt() xor 0x10).toByte() }
        assertFailsWith<FlacFormatException> { FlacDecoder.decode(bad) }
        assertFailsWith<FlacFormatException> { FlacDecoder.decode(bytes.copyOf(bytes.size - 3)) }
        assertFailsWith<FlacFormatException> { FlacDecoder.decode(byteArrayOf(1, 2, 3, 4)) }
    }

    @Test fun `self-test passes for the JVM encoder and fails for a broken one`() {
        val ok = FlacSelfTest.run(enc)
        assertTrue(ok.passed, ok.toLogString())
        assertTrue(ok.toLogString().startsWith("flac_self_test backend=jvm-fixed passed=true"))

        val broken = object : FlacEncoderBackend {
            override val id = "broken"
            override fun encode(pcm: ShortArray, off: Int, len: Int, sampleRate: Int): ByteArray {
                val copy = pcm.copyOfRange(off, off + len).also { it[it.size / 2] = (it[it.size / 2] + 1).toShort() }
                return enc.encode(copy, 0, copy.size, sampleRate)
            }
        }
        val bad = FlacSelfTest.run(broken)
        assertTrue(!bad.passed && bad.failure!!.contains("MD5"), bad.toLogString())

        val throwing = object : FlacEncoderBackend {
            override val id = "mediacodec"
            override fun encode(pcm: ShortArray, off: Int, len: Int, sampleRate: Int): ByteArray = error("no codec")
        }
        val (chosen, results) = FlacSelfTest.choose(listOf(throwing, broken), enc)
        assertEquals("jvm-fixed", chosen.id)
        assertEquals(listOf(false, false, true), results.map { it.passed })
    }

    /**
     * `libflac-l8.flac` = `flac 1.5.0 -8` of [lpcFixturePcm] (LPC subframes, VORBIS_COMMENT and
     * PADDING blocks), so the LPC path MediaCodec output needs is covered without the tool.
     */
    @Test fun `decodes libFLAC level 8 output (LPC) bit-exactly with its MD5`() {
        val bytes = javaClass.getResourceAsStream("/flac/libflac-l8.flac")!!.use { it.readBytes() }
        val d = FlacDecoder.decode(bytes)
        assertContentEquals(lpcFixturePcm(), d.pcm16())
        assertTrue(d.md5Matches)
        assertContentEquals(FlacStream.md5Pcm16(lpcFixturePcm()), d.info.md5)
    }

    private fun lpcFixturePcm() = ShortArray(20_000) { i ->
        val tri = Math.abs((i * 37) % 4000 - 2000) * 8 - 8000
        val noise = ((i * 1103515245L + 12345L) shr 16) % 64
        (tri + noise).toInt().toShort()
    }

    /** Cross-check with the reference decoder when it is installed (dev machines); CI skips. */
    @Test fun `reference flac tool decodes our output bit-exactly`() {
        val flac = listOf("/opt/homebrew/bin/flac", "/usr/local/bin/flac", "/usr/bin/flac").map(::File).firstOrNull { it.canExecute() }
        assumeTrue("flac CLI not installed", flac != null)
        val dir = kotlin.io.path.createTempDirectory("flac-xcheck").toFile()
        try {
            val pcm = TestAudio.concat(FlacSelfTest.signal(), TestAudio.sine(2_000), ShortArray(4_100) { (it * 7).toShort() })
            val f = File(dir, "a.flac").apply { writeBytes(enc.encode(pcm)) }
            val raw = File(dir, "a.raw")
            val p = ProcessBuilder(flac!!.path, "-s", "-d", "--force-raw-format", "--endian=little", "--sign=signed", "-o", raw.path, f.path)
                .redirectErrorStream(true).start()
            assertTrue(p.waitFor(30, TimeUnit.SECONDS))
            assertEquals(0, p.exitValue(), p.inputStream.bufferedReader().readText())
            val b = raw.readBytes()
            val decoded = ShortArray(b.size / 2) { ((b[2 * it].toInt() and 0xFF) or (b[2 * it + 1].toInt() shl 8)).toShort() }
            assertContentEquals(pcm, decoded)
        } finally {
            dir.deleteRecursively()
        }
    }
}
