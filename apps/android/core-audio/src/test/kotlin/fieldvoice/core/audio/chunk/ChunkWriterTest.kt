@file:OptIn(RecordingAuthority::class)

package fieldvoice.core.audio.chunk

import com.fasterxml.jackson.databind.ObjectMapper
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import fieldvoice.core.audio.RecordingAuthority
import fieldvoice.core.audio.RecordingSession
import fieldvoice.core.audio.fixture.FixtureAudioCapture
import fieldvoice.core.audio.fixture.Injection
import fieldvoice.core.audio.fixture.TestAudio
import fieldvoice.core.audio.flac.FlacDecoder
import fieldvoice.core.audio.flac.FlacEncoderBackend
import fieldvoice.core.audio.flac.FlacStream
import fieldvoice.core.audio.flac.JvmFlacEncoder
import fieldvoice.core.model.FramePos
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.VirtualClock
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.core.model.session.SessionEvent
import fieldvoice.core.security.FileCipher
import fieldvoice.core.security.PlaintextFileCipher
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

private val SID = SessionId("01ARZ3NDEKTSV4RRFFQ69G5FAV")

class ChunkWriterTest {
    @get:Rule val tmp = TemporaryFolder()

    private val audioDir: File by lazy { tmp.newFolder("sessions", SID.value, "audio") }

    private fun encoder(cipher: FileCipher = PlaintextFileCipher, backend: FlacEncoderBackend = JvmFlacEncoder()) =
        ChunkEncoder(SID, audioDir, cipher, backend)

    /** Decodes a chunk file (plaintext cipher) and checks its metadata against the bytes on disk. */
    private fun decodeChecked(c: EncodedChunk, cipher: FileCipher = PlaintextFileCipher): ShortArray {
        val bytes = cipher.openRead(c.file, ChunkFiles.aad(SID, c.file.name)).use { it.readBytes() }
        assertEquals(c.bytes, bytes.size.toLong())
        assertEquals(sha256(bytes), c.sha256Hex)
        assertEquals(ChunkFiles.flacName(c.seq), c.file.name)
        val d = FlacDecoder.decode(bytes)
        assertEquals(c.frames, d.info.totalSamples)
        assertTrue(d.md5Matches)
        assertContentEquals(FlacStream.md5Pcm16(d.pcm16()), d.info.md5)
        return d.pcm16()
    }

    // ---- boundaries ----------------------------------------------------------------------------

    @Test fun `parts close at exactly 480 000 frames, the last one partial, and decode bit-exactly`() {
        val audio = TestAudio.concat(TestAudio.sine(40_000, hz = 300.0), TestAudio.quietNonZero(30_000)) // 70 s
        val w = PcmChunkWriter(SID, audioDir, PlaintextFileCipher)
        assertNull(w.begin(epoch = 2, startFrame = 12_345))
        val parts = mutableListOf<ClosedPart>()
        var i = 0
        var step = 0
        while (i < audio.size) { // uneven writes straddle the boundaries
            val n = minOf(intArrayOf(640, 1_013, 7, 4_096)[step++ % 4], audio.size - i)
            parts += w.write(audio, i, n)
            i += n
        }
        assertEquals(2, parts.size)
        parts += assertNotNull(w.endPart())
        assertNull(w.endPart())

        assertEquals(listOf(1, 2, 3), parts.map { it.seq })
        assertEquals(listOf(480_000L, 480_000L, 160_000L), parts.map { it.frames })
        assertEquals(listOf(12_345L, 492_345L, 972_345L), parts.map { it.startFrame })
        assertTrue(parts.all { it.epoch == 2 && it.file.length() == it.frames * 2 })
        assertEquals("0001.e2.f12345.pcm.part", parts[0].file.name)

        val enc = encoder()
        val chunks = parts.map { enc.encode(it) }
        val decoded = chunks.map { decodeChecked(it) }
        assertContentEquals(audio, TestAudio.concat(*decoded.toTypedArray()))
        chunks.forEach { assertEquals("jvm-fixed", it.encoderId) }

        // Metadata matches the core-model manifest entry and chunk event.
        val e = chunks[2].toManifestEntry()
        assertEquals(3, e.seq); assertEquals("audio/0003.flac", e.file); assertEquals(2, e.epoch)
        assertEquals(972_345L, e.startFrame); assertEquals(160_000L, e.frames)
        assertEquals(chunks[2].file.length(), e.bytes); assertEquals(sha256(chunks[2].file.readBytes()), e.sha256)
        val ev = chunks[2].toEvent()
        assertEquals(listOf(3, 2, 972_345L, 160_000L, e.sha256), listOf(ev.chunkSeq, ev.epoch, ev.startFrame, ev.frames, ev.sha256))
        assertTrue(Regex("^audio/[0-9]{4}\\.flac$").matches(e.file))
        validateEvents(chunks)

        // Parts stay until released.
        assertTrue(parts.all { it.file.exists() })
        parts.forEach(enc::release)
        assertEquals(setOf("0001.flac", "0002.flac", "0003.flac"), audioDir.list()!!.toSet())
    }

