package fieldvoice.storage

import fieldvoice.core.model.SessionId
import fieldvoice.core.model.ShiftId
import fieldvoice.core.model.Ulid
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.core.model.session.SessionEvent
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.core.model.session.SessionOpen
import fieldvoice.core.security.FileCipher
import java.io.File

/**
 * File-based session repository (08 §1.6). [baseDir] is `noBackupFilesDir` on the device. Room
 * (T2.3) adds the status rows on top; until then the files are the state: `open.json` present = a
 * Session exists, `manifest.json` present = sealed.
 *
 * Every file goes through [cipher] with an AAD naming its place (session + relative path).
 */
class SessionFileStore(
    val baseDir: File,
    val cipher: FileCipher,
    private val durability: DurabilityPolicy = DurabilityPolicy(),
    private val nanoTime: () -> Long = System::nanoTime,
) {
    val sessionsDir: File get() = File(baseDir, "sessions")
    val shiftsDir: File get() = File(baseDir, "shifts")

    fun dir(id: SessionId) = SessionDir(id, File(sessionsDir, id.value))

    /**
     * Session start: creates `sessions/<ulid>/` and `audio/`, and writes `open.json` (the body of
     * `PUT /sessions/{sid}`) atomically before any audio or event is written. Idempotent for the same
     * body; a different body for an existing Session is an error (the open fields are immutable).
     */
    fun create(open: SessionOpen): SessionDir {
        val d = dir(SessionId(open.sessionId))
        d.audio.mkdirs()
        val bytes = (FieldVoiceJson.encodeToString(SessionOpen.serializer(), open) + "\n").toByteArray()
        if (d.open.exists()) {
            val existing = readOpen(d.id)
            check(existing == open) { "session ${open.sessionId} already open with a different body" }
            return d
        }
        PackageIo.writeAtomically(cipher, d.open, d.aad(PackageFiles.OPEN), bytes)
        return d
    }

    fun readOpen(id: SessionId): SessionOpen? {
        val d = dir(id)
        if (!d.open.exists()) return null
        return FieldVoiceJson.decodeFromString(
            SessionOpen.serializer(), String(PackageIo.readPlain(cipher, d.open, d.aad(PackageFiles.OPEN)), Charsets.UTF_8),
        )
    }

    /** The sealed manifest, or null if there is none or it doesn't parse. */
    fun readManifest(id: SessionId): SessionManifest? {
        val d = dir(id)
        if (!d.manifest.exists()) return null
        return runCatching {
            FieldVoiceJson.decodeFromString(
                SessionManifest.serializer(),
                String(PackageIo.readPlain(cipher, d.manifest, d.aad(PackageFiles.MANIFEST)), Charsets.UTF_8),
            )
        }.getOrNull()
    }

    /** Opens (or recovers and continues) the Session's `events.jsonl`. One writer per file at a time. */
    fun openEventLog(id: SessionId): JsonlEventLog {
        val d = dir(id)
        return JsonlEventLog.open(d.events, d.aad(PackageFiles.EVENTS), cipher, durability, nanoTime)
    }

    /** Shift-level diagnostics log (heartbeat, state, network): `shifts/<ulid>.jsonl`. */
    fun openShiftLog(id: ShiftId): JsonlEventLog =
        JsonlEventLog.open(File(shiftsDir, "${id.value}.jsonl"), PackageFiles.shiftAad(id), cipher, durability, nanoTime)

    /** Every complete line of a **closed** log (for tests, export and diagnostics). */
    fun readEvents(id: SessionId): List<SessionEvent> {
        val d = dir(id)
        if (!d.events.exists()) return emptyList()
        return String(PackageIo.readPlain(cipher, d.events, d.aad(PackageFiles.EVENTS)), Charsets.UTF_8)
            .split('\n').dropLast(1).map { FieldVoiceJson.decodeFromString(SessionEvent.serializer(), it) }
    }

    /** Sessions on disk (with an `open.json`), oldest first. */
    fun list(): List<SessionId> = sessionsDir.listFiles().orEmpty()
        .filter { it.isDirectory && Ulid.isValid(it.name) && File(it, PackageFiles.OPEN).exists() }
        .map { SessionId(it.name) }
        .sortedBy { it.value }

    fun isSealed(id: SessionId): Boolean = readManifest(id) != null
}
