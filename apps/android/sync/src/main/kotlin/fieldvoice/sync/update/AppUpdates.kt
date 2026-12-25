package fieldvoice.sync.update

import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.ApiResult
import fieldvoice.sync.api.AppRelease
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
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

/** The two server calls the update check needs; tests pass a fake. */
interface AppReleaseApi {
    fun release(): ApiResult<AppRelease?>
    fun apk(from: Long, sink: (InputStream, partial: Boolean) -> Unit): ApiResult<Unit>

    companion object {
        fun of(client: ReadClient): AppReleaseApi = object : AppReleaseApi {
            override fun release() = client.getAppRelease()
            override fun apk(from: Long, sink: (InputStream, Boolean) -> Unit) = client.getAppReleaseApk(from, sink)
        }
    }
}

/** What the home screen shows. */
sealed interface AppUpdateState {
    /** Not checked yet, or the server offers nothing newer. */
    data object None : AppUpdateState

    /** A newer build is on the server; [progress] is 0..1 while it downloads, null before. */
    data class Available(val release: AppRelease, val progress: Float? = null) : AppUpdateState

    /** Downloaded and checked: [apk] is ready for Android's package installer. */
    data class Ready(val release: AppRelease, val apk: File) : AppUpdateState
}

sealed interface DownloadResult {
    data class Ok(val apk: File) : DownloadResult
    /** The bytes didn't match the release's size or SHA-256: deleted, never installed. */
    data object Corrupt : DownloadResult
    data class Failed(val failure: ApiFailure) : DownloadResult
}

/**
 * The in-app "update available" check (Rscribe T8.11, T6.7), for phones whose app didn't come from a device
 * manager or a store. [check] asks the appliance for its newest build at most every [CHECK_EVERY_MS] (an
 * explicit check ignores that) and offers it when its version code is above [currentVersionCode]. [download]
 * keeps the APK in [dir] (app-private), resumes a broken download with a `Range` request, and accepts the file
 * only when its size and SHA-256 match the release. Installing is Android's: its package installer asks the
 * user and refuses a build signed by another key, so a hostile file on the server can't replace the app.
 * Files for this version or older are removed, so an installed update doesn't linger on the phone.
 */
class AppUpdates(
    private val dir: File,
    private val api: () -> AppReleaseApi?,
    private val currentVersionCode: Long,
    private val nowUtcMs: () -> Long = System::currentTimeMillis,
) {
    private val lock = Mutex()
    private val state = MutableStateFlow<AppUpdateState>(AppUpdateState.None)
    private val stamp = File(dir, "checked.json")

    val current: StateFlow<AppUpdateState> get() = state.asStateFlow()

    @Serializable
    private data class Checked(val atUtcMs: Long, val release: AppRelease? = null)

    /** Asks the server, unless it was asked within [CHECK_EVERY_MS] and [force] is false. */
    suspend fun check(force: Boolean = false): AppUpdateState = lock.withLock {
        runInterruptible(Dispatchers.IO) { checkBlocking(force) }
    }

    private fun checkBlocking(force: Boolean): AppUpdateState {
        dir.mkdirs()
        sweep()
        val last = read()
        val release = if (!force && last != null && nowUtcMs() - last.atUtcMs in 0 until CHECK_EVERY_MS) {
            last.release
        } else {
            val client = api() ?: return state.value
            when (val r = client.release()) {
                is ApiFailure -> return state.value          // offline: keep what we knew
                is ApiResult.Ok -> r.value.also { write(Checked(nowUtcMs(), it)) }
            }
        }
        val next = when {
            release == null || !acceptable(release) || release.versionCode <= currentVersionCode -> AppUpdateState.None
            else -> apkFor(release).takeIf { verified(it, release) }?.let { AppUpdateState.Ready(release, it) }
                ?: AppUpdateState.Available(release)
        }
        state.value = next
        return next
    }

    /** Downloads [release]'s APK (resuming a partial one) and checks it. */
    suspend fun download(release: AppRelease): DownloadResult = lock.withLock {
        runInterruptible(Dispatchers.IO) { downloadBlocking(release) }
    }

    private fun downloadBlocking(release: AppRelease): DownloadResult {
        if (!acceptable(release)) return DownloadResult.Corrupt
        val client = api() ?: return DownloadResult.Failed(ApiFailure.NoCredential)
        dir.mkdirs()
        val target = apkFor(release)
        if (verified(target, release)) return ready(release, target)
        val part = File(dir, target.name + ".part")
        val have = part.length().takeIf { part.isFile && it in 1 until release.size } ?: 0L
        if (have == 0L) part.delete()
        var size = 0L
        val r = client.apk(have) { input, partial ->
            val append = partial && have > 0
            size = if (append) have else 0L
            FileOutputStream(part, append).use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    size += n
                    if (size > release.size) throw IOException("the APK is longer than the release says")
                    out.write(buf, 0, n)
                    state.value = AppUpdateState.Available(release, size.toFloat() / release.size)
                }
            }
        }
        if (r is ApiFailure) {
            // Keep a partial file to resume, unless it can't be right.
            state.value = AppUpdateState.Available(release)
            if (size > release.size) {
                part.delete()
                return DownloadResult.Corrupt
            }
            if (r !is ApiFailure.Network) part.delete()
            return DownloadResult.Failed(r)
        }
        if (!verified(part, release) || !part.renameTo(target)) {
            part.delete()
            state.value = AppUpdateState.Available(release)
            return DownloadResult.Corrupt
        }
        return ready(release, target)
    }

    private fun ready(release: AppRelease, apk: File): DownloadResult {
        state.value = AppUpdateState.Ready(release, apk)
        return DownloadResult.Ok(apk)
    }

    /** Removes downloads for this version or older (an update that has been installed) and stray parts. */
    private fun sweep() {
        dir.listFiles()?.forEach { f ->
            val code = NAME.matchEntire(f.name)?.groupValues?.get(1)?.toLongOrNull() ?: return@forEach
            if (code <= currentVersionCode) f.delete()
        }
    }

    private fun apkFor(r: AppRelease) = File(dir, "rscribe-${r.versionCode}.apk")

    private fun verified(f: File, r: AppRelease): Boolean {
        if (!f.isFile || f.length() != r.size) return false
        val digest = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) } == r.sha256
    }

    private fun read(): Checked? = stamp.takeIf { it.isFile }?.let {
        runCatching { FieldVoiceJson.decodeFromString(Checked.serializer(), it.readText()) }.getOrNull()
    }

    private fun write(c: Checked) {
        val tmp = File(dir, stamp.name + ".part")
        tmp.writeText(FieldVoiceJson.encodeToString(Checked.serializer(), c))
        if (!tmp.renameTo(stamp)) throw IOException("can't write the update check")
    }

    companion object {
        /** How often the phone asks on its own: twice a day is plenty for a build the admin copies in by hand. */
        const val CHECK_EVERY_MS = 12L * 60 * 60 * 1000
        /** A phone build is tens of MB; anything far larger is not ours. */
        const val MAX_BYTES = 500L * 1024 * 1024
        private val SHA = Regex("^[0-9a-f]{64}$")
        private val NAME = Regex("^rscribe-(\\d{1,10})\\.apk(\\.part)?$")

        fun acceptable(r: AppRelease) = r.versionCode > 0 && r.size in 1..MAX_BYTES && SHA.matches(r.sha256)
    }
}
