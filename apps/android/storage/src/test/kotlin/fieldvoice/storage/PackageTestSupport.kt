package fieldvoice.storage

import com.fasterxml.jackson.databind.ObjectMapper
import com.networknt.schema.JsonSchema
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.session.AudioSource
import fieldvoice.core.model.session.SessionAudioFinalizer
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.core.model.session.SessionOpen
import fieldvoice.core.model.session.SessionPurpose
import fieldvoice.core.model.session.Trigger
import fieldvoice.core.security.AppendSink
import fieldvoice.core.security.FileCipher
import fieldvoice.core.security.PlaintextFileCipher
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import kotlin.test.assertEquals
import kotlin.test.fail

const val SID = "01JF3Z8Q4K7M2N5P8R1S3T6V9W"
const val SHIFT = "01JF3Y0A1B2C3D4E5F6G7H8J9K"

object Schemas {
    private val dir = File(System.getProperty("fieldvoice.schemasDir") ?: error("fieldvoice.schemasDir not set"))
    private val factory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
    private val mapper = ObjectMapper()
    private val cache = HashMap<String, JsonSchema>()

    private fun schema(name: String) = cache.getOrPut(name) { factory.getSchema(File(dir, "$name.schema.json").readText()) }

    fun assertValid(name: String, json: String) {
        val errors = schema(name).validate(mapper.readTree(json))
        if (errors.isNotEmpty()) fail("$name invalid: $errors\n$json")
    }

    /**
     * Checks a sealed package on disk (plaintext cipher): every file validates against its schema, the
     * open body equals the manifest's start-time fields, seq strictly increases, and every manifest
     * ref matches the bytes on disk. Returns the manifest.
     */
    fun assertValidPackage(root: File): SessionManifest {
        val manifestText = File(root, "manifest.json").readText()
        assertValid("session-manifest", manifestText)
        val openText = File(root, "open.json").readText()
        assertValid("session-open", openText)
        val m = fieldvoice.core.model.session.FieldVoiceJson.decodeFromString(SessionManifest.serializer(), manifestText)
        val open = fieldvoice.core.model.session.FieldVoiceJson.decodeFromString(SessionOpen.serializer(), openText)
        assertEquals(open.start, m.start)
        assertEquals(open.shiftId, m.shiftId)
        assertEquals(open.device, m.device)
        assertEquals(open.tool, m.tool)

        val lines = File(root, "events.jsonl").readText().split('\n')
        assertEquals("", lines.last(), "events.jsonl ends with a newline")
        var last = -1L
        lines.dropLast(1).forEach { line ->
            assertValid("session-event", line)
            val seq = mapper.readTree(line)["seq"].asLong()
            if (seq <= last) fail("seq $seq after $last")
            last = seq
        }
        File(root, "trail.jsonl").readText().split('\n').dropLast(1).forEach { assertValid("trail-point", it) }

        fun check(name: String, bytes: Long, sha: String, lines: Int?) {
            val b = File(root, name).readBytes()
            assertEquals(bytes, b.size.toLong(), name)
            assertEquals(sha256(b), sha, name)
            if (lines != null) assertEquals(lines, b.count { it == '\n'.code.toByte() }, name)
        }
        listOfNotNull(m.files.events, m.files.trail).forEach { check(it.name, it.bytes, it.sha256, it.lines) }
        m.audio.chunks.forEach { check(it.file, it.bytes, it.sha256, null) }
        return m
    }
}

fun sha256(b: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it.toInt() and 0xFF) }

fun sampleOpen(
    sid: String = SID,
    boot: Int = 7,
    startMonoNs: Long = 10_000_000_000_000L,
    startFrame: Long = 160_000,
    epoch: Int = 0,
) = SessionOpen(
    schemaVersion = SessionManifest.SCHEMA_VERSION,
    sessionId = sid,
    shiftId = SHIFT,
    purpose = SessionPurpose.REPORT,
    tool = SessionManifest.Tool("fieldcrew", "0.1.0", "utility.v1"),
    app = SessionManifest.App("fieldvoice.app.fieldcrew", "0.1.0", 1, "0.1.0"),
    device = SessionManifest.Device("dev_7Q2", "Google", "Pixel 7a", 36, 4096),
    userId = "usr_41",
    tz = "America/Chicago",
    boot = boot,
    createdUtcMs = 1_765_390_000_000L,
    start = SessionManifest.Start(Trigger.APP_BUTTON, startMonoNs, epoch, startFrame, 500),
    engines = SessionManifest.Engines(SessionManifest.EngineId("sherpa-kws", "kws-zipformer-gigaspeech-3.3M"), SessionManifest.EngineId("none", "none")),
    privacy = PrivacyDefaults.placeholder(),
    locale = "en-US",
    audio = SessionOpen.Audio("flac", 16_000, 1, 16, AudioSource.VOICE_RECOGNITION, 30_000),
    location = SessionOpen.LocationInfo(permission = "fine", servicesOn = true),
)

/** Synthetic chunk metadata (storage can't see core-audio): writes fake `NNNN.flac` files once, idempotently. */
class FakeAudio(private val chunks: List<Triple<Int, Long, Long>>) : SessionAudioFinalizer {
    var calls = 0
    override fun finalizeAudio(session: SessionId, audioDir: File): List<SessionManifest.ChunkEntry> {
        calls++
        audioDir.mkdirs()
        return chunks.mapIndexed { i, (epoch, start, frames) ->
            val seq = i + 1
            val f = File(audioDir, "%04d.flac".format(seq))
            if (!f.exists()) f.writeBytes("fLaC-fake-$seq-$epoch-$start-$frames".toByteArray())
            val b = f.readBytes()
            SessionManifest.ChunkEntry(seq, "audio/" + f.name, epoch, start, frames, b.size.toLong(), sha256(b))
        }
    }
}

/** Plaintext cipher that counts syncs and AADs (to check durability and AAD binding). */
class CountingCipher : FileCipher {
    var syncs = 0
    val aads = mutableMapOf<String, String>()
    override fun openAppend(f: File, aad: ByteArray): AppendSink {
        aads[f.name.removeSuffix(".tmp")] = String(aad)
        val inner = PlaintextFileCipher.openAppend(f, aad)
        return object : AppendSink by inner {
            override fun sync(): Long { syncs++; return inner.sync() }
        }
    }
    override fun openRead(f: File, aad: ByteArray): InputStream = PlaintextFileCipher.openRead(f, aad)
    override fun recoverTruncated(f: File, aad: ByteArray): Long = PlaintextFileCipher.recoverTruncated(f, aad)
}
