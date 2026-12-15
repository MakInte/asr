package fieldvoice.storage

import fieldvoice.core.model.SessionId
import fieldvoice.core.model.ShiftId
import fieldvoice.core.model.Ulid
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.core.model.session.SessionDraft
import fieldvoice.core.model.session.SessionEvent
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.core.model.session.SessionOpen
import fieldvoice.core.security.FileCipher
import fieldvoice.core.security.runCatchingUnlessLocked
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
    /** The manifest `enc` block of a hardened Session (T5.7): its key as wrapped for the org's upload key. */
    val encFor: (SessionId) -> SessionManifest.Enc? = { null },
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

    /** The sealed manifest, or null if there is none or it doesn't parse. Throws while its key is locked (T5.7). */
    fun readManifest(id: SessionId): SessionManifest? {
        val d = dir(id)
        if (!d.manifest.exists()) return null
        return runCatchingUnlessLocked {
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

    /**
     * The plaintext of a package file by its path relative to the Session directory (`audio/0001.flac`,
     * `events.jsonl`, `trail.jsonl`, `manifest.json`, `open.json`): the uploader's read path (T2.6).
     * Every file has the AAD `fv1|<sid>|<path>`, chunks included (core-audio's `ChunkFiles.aad`).
     */
    fun readPackageFile(id: SessionId, relativeName: String): ByteArray {
        require(!relativeName.startsWith("/") && ".." !in relativeName.split('/')) { "not a package path: $relativeName" }
        val d = dir(id)
        return PackageIo.readPlain(cipher, java.io.File(d.root, relativeName), d.aad(relativeName))
    }

    /**
     * A package file's bytes as stored, still encrypted: a hardened Session's chunks upload this way
     * (T5.8), so they need no key and go up while the device is locked. Null if the file is missing.
     */
    fun readPackageFileAsStored(id: SessionId, relativeName: String): ByteArray? {
        require(!relativeName.startsWith("/") && ".." !in relativeName.split('/')) { "not a package path: $relativeName" }
        return java.io.File(dir(id).root, relativeName).takeIf { it.isFile }?.readBytes()
    }

    /**
     * Attributes a Session recorded before enrolment (T2.5: `device_id`/`user_id` = [UNENROLLED]) to the
     * enrolled [userId] and [deviceId] (T2.6): rewrites `open.json` and, if sealed, `manifest.json`,
     * atomically, changing only fields that still say [UNENROLLED]. The manifest's file refs don't cover
     * these two files, so the package still verifies. Idempotent; returns true if a file changed.
     */
    fun adopt(id: SessionId, userId: String, deviceId: String): Boolean {
        require(userId != UNENROLLED && deviceId != UNENROLLED) { "adopting needs a real identity" }
        val d = dir(id)
        var changed = false
        readOpen(id)?.let { open ->
            val adopted = open.copy(
                userId = if (open.userId == UNENROLLED) userId else open.userId,
                device = if (open.device.deviceId == UNENROLLED) open.device.copy(deviceId = deviceId) else open.device,
            )
            if (adopted != open) {
                val bytes = (FieldVoiceJson.encodeToString(SessionOpen.serializer(), adopted) + "\n").toByteArray()
                PackageIo.writeAtomically(cipher, d.open, d.aad(PackageFiles.OPEN), bytes)
                changed = true
            }
        }
        readManifest(id)?.let { m ->
            val adopted = m.copy(
                userId = if (m.userId == UNENROLLED) userId else m.userId,
                device = if (m.device.deviceId == UNENROLLED) m.device.copy(deviceId = deviceId) else m.device,
            )
            if (adopted != m) {
                val bytes = (FieldVoiceJson.encodeToString(SessionManifest.serializer(), adopted) + "\n").toByteArray()
                PackageIo.writeAtomically(cipher, d.manifest, d.aad(PackageFiles.MANIFEST), bytes)
                changed = true
            }
        }
        return changed
    }

    /**
     * Adds the on-device draft transcript to a sealed package (T5.17): writes `draft.json`, then rewrites the
     * manifest so `files.draft` lists it. Both writes are atomic and in that order, so a crash between them
     * leaves a draft the manifest doesn't list yet (harmless; a repeat replaces it).
     *
     * Only for a package no finalize has carried yet: the server keeps the first manifest it is sent. The
     * caller holds the upload lease and has seen the row SEALED. A hardened package (manifest `enc`) gets no
     * draft: its words would travel in plaintext beside audio only the org's key opens (12 R3).
     *
     * Returns the new manifest, or null when [id] isn't sealed or is hardened.
     */
    fun attachDraft(id: SessionId, draft: SessionDraft): SessionManifest? {
        require(draft.sessionId == id.value) { "draft for ${draft.sessionId}, not ${id.value}" }
        val m = readManifest(id) ?: return null
        if (m.enc != null) return null
        val d = dir(id)
        val bytes = draft.encode()
        PackageIo.writeAtomically(cipher, d.draft, d.aad(PackageFiles.DRAFT), bytes)
        val dg = PackageIo.digest(bytes)
        val amended = m.copy(files = m.files.copy(draft = SessionManifest.FileRef(PackageFiles.DRAFT, dg.bytes, dg.sha256)))
        if (amended != m) {
            val mb = (FieldVoiceJson.encodeToString(SessionManifest.serializer(), amended) + "\n").toByteArray()
            PackageIo.writeAtomically(cipher, d.manifest, d.aad(PackageFiles.MANIFEST), mb)
        }
        return amended
    }

    /** sha256 (hex) of the manifest file's plaintext, or null if unsealed: the Room row's `manifestSha256`. */
    fun manifestSha256(id: SessionId): String? {
        val d = dir(id)
        if (!d.manifest.exists()) return null
        return PackageIo.sha256Hex(PackageIo.readPlain(cipher, d.manifest, d.aad(PackageFiles.MANIFEST)))
    }

    /** Sessions on disk (with an `open.json`), oldest first. */
    fun list(): List<SessionId> = sessionsDir.listFiles().orEmpty()
        .filter { it.isDirectory && Ulid.isValid(it.name) && File(it, PackageFiles.OPEN).exists() }
        .map { SessionId(it.name) }
        .sortedBy { it.value }

    fun isSealed(id: SessionId): Boolean = readManifest(id) != null

    /**
     * Deletes the whole package of [id] (retention or trash purge, T2.9). The caller crypto-shreds the
     * Session's data key as well. Idempotent; true if nothing of it is left.
     */
    fun purge(id: SessionId): Boolean {
        val root = dir(id).root
        if (root.exists()) root.deleteRecursively()
        return !root.exists()
    }

    /** Shift logs on disk: id → file (`shifts/<ulid>.jsonl`). */
    fun shiftLogs(): Map<ShiftId, File> = shiftsDir.listFiles().orEmpty()
        .filter { it.isFile && it.name.endsWith(".jsonl") && Ulid.isValid(it.name.removeSuffix(".jsonl")) }
        .associateBy { ShiftId(it.name.removeSuffix(".jsonl")) }

    /** Deletes a shift log (it holds the shift's `location` events: the 12 h trail rule, 08 §3.5). */
    fun deleteShiftLog(id: ShiftId): Boolean {
        val f = File(shiftsDir, "${id.value}.jsonl")
        File(shiftsDir, "${id.value}.jsonl.tmp").delete()
        return !f.exists() || f.delete()
    }

    companion object {
        /** `device_id` and `user_id` of a Session recorded before sign-in and registration (T1.7, T2.5). */
        const val UNENROLLED = "unenrolled"
    }
}