    @Test fun `a new epoch or begin closes the part early and seq keeps counting`() {
        val w = PcmChunkWriter(SID, audioDir, PlaintextFileCipher, firstSeq = 7)
        w.begin(0, 100)
        w.write(TestAudio.sine(1_000))
        val p7 = assertNotNull(w.begin(1, 0))
        assertEquals(ClosedPart(7, 0, 100, 16_000, p7.file), p7)
        assertNull(w.begin(1, 0)) // nothing written yet: no empty part
        w.write(TestAudio.sine(500))
        val p8 = assertNotNull(w.endPart())
        assertEquals(ClosedPart(8, 1, 0, 8_000, p8.file), p8)
        assertEquals(9, w.nextSeq)
    }

    @Test fun `parts are synced every 2 s of audio`() {
        val cipher = SegmentedTestCipher(segmentBytes = 1 shl 20)
        val w = PcmChunkWriter(SID, audioDir, cipher, syncEveryFrames = 32_000)
        w.begin(0, 0)
        w.write(TestAudio.sine(1_900))
        assertEquals(0L, w.durableFrames)
        w.write(TestAudio.sine(200))
        assertEquals(33_600L, w.durableFrames)
        w.write(TestAudio.sine(500))
        w.syncDurable()
        assertEquals(41_600L, w.durableFrames)
    }

    // ---- crash safety --------------------------------------------------------------------------

    @Test fun `torn last cipher segment is cut and the part still becomes a valid chunk`() {
        val cipher = SegmentedTestCipher(segmentBytes = 64 * 1024)
        val audio = TestAudio.concat(TestAudio.sine(20_000), TestAudio.quietNonZero(20_000, maxAmplitude = 300)) // 40 s
        val w = PcmChunkWriter(SID, audioDir, cipher)
        w.begin(0, 5_000)
        val closed = mutableListOf<ClosedPart>()
        var i = 0
        val crashAt = TestAudio.frames(37_300)
        while (i < crashAt) {
            val n = minOf(640, crashAt - i)
            closed += w.write(audio, i, n)
            i += n
        }
        assertEquals(1, closed.size) // chunk 1 closed at 30 s but not encoded yet
        val durable = w.durableFrames
        assertTrue(durable in 1 until (crashAt - 480_000).toLong())

        // Process death: the open segment never reaches disk, and a torn write is left at the end.
        (cipher.sinks.last() as SegmentedTestCipher.Sink).crash()
        val part2 = File(audioDir, ChunkFiles.partName(2, 0, 485_000))
        part2.appendBytes(byteArrayOf(0, 0, 0x40, 0, 1, 2, 3))
        File(audioDir, ChunkFiles.tmpName(1)).writeBytes(byteArrayOf(1, 2, 3)) // half-written FLAC

        val recovered = ChunkRecovery.recover(SID, audioDir, cipher)
        assertEquals(listOf(1, 2), recovered.map { it.seq })
        assertEquals(ClosedPart(1, 0, 5_000, 480_000, closed[0].file), recovered[0])
        val r2 = recovered[1]
        assertEquals(485_000L, r2.startFrame)
        assertTrue(r2.frames >= durable, "lost synced audio: ${r2.frames} < $durable")
        assertTrue(r2.frames <= crashAt - 480_000L)
        assertFalse(File(audioDir, ChunkFiles.tmpName(1)).exists())

        val enc = encoder(cipher)
        val chunks = recovered.map { enc.encode(it) }
        assertContentEquals(audio.copyOfRange(0, 480_000), decodeChecked(chunks[0], cipher))
        assertContentEquals(audio.copyOfRange(480_000, 480_000 + r2.frames.toInt()), decodeChecked(chunks[1], cipher))
    }

