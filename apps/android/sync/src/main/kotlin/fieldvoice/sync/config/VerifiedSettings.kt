package fieldvoice.sync.config

import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.ApiResult
import fieldvoice.sync.api.ReadClient
import fieldvoice.sync.api.SignedConfig
import fieldvoice.sync.trust.ConfigVerdict
import fieldvoice.sync.trust.UploadTrust
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.io.File

/**
 * The org's effective settings as the phone may use them (plan 0.6, T6.25 phone; Rscribe T7.12): `getConfig`'s
 * JWS, verified against the pinned receipt key and bound to this device, nothing else. The server's unsigned
 * copy of the settings is never read.
 *
 * The last verified JWS is kept in [cache] and verified again when loaded, so feature flags are known before the
 * first answer of a new process. A loaded answer is marked not [Snapshot.fetched]: settings that let data leave
 * the phone (`shift_trail_upload`, `live_positions`) wait for an answer from the server in this process.
 *
 * A config that fails verification, or is for another device, drops what was held (and the cache). A failed
 * fetch keeps it: ask again next time.
 */
class VerifiedSettings(
    private val read: () -> ReadClient?,
    private val trust: () -> UploadTrust?,
    /** The enrolled device, or null before enrolment. */
    private val deviceId: () -> String?,
    private val cache: SettingsCache = SettingsCache.None,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
) {
    /** A verified config. [fetched]: from the server in this process, not the cache; [verifiedMs]: when. */
    data class Snapshot(val config: SignedConfig, val fetched: Boolean, val verifiedMs: Long) {
        /** A boolean setting; false when absent or not a boolean. */
        fun bool(name: String): Boolean = (config.settings[name] as? JsonPrimitive)?.booleanOrNull == true

        /** A boolean setting that lets data leave the phone: only from the server's own answer in this process. */
        fun boolFetched(name: String): Boolean = fetched && bool(name)
    }

    private val _state = MutableStateFlow<Snapshot?>(null)
    val state: StateFlow<Snapshot?> = _state.asStateFlow()

    @Volatile private var checkedMs: Long? = null
    @Volatile private var loaded = false

    /** The cached JWS, verified again, when nothing newer is held. Blocking (a file read). */
    @Synchronized
    fun loadCached() {
        if (loaded || _state.value != null) return
        val signer = trust() ?: return
        val device = deviceId() ?: return
        loaded = true
        val jws = cache.load() ?: return
        when (val c = check(signer, device, jws)) {
            null -> cache.clear()
            else -> _state.value = Snapshot(c, fetched = false, verifiedMs = nowMs())
        }
    }

    /** Asks the server when the last answer is older than [REFRESH_MS] (or [force]). Blocking. */
    @Synchronized
    fun refresh(force: Boolean = false): Snapshot? {
        loadCached()
        val last = checkedMs
        if (!force && last != null && nowMs() - last < REFRESH_MS) return _state.value
        val client = read() ?: return _state.value
        val signer = trust() ?: return _state.value
        val device = deviceId() ?: return _state.value
        when (val r = client.getConfig()) {
            is ApiResult.Ok -> {
                checkedMs = nowMs()
                val c = check(signer, device, r.value.jws)
                if (c == null) {
                    _state.value = null
                    cache.clear()
                } else {
                    _state.value = Snapshot(c, fetched = true, verifiedMs = nowMs())
                    runCatching { cache.store(r.value.jws) }.onFailure { log("config cache: ${it.message}") }
                }
            }
            is ApiFailure -> log("config fetch failed: $r")
        }
        return _state.value
    }

    private fun check(signer: UploadTrust, device: String, jws: String): SignedConfig? =
        when (val v = signer.verifyConfig(jws)) {
            is ConfigVerdict.Rejected -> { log("config not trusted: ${v.reason}"); null }
            is ConfigVerdict.Verified -> if (v.config.deviceId != device) {
                log("config is for device ${v.config.deviceId}, not this one"); null
            } else v.config
        }

    companion object {
        const val REFRESH_MS = 30 * 60_000L
    }
}

/** Where the last verified config JWS is kept between processes. It is signed, so it is checked again on load. */
interface SettingsCache {
    fun load(): String?
    fun store(jws: String)
    fun clear()

    object None : SettingsCache {
        override fun load(): String? = null
        override fun store(jws: String) = Unit
        override fun clear() = Unit
    }
}

/** A file in the app's no-backup dir; written whole through a temp file. */
class FileSettingsCache(private val file: File) : SettingsCache {
    override fun load(): String? = runCatching { file.takeIf { it.isFile }?.readText()?.trim()?.ifEmpty { null } }.getOrNull()

    override fun store(jws: String) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(jws)
        if (!tmp.renameTo(file)) {
            file.delete()
            check(tmp.renameTo(file)) { "could not replace ${file.name}" }
        }
    }

    override fun clear() {
        file.delete()
    }
}
