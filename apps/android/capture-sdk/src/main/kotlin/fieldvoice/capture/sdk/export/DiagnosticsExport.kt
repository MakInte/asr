package fieldvoice.capture.sdk.export

import fieldvoice.core.model.SessionId
import fieldvoice.core.model.ShiftId
import fieldvoice.storage.PackageFiles
import fieldvoice.storage.SessionFileStore
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * **Debug and bench builds only** (T1.10): every Session package and shift log on the phone,
 * **decrypted**, in one zip for the share sheet. The release app never calls it (its `DevTools` is a
 * no-op and its manifest has no FileProvider: `checkReleaseMergedManifest`), so R8 drops this class there.
 *
 * Layout: `sessions/<sid>/<path>` (open.json, events.jsonl, trail.jsonl, manifest.json, audio/NNNN.flac,
 * and any PCM part still on disk), `shifts/<id>.jsonl`, the caller's [extras] (e.g. `logcat.txt`), and
 * `export.json` last: what was written, and which files were partial or unreadable. A log still open for
 * append yields its sealed records (`partial`): the record being written can't be read yet.
 */
class DiagnosticsExport(private val store: SessionFileStore) {
    data class Entry(val path: String, val bytes: Long, val status: Status, val error: String? = null)

    enum class Status { OK, PARTIAL, FAILED }

    data class Summary(val sessions: Int, val shiftLogs: Int, val entries: List<Entry>) {
        val failed: Int get() = entries.count { it.status == Status.FAILED }
        val partial: Int get() = entries.count { it.status == Status.PARTIAL }
    }

    /**
     * Writes the zip to [out] (closed at the end). [meta] goes into `export.json` (build type, versions);
     * [extras] are extra files by zip path.
     */
    fun write(out: OutputStream, meta: Map<String, String> = emptyMap(), extras: Map<String, () -> ByteArray> = emptyMap()): Summary {
        val entries = mutableListOf<Entry>()
        val sessions = store.list()
        val shifts = store.shiftLogs()
        ZipOutputStream(out.buffered()).use { zip ->
            for (id in sessions) {
                val root = store.dir(id).root
                root.walkTopDown().filter { it.isFile && !it.name.endsWith(".tmp") }.sortedBy { it.path }.forEach { f ->
                    val rel = f.relativeTo(root).invariantSeparatorsPath
                    entries += put(zip, "sessions/${id.value}/$rel") { store.cipher.openRead(f, PackageFiles.aad(id, rel)) }
                }
            }
            for ((id, f) in shifts.toSortedMap(compareBy(ShiftId::value))) {
                entries += put(zip, "shifts/${id.value}.jsonl") { store.cipher.openRead(f, PackageFiles.shiftAad(id)) }
            }
            for ((path, bytes) in extras) {
                entries += try {
                    val b = bytes()
                    zip.putNextEntry(ZipEntry(path))
                    zip.write(b)
                    zip.closeEntry()
                    Entry(path, b.size.toLong(), Status.OK)
                } catch (e: Exception) {
                    Entry(path, 0, Status.FAILED, e.javaClass.simpleName)
                }
            }
            zip.putNextEntry(ZipEntry(INDEX))
            zip.write(index(meta, sessions, shifts.size, entries).toString().toByteArray())
            zip.closeEntry()
        }
        return Summary(sessions.size, shifts.size, entries)
    }

    /** Copies one decrypted file; keeps what was readable if the stream fails part way. */
    private fun put(zip: ZipOutputStream, path: String, open: () -> InputStream): Entry {
        val buf = ByteArrayOutputStream()
        var error: Exception? = null
        try {
            open().use { input ->
                val chunk = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(chunk)
                    if (n < 0) break
                    buf.write(chunk, 0, n)
                }
            }
        } catch (e: Exception) {
            error = e
        }
        val bytes = buf.toByteArray()
        val status = when {
            error == null -> Status.OK
            bytes.isNotEmpty() -> Status.PARTIAL
            else -> Status.FAILED
        }
        if (status != Status.FAILED) {
            zip.putNextEntry(ZipEntry(path))
            zip.write(bytes)
            zip.closeEntry()
        }
        return Entry(path, bytes.size.toLong(), status, error?.javaClass?.simpleName)
    }

    private fun index(meta: Map<String, String>, sessions: List<SessionId>, shiftLogs: Int, entries: List<Entry>): JsonObject = buildJsonObject {
        put("format", "fieldvoice-export@1")
        put("meta", JsonObject(meta.mapValues { JsonPrimitive(it.value) }))
        put("sessions", buildJsonArray { sessions.forEach { add(JsonPrimitive(it.value)) } })
        put("shift_logs", shiftLogs)
        put(
            "entries",
            buildJsonArray {
                entries.forEach { e ->
                    add(
                        buildJsonObject {
                            put("path", e.path)
                            put("bytes", e.bytes)
                            put("status", e.status.name.lowercase())
                            e.error?.let { put("error", it) }
                        },
                    )
                }
            },
        )
    }

    companion object {
        const val INDEX = "export.json"

        /** `<dir>/fieldvoice-export-<utc ms>.zip`; older exports in [dir] are deleted first. */
        fun freshFile(dir: File, nowUtcMs: Long): File {
            dir.mkdirs()
            dir.listFiles().orEmpty().filter { it.name.startsWith("fieldvoice-export-") }.forEach { it.delete() }
            return File(dir, "fieldvoice-export-$nowUtcMs.zip")
        }
    }
}
