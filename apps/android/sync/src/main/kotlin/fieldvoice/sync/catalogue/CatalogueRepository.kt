package fieldvoice.sync.catalogue

import fieldvoice.core.assessment.Catalogue
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.ApiResult
import fieldvoice.sync.api.ReadClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import java.io.File
import java.io.IOException

/** The one server call the catalogue needs; tests pass a fake. */
fun interface CatalogueApi {
    fun catalogue(ifNoneMatch: String?): ApiResult<Catalogue?>

    companion object {
        fun of(client: ReadClient): CatalogueApi = CatalogueApi(client::getCatalogue)
    }
}

sealed interface CatalogueSync {
    /** [changed]: the server sent a new catalogue (false on a 304). */
    data class Synced(val changed: Boolean) : CatalogueSync

    /** Offline, the server is down, or no credential: the copy on the phone stays. */
    data class Failed(val failure: ApiFailure) : CatalogueSync
}

/**
 * The org's catalogue kept on the phone (T8.2), so the damage checklist and severity form work with no signal.
 * [sync] asks with the last etag (a 304 when nothing changed) and keeps the answer in one JSON file in [dir]
 * (app-private, outside backups; the org's lists, no personal data). [current] is what the forms read: the copy
 * on the phone, loaded on first use, null until the phone has ever synced.
 */
class CatalogueRepository(
    private val dir: File,
    private val api: () -> CatalogueApi?,
    private val nowUtcMs: () -> Long = System::currentTimeMillis,
) {
    private val lock = Mutex()
    private val file = File(dir, "catalogue.json")
    private val state = MutableStateFlow<Catalogue?>(null)
    @Volatile private var loaded = false

    val current: StateFlow<Catalogue?> get() = state.asStateFlow()

    /** When the phone last heard from the server about the catalogue; null if never. */
    suspend fun syncedUtcMs(): Long? = runInterruptible(Dispatchers.IO) { read()?.syncedUtcMs }

    /** Reads the stored copy into [current] if that hasn't happened yet. */
    suspend fun load(): Catalogue? = lock.withLock {
        runInterruptible(Dispatchers.IO) { loadBlocking() }
    }

    suspend fun sync(): CatalogueSync = lock.withLock {
        runInterruptible(Dispatchers.IO) {
            loadBlocking()
            val client = api() ?: return@runInterruptible CatalogueSync.Failed(ApiFailure.NoCredential)
            val stored = read()
            when (val r = client.catalogue(stored?.catalogue?.etag?.takeIf { it.isNotEmpty() })) {
                is ApiFailure -> CatalogueSync.Failed(r)
                is ApiResult.Ok -> {
                    val fresh = r.value
                    val keep = fresh ?: stored?.catalogue
                    if (keep != null) write(Stored(nowUtcMs(), keep))
                    if (fresh != null) state.value = fresh
                    CatalogueSync.Synced(changed = fresh != null)
                }
            }
        }
    }

    private fun loadBlocking(): Catalogue? {
        if (!loaded) {
            read()?.let { state.value = it.catalogue }
            loaded = true
        }
        return state.value
    }

    @Serializable
    private data class Stored(val syncedUtcMs: Long, val catalogue: Catalogue)

    private fun read(): Stored? = file.takeIf { it.isFile }?.let {
        runCatching { FieldVoiceJson.decodeFromString(Stored.serializer(), it.readText()) }.getOrNull()
    }

    private fun write(s: Stored) {
        dir.mkdirs()
        val tmp = File(dir, file.name + ".part")
        tmp.writeText(FieldVoiceJson.encodeToString(Stored.serializer(), s))
        if (!tmp.renameTo(file)) throw IOException("can't write the catalogue")
    }
}