    @Test fun `plaintext part with a torn sample is trimmed to whole frames`() {
        val w = PcmChunkWriter(SID, audioDir, PlaintextFileCipher)
        val audio = TestAudio.sine(3_000)
        w.begin(0, 0)
        w.write(audio)
        // Crash before close: the file has everything written so far plus half a sample.
        val f = File(audioDir, ChunkFiles.partName(1, 0, 0))
        f.appendBytes(byteArrayOf(0x7F))
        val parts = ChunkRecovery.recover(SID, audioDir, PlaintextFileCipher)
        assertEquals(48_000L, parts.single().frames)
        assertContentEquals(audio, decodeChecked(encoder().encode(parts.single())))
    }

    @Test fun `empty parts are dropped on recovery`() {
        File(audioDir, ChunkFiles.partName(4, 1, 0)).writeBytes(ByteArray(1))
        assertEquals(emptyList(), ChunkRecovery.recover(SID, audioDir, PlaintextFileCipher))
        assertEquals(0, audioDir.list()!!.size)
    }

    // ---- encoder step --------------------------------------------------------------------------

    @Test fun `encoding is idempotent and replaces a bad FLAC`() {
        val w = PcmChunkWriter(SID, audioDir, PlaintextFileCipher)
        w.begin(0, 0)
        w.write(TestAudio.sine(2_000))
        val part = w.endPart()!!
        val enc = encoder()
        val a = enc.encode(part)
        val b = enc.encode(part)
        assertEquals("existing", b.encoderId)
        assertEquals(a.sha256Hex, b.sha256Hex)
        a.file.writeBytes(a.file.readBytes().copyOf(100)) // torn/corrupt FLAC from an earlier run
        val c = enc.encode(part)
        assertEquals("jvm-fixed", c.encoderId)
        assertEquals(a.sha256Hex, c.sha256Hex)
    }

    @Test fun `a backend whose output fails verification falls back to the JVM encoder`() {
        val bad = object : FlacEncoderBackend {
            override val id = "mediacodec"
            override fun encode(pcm: ShortArray, off: Int, len: Int, sampleRate: Int) =
                JvmFlacEncoder().encode(ShortArray(len), 0, len, sampleRate) // wrong samples
        }
        val w = PcmChunkWriter(SID, audioDir, PlaintextFileCipher)
        w.begin(0, 0)
        val audio = TestAudio.sine(1_000)
        w.write(audio)
        val failures = mutableListOf<String>()
        val enc = ChunkEncoder(SID, audioDir, PlaintextFileCipher, bad).apply { onBackendFailure = { s, id, _ -> failures += "$s/$id" } }
        val c = enc.encode(w.endPart()!!)
        assertEquals("jvm-fixed", c.encoderId)
        assertEquals(listOf("1/mediacodec"), failures)
        assertContentEquals(audio, decodeChecked(c))
    }

    // ---- from the ring -------------------------------------------------------------------------

