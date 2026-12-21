package fieldvoice.sync.guides

import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.ApiResult
import fieldvoice.sync.api.GuideEntry
import fieldvoice.sync.api.GuideManifest
import fieldvoice.sync.api.ReadClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

/** The server calls the guide store needs; [of] wraps the real client, tests pass a fake. */
interface GuideApi {
    fun manifest(ifNoneMatch: String?): ApiResult<GuideManifest?>
    fun content(guideId: String, version: Int, sink: (InputStream) -> Unit): ApiResult<Unit>

    companion object {
        fun of(client: ReadClient): GuideApi = object : GuideApi {
            override fun manifest(ifNoneMatch: String?) = client.getGuideManifest(ifNoneMatch)
            override fun content(guideId: String, version: Int, sink: (InputStream) -> Unit) =
                client.getGuideContent(guideId, version, sink)
        }
    }
}

/** How the viewer shows a guide. */
enum class GuideKind { PDF, IMAGE, VIDEO, TEXT, OTHER }

/**
 * One guide on the phone. [file] is its current version, or while that downloads the previous edition the phone
 * kept ([previous] true); null when the phone has neither yet.
 */
data class Guide(val entry: GuideEntry, val file: File?, val previous: Boolean = false) {
    val id: String get() = entry.id
    val title: String get() = entry.title
    val kind: GuideKind get() = kindOf(entry.contentType)
    val ready: Boolean get() = file != null

    companion object {
        fun kindOf(contentType: String): GuideKind = when {
            contentType == "application/pdf" -> GuideKind.PDF
            contentType.startsWith("image/") -> GuideKind.IMAGE
            contentType.startsWith("video/") -> GuideKind.VIDEO
            contentType.startsWith("text/") -> GuideKind.TEXT
            else -> GuideKind.OTHER
        }
    }
}

/** The guides the phone knows of, as of [syncedUtcMs] (null: never synced). */
data class GuideShelf(val guides: List<Guide>, val syncedUtcMs: Long?) {
    /** Whose current version isn't on the phone yet (large ones wait for Wi-Fi). */
    val waiting: Int get() = guides.count { !it.ready || it.previous }
}

sealed interface GuideSync {
    /** The manifest is current; [downloaded] new files, [removed] stale ones; [waitingForWifi] large ones held back. */
    data class Synced(val downloaded: Int, val removed: Int, val waitingForWifi: Int, val corrupt: Int) : GuideSync

    /** Offline, the server is down, or no credential: what is on the phone stays. */
    data class Failed(val failure: ApiFailure) : GuideSync
}

/**
 * The org's how-to guides kept on the phone (plan 14 T6.18). [sync] fetches the worker's manifest (a 304 when
 * nothing changed), downloads each current version it lacks, checks its size and SHA-256, and deletes files no
 * longer listed (an old version, a retired guide, one for another work function). [shelf] and [search] read
 * only the phone, so guides open with no signal.
 *
 * Files over [largeBytes] (videos, mostly) download only on an unmetered network. Files live in [dir], which is
 * app-private and outside backups; they are not encrypted: they are the org's reference documents, not
 * personal data, and the PDF viewer needs a plain seekable file.
 */
