package fieldvoice.storage

import fieldvoice.core.model.Jcs
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.core.model.session.SessionManifest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest

/** SHA-256 (lowercase hex) of [m]'s RFC 8785 bytes: what a receipt's `manifest_sha256` and `seal.prev_sha256` name. */
fun manifestJcsSha256(m: SessionManifest): String =
    MessageDigest.getInstance("SHA-256")
        .digest(Jcs.canonicalize(FieldVoiceJson.encodeToJsonElement(SessionManifest.serializer(), m)))
        .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

/**
 * The seal sequence of each device registration (red team, contract §1): per `device_id`, the last `seq`
 * handed out and the JCS digest of the manifest that got it. [assign] writes the new head to [file]
 * (temp file, fsync, rename) **before** it returns the sealed manifest, so the caller writes the manifest
 * after the counter is durable: a crash in between skips a number, never repeats one.
 *
 * Every registration keeps its own entry, so a package of an older registration recovered after a
 * re-enrolment continues that registration's sequence instead of resetting the new one; a new `device_id`
 * starts at 1 with no predecessor. Not secret (a device id and digests), so it is stored in plain text in
 * the no-backup directory beside the packages. One instance per file per process (the store's).
 */
class SealChain(private val file: File) {
    internal data class Head(val seq: Long, val lastSha256: String)

    /** `{"devices": {"<device_id>": {"seq": n, "last_sha256": "<hex>"}}}`. */
    internal data class State(val devices: Map<String, Head> = emptyMap()) {
        fun encode(): String = buildJsonObject {
            put("devices", buildJsonObject {
                devices.forEach { (id, h) -> put(id, buildJsonObject { put("seq", h.seq); put("last_sha256", h.lastSha256) }) }
            })
        }.toString()

        companion object {
            fun decode(text: String): State = try {
                val devices = Json.parseToJsonElement(text).jsonObject.getValue("devices").jsonObject
                State(devices.mapValues { (_, v) -> v.jsonObject.let { Head(it.getValue("seq").jsonPrimitive.long, it.getValue("last_sha256").jsonPrimitive.content) } })
            } catch (e: RuntimeException) { // malformed JSON, a missing key, a wrong type
                throw IOException("seal chain unreadable: ${e.message}", e)
            }
        }
    }

    /** [unsealed] with its `seal`: the next seq of its device, the previous manifest's digest, [nowUtcMs]. */
    @Synchronized
    fun assign(unsealed: SessionManifest, nowUtcMs: Long): SessionManifest {
        val device = unsealed.device.deviceId
        require(device != SessionFileStore.UNENROLLED) { "an unenrolled Session gets its seal when it is adopted" }
        val state = read()
        val head = state.devices[device]
        val sealed = unsealed.copy(
            seal = SessionManifest.Seal(
                seq = (head?.seq ?: 0) + 1,
                prevSha256 = head?.lastSha256,
                sealedUtcMs = nowUtcMs,
            ),
        )
        write(state.copy(devices = state.devices + (device to Head(sealed.seal!!.seq, manifestJcsSha256(sealed)))))
        return sealed
    }

    /**
     * A sealed manifest was rewritten before any upload (a draft attached, T5.17): if it is still its
     * device's head, the head's digest follows, so the next Session's `prev_sha256` names what is sent.
     * Once a later Session is sealed its `prev_sha256` stays as it was (the server records the mismatch).
     */
    @Synchronized
    fun amended(before: SessionManifest, after: SessionManifest) {
        val seal = after.seal ?: return
        val device = after.device.deviceId
        val state = read()
        val head = state.devices[device] ?: return
        if (head.seq != seal.seq || head.lastSha256 != manifestJcsSha256(before)) return
        write(state.copy(devices = state.devices + (device to head.copy(lastSha256 = manifestJcsSha256(after)))))
    }

    /** The last seq handed out for [deviceId], or null if none. */
    @Synchronized
    fun lastSeq(deviceId: String): Long? = read().devices[deviceId]?.seq

    private fun read(): State {
        if (!file.exists()) return State()
        // Never start over after a foreign or damaged file (IOException): that would hand out seqs again. The
        // caller seals without a `seal` block instead (the server accepts that, and records it).
        return State.decode(file.readText())
    }

    private fun write(state: State) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        FileOutputStream(tmp).use { out ->
            out.write(state.encode().toByteArray())
            out.fd.sync()
        }
        PackageIo.replace(tmp, file)
    }
}
