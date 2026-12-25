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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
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
    /**
     * The device key's detached JWS over a manifest (`UploadTrust.signManifest`, red team), or null while
     * there is no device key yet. Called at seal and whenever a sealed manifest is rewritten.
     */
    private val signManifest: (SessionManifest) -> String? = { null },
    /** Wall clock for `seal.sealed_utc_ms`. */
    val nowUtcMs: () -> Long = System::currentTimeMillis,
) {
    val sessionsDir: File get() = File(baseDir, "sessions")
    val shiftsDir: File get() = File(baseDir, "shifts")
    val discardsDir: File get() = File(baseDir, "discards")

    /** Seal sequence per device registration (red team): one per store, so every sealer shares it. */
    val sealChain = SealChain(File(baseDir, "seal_chain.json"))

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
        // The manifest first: the uploader looks only at open.json to decide whether to adopt.
        readManifest(id)?.let { m ->
            var adopted = m.copy(
                userId = if (m.userId == UNENROLLED) userId else m.userId,
                device = if (m.device.deviceId == UNENROLLED) m.device.copy(deviceId = deviceId) else m.device,
            )
            if (adopted != m) {
                // Sealed before enrolment: it joins the registration's seal sequence now (red team).
                if (adopted.seal == null) adopted = assignSeal(adopted)
                writeManifest(d, adopted)
                sign(id, adopted)
                changed = true
            }
        }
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
        return changed
    }

    /**
     * [unsealed] with its place in its registration's seal sequence (the counter is durable when this
     * returns). Unenrolled, or the counter can't be read: unchanged, sealed without the block.
     */
    fun assignSeal(unsealed: SessionManifest): SessionManifest {
        if (unsealed.device.deviceId == UNENROLLED) return unsealed
        return try {
            sealChain.assign(unsealed, nowUtcMs())
        } catch (e: java.io.IOException) {
            unsealed
        }
    }

    /**
     * Signs [m] with the device key and keeps the JWS beside it (`manifest.jws`). Null when there is no key
     * yet, the Session is unenrolled, or signing failed: the uploader signs then.
     */
    fun sign(id: SessionId, m: SessionManifest): String? {
        if (m.device.deviceId == UNENROLLED || m.userId == UNENROLLED) return null
        val jws = try {
            signManifest(m)
        } catch (e: RuntimeException) {
            null
        } ?: return null
        // Not kept (disk, locked key): the uploader signs again; the seal itself must not fail for it.
        runCatching { saveSignature(id, m, jws) }
        return jws
    }

    fun saveSignature(id: SessionId, m: SessionManifest, jws: String) {
        val d = dir(id)
        val body = buildJsonObject { put("manifest_sha256", manifestJcsSha256(m)); put("jws", jws) }.toString() + "\n"
        PackageIo.writeAtomically(cipher, d.signature, d.aad(PackageFiles.MANIFEST_JWS), body.toByteArray())
    }

    /** The stored JWS if it was made over exactly [m]; null if there is none or the manifest changed since. */
    fun signature(id: SessionId, m: SessionManifest): String? {
        val d = dir(id)
        if (!d.signature.exists()) return null
        val stored = runCatchingUnlessLocked {
            Json.parseToJsonElement(String(PackageIo.readPlain(cipher, d.signature, d.aad(PackageFiles.MANIFEST_JWS)), Charsets.UTF_8)).jsonObject
        }.getOrNull() ?: return null
        val sha = (stored["manifest_sha256"] as? JsonPrimitive)?.contentOrNull
        return if (sha == manifestJcsSha256(m)) (stored["jws"] as? JsonPrimitive)?.contentOrNull else null
    }

    private fun writeManifest(d: SessionDir, m: SessionManifest) {
        val bytes = (FieldVoiceJson.encodeToString(SessionManifest.serializer(), m) + "\n").toByteArray()
        PackageIo.writeAtomically(cipher, d.manifest, d.aad(PackageFiles.MANIFEST), bytes)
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
            writeManifest(d, amended)
            runCatching { sealChain.amended(m, amended) }
            sign(id, amended)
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

    /**
     * Records that the phone asked the server to drop [id] ([how]: cancel or discard; red team): from now on
     * the Session never uploads, whatever its row says (restore from the trash, a support retry). Written
     * before the request is queued, and kept until the package is purged.
     */
    fun markWithdrawn(id: SessionId, how: Withdrawal) {
        val d = dir(id)
        if (!d.root.exists()) return
        val tmp = File(d.root, PackageFiles.WITHDRAWN + ".tmp")
        java.io.FileOutputStream(tmp).use { it.write(how.wire.toByteArray()); it.fd.sync() }
        PackageIo.replace(tmp, d.withdrawn)
    }

    /** How [id] was withdrawn from the server, or null if it never was. */
    fun withdrawn(id: SessionId): Withdrawal? {
        val f = dir(id).withdrawn
        if (!f.exists()) return null
        val text = runCatching { f.readText().trim() }.getOrDefault("")
        return Withdrawal.entries.firstOrNull { it.wire == text } ?: Withdrawal.CANCEL
    }

    /**
     * The body of a sealed Session's discard (contract §3), kept outside its package: the package is purged
     * after 24 h in the trash, and the discard is still owed when the phone was offline all that time. Holds
     * the manifest (metadata and digests, no audio or words) and its JWS, in plain text in the no-backup dir.
     */
    fun savePendingDiscard(id: SessionId, discard: PendingDiscard) {
        discardsDir.mkdirs()
        val f = File(discardsDir, "${id.value}.json")
        val tmp = File(discardsDir, "${id.value}.json.tmp")
        java.io.FileOutputStream(tmp).use {
            it.write(discard.encode().toByteArray())
            it.fd.sync()
        }
        PackageIo.replace(tmp, f)
    }

    fun pendingDiscard(id: SessionId): PendingDiscard? {
        val f = File(discardsDir, "${id.value}.json")
        if (!f.exists()) return null
        return runCatching { PendingDiscard.decode(f.readText()) }.getOrNull()
    }

    fun clearPendingDiscard(id: SessionId) {
        File(discardsDir, "${id.value}.json").delete()
        File(discardsDir, "${id.value}.json.tmp").delete()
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

    /** Why the server was asked to drop a Session. */
    enum class Withdrawal(val wire: String) {
        /** `DELETE /sessions/{sid}`: trashed before it was sealed (or sealed without a seal block). */
        CANCEL("cancel"),
        /** `POST /sessions/{sid}/discard`: a sealed Session was trashed. */
        DISCARD("discard"),
    }

    /** A sealed Session's discard body: its manifest and, when the device key had signed it, the JWS. */
    data class PendingDiscard(val manifest: SessionManifest, val manifestJws: String? = null) {
        fun encode(): String = buildJsonObject {
            put("manifest", FieldVoiceJson.encodeToJsonElement(SessionManifest.serializer(), manifest))
            manifestJws?.let { put("manifest_jws", it) }
        }.toString()

        companion object {
            fun decode(text: String): PendingDiscard {
                val o = Json.parseToJsonElement(text).jsonObject
                return PendingDiscard(
                    FieldVoiceJson.decodeFromJsonElement(SessionManifest.serializer(), o.getValue("manifest")),
                    (o["manifest_jws"] as? JsonPrimitive)?.contentOrNull,
                )
            }
        }
    }

    companion object {
        /** `device_id` and `user_id` of a Session recorded before sign-in and registration (T1.7, T2.5). */
        const val UNENROLLED = "unenrolled"
    }
}