class GuideRepository(
    private val dir: File,
    private val api: () -> GuideApi?,
    private val unmetered: () -> Boolean,
    private val nowUtcMs: () -> Long = System::currentTimeMillis,
    private val largeBytes: Long = LARGE_BYTES,
) {
    private val lock = Mutex()
    private val files = File(dir, "files")
    private val manifestFile = File(dir, "manifest.json")

    suspend fun sync(): GuideSync = lock.withLock {
        runInterruptible(Dispatchers.IO) { syncBlocking() }
    }

    suspend fun shelf(): GuideShelf = runInterruptible(Dispatchers.IO) {
        val stored = read() ?: return@runInterruptible GuideShelf(emptyList(), null)
        GuideShelf(stored.guides.map(::onPhone), stored.syncedUtcMs)
    }

    /** Guides whose title has every word of [query], case ignored; all of them for a blank query. */
    suspend fun search(query: String): List<Guide> = matching(shelf().guides, query)

    private fun syncBlocking(): GuideSync {
        val client = api() ?: return GuideSync.Failed(ApiFailure.NoCredential)
        val stored = read()
        val entries = when (val r = client.manifest(stored?.etag)) {
            is ApiResult.Ok -> r.value?.let { m ->
                m.guides.filter(::acceptable).also { write(Stored(m.etag, nowUtcMs(), it)) }
            } ?: stored?.guides?.also { write(stored.copy(syncedUtcMs = nowUtcMs())) }.orEmpty()
            is ApiFailure -> return GuideSync.Failed(r)
        }
        files.mkdirs()
        var removed = prune(entries)

        var downloaded = 0
        var waiting = 0
        var corrupt = 0
        for (e in entries) {
            val target = fileFor(e)
            if (target.isFile) continue
            if (e.size > largeBytes && !unmetered()) {
                waiting++
                continue
            }
            when (val r = download(client, e, target)) {
                Download.Ok -> downloaded++
                Download.Corrupt -> corrupt++
                is Download.Failed -> return GuideSync.Failed(r.failure)
            }
        }
        removed += prune(entries)
        return GuideSync.Synced(downloaded, removed, waiting, corrupt)
    }

    /**
     * Deletes what no listed guide needs: guides no longer listed, leftovers of a broken download, and an older
     * edition once the current one is on the phone. Until then the newest older edition stays, so a guide
     * whose update waits for Wi-Fi still opens. Returns how many guide files went.
     */
    private fun prune(entries: List<GuideEntry>): Int {
        val keep = entries.mapNotNull { e -> onPhone(e).file?.name }.toSet()
        var removed = 0
        files.listFiles()?.forEach { f ->
            val part = f.name.endsWith(PART)
            if ((part || f.name !in keep) && f.delete() && !part) removed++
        }
        return removed
    }

    /** The current version's file, else the newest older edition on the phone. */
    private fun onPhone(e: GuideEntry): Guide {
        fileFor(e).takeIf { it.isFile }?.let { return Guide(e, it) }
        val older = files.listFiles()?.mapNotNull { f ->
            f.name.removePrefix("${e.id}-v").takeIf { it != f.name }?.toIntOrNull()?.takeIf { it < e.version }?.let { it to f }
        }?.maxByOrNull { it.first }?.second
        return Guide(e, older, previous = older != null)
    }

    private sealed interface Download {
        data object Ok : Download
        data object Corrupt : Download
        data class Failed(val failure: ApiFailure) : Download
    }

    private fun download(client: GuideApi, e: GuideEntry, target: File): Download {
        val part = File(target.parentFile, target.name + PART)
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        val r = client.content(e.id, e.version) { input ->
            part.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    size += n
                    if (size > e.size) throw IOException("guide ${e.id} is longer than its manifest says")
                    digest.update(buf, 0, n)
                    out.write(buf, 0, n)
                }
            }
        }
        if (r is ApiFailure) {
            part.delete()
            return Download.Failed(r)
        }
        val hex = digest.digest().joinToString("") { "%02x".format(it) }
        if (size != e.size || hex != e.sha256) {
            part.delete()
            return Download.Corrupt
        }
        return if (part.renameTo(target)) Download.Ok else Download.Failed(ApiFailure.Network(IOException("can't keep ${target.name}")))
    }

    /** A guide the phone can store: a well-formed id (it names the file), a sane size and hash. */
    private fun acceptable(e: GuideEntry) =
        ID.matches(e.id) && e.version >= 1 && e.size in 1..MAX_BYTES && SHA.matches(e.sha256)

    private fun fileFor(e: GuideEntry) = File(files, "${e.id}-v${e.version}")

    @Serializable
    private data class Stored(val etag: String, val syncedUtcMs: Long, val guides: List<GuideEntry>)

    private fun read(): Stored? = manifestFile.takeIf { it.isFile }?.let {
        runCatching { FieldVoiceJson.decodeFromString(Stored.serializer(), it.readText()) }.getOrNull()
    }

    private fun write(s: Stored) {
        dir.mkdirs()
        val tmp = File(dir, manifestFile.name + PART)
        tmp.writeText(FieldVoiceJson.encodeToString(Stored.serializer(), s))
        if (!tmp.renameTo(manifestFile)) throw IOException("can't write the guide manifest")
    }

    companion object {
        /** Over this, a guide waits for Wi-Fi (or another unmetered network). */
        const val LARGE_BYTES = 20L * 1024 * 1024
        /** The server's cap on one guide file. */
        const val MAX_BYTES = 100L * 1024 * 1024
        private const val PART = ".part"
        private val ID = Regex("^gde_[0-9a-f]{32}$")
        private val SHA = Regex("^[0-9a-f]{64}$")

        fun matching(guides: List<Guide>, query: String): List<Guide> {
            val words = query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
            return guides.filter { g -> words.all { it in g.title.lowercase() } }
        }
    }
}