    @Test fun `fixture capture to FLAC chunks across a read-error epoch change`() {
        val clock = VirtualClock()
        val audio = TestAudio.concat(TestAudio.sine(37_000, hz = 523.0), TestAudio.quietNonZero(38_000, maxAmplitude = 900)) // 75 s
        val cap = FixtureAudioCapture(clock, audio, script = listOf(Injection.ReadError(atMs = 40_000, lostMs = 100)))
        cap.start()
        cap.runFor(3_000)
        val s0 = RecordingSession.open(SID, cap.epoch.value!!, cap.ring.writePos(), preRollMs = 500)
        assertEquals(40_000L, s0.keepFrom.value)

        val w = SessionAudioWriter(cap.ring, s0, PcmChunkWriter(SID, audioDir, PlaintextFileCipher))
        val parts = mutableListOf<ClosedPart>()
        var epochStartMedia = -1
        while (!cap.isAtEnd) {
            cap.runFor(1_000)
            val r = w.pump()
            parts += r.closed
            assertEquals(0L, r.lostFrames)
            if (r.stopped == SessionAudioWriter.Stop.EPOCH_ENDED) {
                val e1 = cap.epoch.value!!
                assertEquals(1, e1.index)
                epochStartMedia = cap.mediaFrame - cap.ring.writePos().value.toInt()
                parts += listOfNotNull(w.continueWith(RecordingSession.open(SID, e1, FramePos(0), preRollMs = 0)))
                parts += w.pump().closed
            }
        }
        val end = w.finish(cap.ring.writePos().value)
        parts += end.closed
        cap.stop()

        assertEquals(TestAudio.frames(40_100), epochStartMedia)
        assertEquals(listOf(1, 2, 3, 4), parts.map { it.seq })
        assertEquals(listOf(0, 0, 1, 1), parts.map { it.epoch })
        assertEquals(listOf(40_000L, 520_000L, 0L, 480_000L), parts.map { it.startFrame })
        assertEquals(listOf(480_000L, 120_000L, 480_000L, 78_400L), parts.map { it.frames })

        val enc = encoder()
        val chunks = parts.map { enc.encode(it) }
        val media = listOf(40_000, 520_000, epochStartMedia, epochStartMedia + 480_000)
        chunks.forEachIndexed { k, c ->
            val from = media[k]
            assertContentEquals(audio.copyOfRange(from, from + c.frames.toInt()), decodeChecked(c), "chunk ${c.seq}")
        }
        validateEvents(chunks)
    }

    @Test fun `an overrun closes the part and reports the lost frames`() {
        val clock = VirtualClock()
        val audio = TestAudio.sine(6_000)
        val cap = FixtureAudioCapture(clock, audio, ringCapacityFrames = 1 shl 14) // ~1 s ring
        cap.start()
        val s = RecordingSession.open(SID, cap.epoch.value!!, FramePos(0), preRollMs = 0)
        val w = SessionAudioWriter(cap.ring, s, PcmChunkWriter(SID, audioDir, PlaintextFileCipher))
        cap.runFor(500)
        val first = w.pump()
        assertEquals(cap.ring.writePos().value, first.framesWritten)
        cap.runFor(2_000) // writer stalls longer than the ring holds
        val r = w.pump()
        assertTrue(r.lostFrames > 0)
        val p1 = r.closed.single()
        assertEquals(first.framesWritten, p1.frames)
        while (!cap.isAtEnd) {
            cap.runFor(200)
            assertEquals(emptyList(), w.pump().closed)
        }
        val last = w.finish().closed.single()
        assertEquals(first.framesWritten + r.lostFrames, last.startFrame)
        assertEquals(audio.size.toLong(), last.startFrame + last.frames)
        val enc = encoder()
        assertContentEquals(audio.copyOfRange(last.startFrame.toInt(), audio.size), decodeChecked(enc.encode(last)))
    }

    @Test fun `revoking the session stops the writer and closes the part`() {
        val clock = VirtualClock()
        val cap = FixtureAudioCapture(clock, TestAudio.sine(3_000))
        cap.start()
        val s = RecordingSession.open(SID, cap.epoch.value!!, FramePos(0), preRollMs = 0)
        val w = SessionAudioWriter(cap.ring, s, PcmChunkWriter(SID, audioDir, PlaintextFileCipher))
        cap.runFor(1_000)
        w.pump()
        s.revoke()
        val r = w.pump()
        assertEquals(SessionAudioWriter.Stop.REVOKED, r.stopped)
        assertEquals(16_000L, r.closed.single().frames)
        assertEquals(SessionAudioWriter.Stop.REVOKED, w.pump().stopped)
    }

    // ---- helpers -------------------------------------------------------------------------------

    private fun validateEvents(chunks: List<EncodedChunk>) {
        val dir = File(System.getProperty("fieldvoice.schemasDir") ?: error("fieldvoice.schemasDir not set"))
        val schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
            .getSchema(File(dir, "session-event.schema.json").readText())
        chunks.forEachIndexed { k, c ->
            val line = FieldVoiceJson.encodeToString(SessionEvent.serializer(), SessionEvent(k.toLong(), 1_000L + k, 1, c.toEvent()))
            val errors = schema.validate(ObjectMapper().readTree(line))
            if (errors.isNotEmpty()) fail("invalid: $errors\n$line")
            assertTrue(line.contains("\"chunk_seq\":${c.seq}"), line)
        }
    }

    private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}
