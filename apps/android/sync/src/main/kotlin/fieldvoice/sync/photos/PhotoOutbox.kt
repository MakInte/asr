package fieldvoice.sync.photos

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import fieldvoice.storage.PhotoFiles
import fieldvoice.storage.db.PhotoDao
import fieldvoice.storage.db.PhotoEntity
import fieldvoice.sync.api.ApiFailure
import fieldvoice.sync.api.ApiResult
import fieldvoice.sync.api.UploadClient
import fieldvoice.sync.trust.UploadTrust
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.TimeUnit

/** What one try at a photo did. */
sealed interface PhotoSend {
    /** The server has it; the phone's copy and its key are gone. */
    data object Sent : PhotoSend

    /** The server refused it for good ([code] is its problem code); the copy is shredded. */
    data class Refused(val code: String) : PhotoSend

    /** Offline or the server is down: kept, tried again later. */
    data class Retry(val reason: String) : PhotoSend

    /** No upload credential or enrolment yet: kept until the user signs in. */
    data object WaitForSignIn : PhotoSend
}

/**
 * The photo queue (plan 14 T6.10). A photo is sealed to disk and listed in Room the moment it is taken,
 * so it survives no signal, a dead battery and a reboot; it is then sent as `PUT /photos/{id}` with a
 * manifest signed by the device key. The server keeps the time and place from the manifest (never EXIF)
 * and checks the place against the trail. Sending is idempotent: the same manifest and bytes are replayed.
 *
 * An after photo pairs with this phone's latest **sent** before photo of the same fault; that choice is
 * made once and stored, so every retry signs the same manifest. Photos go out oldest first and the queue
 * stops at the first one that must wait, so a before photo always reaches the server ahead of its after.
 *
 * A photo taken during a recording (Rscribe T7.7) names its Session, which the server must know first:
 * until [sessionOpened] says the server accepted the Session's open, that photo (and any drawing on it) is
 * held. A held photo is skipped, not waited on, so the fault photos behind it still go.
 */
class PhotoOutbox(
    private val dao: () -> PhotoDao,
    private val files: PhotoFiles,
    private val client: () -> UploadClient?,
    private val trust: () -> UploadTrust?,
    private val deviceId: () -> String?,
    private val newId: () -> String,
    private val nowUtcMs: () -> Long = System::currentTimeMillis,
    /** Whether the server has the Session (its open was accepted); a photo of it waits until then. */
    private val sessionOpened: suspend (String) -> Boolean = { true },
    /** Called after a photo is queued; the app's schedules the worker. */
    private val onQueued: () -> Unit = {},
    private val log: (String) -> Unit = {},
) {
    private val lock = Mutex()

    /** Seals [image] (a JPEG) to disk and queues it. Returns the photo id. */
    suspend fun add(
        image: ByteArray,
        kind: PhotoKind,
        flagId: String?,
        sessionId: String? = null,
        takenAtUtcMs: Long,
        lat: Double,
        lon: Double,
        accM: Double?,
    ): String {
        require(image.isNotEmpty() && image.size <= MAX_BYTES) { "photo is empty or over ${MAX_BYTES / (1024 * 1024)} MiB" }
        require(flagId != null || sessionId != null) { "a photo belongs to a fault, a Session or both" }
        val id = newId()
        runInterruptible(Dispatchers.IO) { files.write(id, image) }
        dao().insert(
            PhotoEntity(
                id = id, flagId = flagId, sessionId = sessionId, kind = kind.wire, contentType = PhotoManifest.JPEG,
                sha256 = PhotoManifest.sha256Hex(image), size = image.size.toLong(), takenAtUtcMs = takenAtUtcMs,
                lat = lat, lon = lon, accM = accM, createdUtcMs = nowUtcMs(),
                // A before or during photo never pairs: nothing to resolve.
                pairResolved = kind != PhotoKind.AFTER,
            ),
        )
        onQueued()
        return id
    }

    /**
     * Queues a drawing over the photo [photoId] (T6.11): [png] is a transparent PNG of the marks, the photo's
     * size; the photo itself is kept as taken. It carries the photo's fault, kind, time and place, and goes
     * after the photo (the queue is oldest first). Null when there is no such photo on this phone.
     */
    suspend fun addDrawing(photoId: String, png: ByteArray): String? {
        require(png.isNotEmpty() && png.size <= MAX_BYTES) { "drawing is empty or over ${MAX_BYTES / (1024 * 1024)} MiB" }
        val photo = dao().get(photoId)?.takeIf { it.layer == PhotoEntity.LAYER_PHOTO } ?: return null
        val id = newId()
        runInterruptible(Dispatchers.IO) { files.write(id, png) }
        dao().insert(
            photo.copy(
                id = id, contentType = PhotoManifest.PNG, sha256 = PhotoManifest.sha256Hex(png), size = png.size.toLong(),
                createdUtcMs = maxOf(nowUtcMs(), photo.createdUtcMs + 1), state = PhotoEntity.STATE_PENDING,
                pairOf = null, pairResolved = true, attempts = 0, lastError = null, sentUtcMs = null,
                layer = PhotoEntity.LAYER_DRAWING, drawingOf = photoId,
            ),
        )
        onQueued()
        return id
    }

    /** Tries one photo now (the "Mark fixed" path). The earlier queue goes first, so a before photo is ahead of it. */
    suspend fun sendNow(id: String): PhotoSend = lock.withLock {
        for (row in dao().pending()) {
            if (held(row)) {
                if (row.id == id) return@withLock PhotoSend.Retry(SESSION_NOT_UPLOADED)
                continue
            }
            val r = sendOne(row)
            if (row.id == id) return@withLock r
            if (r is PhotoSend.Retry || r == PhotoSend.WaitForSignIn) return@withLock r
        }
        when (dao().get(id)?.state) {
            PhotoEntity.STATE_SENT -> PhotoSend.Sent
            PhotoEntity.STATE_REFUSED -> PhotoSend.Refused(dao().get(id)?.lastError ?: "refused")
            else -> PhotoSend.Refused("not_queued")
        }
    }

    /** Sends everything queued, oldest first; stops at the first photo that must wait. */
    suspend fun sendPending(): PhotoSend = lock.withLock {
        var held = false
        for (row in dao().pending()) {
            if (held(row)) { held = true; continue }
            when (val r = sendOne(row)) {
                is PhotoSend.Retry, PhotoSend.WaitForSignIn -> return@withLock r
                else -> Unit
            }
        }
        dao().prune(nowUtcMs() - KEEP_ROWS_MS)
        // A held photo asks the worker to come back: the Session's upload is on its way.
        if (held) PhotoSend.Retry(SESSION_NOT_UPLOADED) else PhotoSend.Sent
    }

    private suspend fun held(row: PhotoEntity): Boolean = row.sessionId?.let { !sessionOpened(it) } ?: false

    /** Whether the server has an after photo of [flagId] from this phone, which "Mark fixed" needs. */
    suspend fun hasSentAfter(flagId: String): Boolean =
        dao().forFlag(flagId).any { it.isPhoto && it.kind == PhotoKind.AFTER.wire && it.state == PhotoEntity.STATE_SENT }

    suspend fun pendingCount(): Int = dao().pendingCount()

    private suspend fun sendOne(queued: PhotoEntity): PhotoSend {
        val dao = dao()
        if (!files.exists(queued.id)) return refuse(queued.id, "image_missing")
        var row = queued
        if (!row.pairResolved) {
            val before = row.flagId?.let { flag ->
                dao.forFlag(flag).firstOrNull { it.isPhoto && it.kind == PhotoKind.BEFORE.wire && it.state == PhotoEntity.STATE_SENT }
            }
            dao.resolvePair(row.id, before?.id)
            row = row.copy(pairOf = before?.id, pairResolved = true)
        }
        val api = client() ?: return PhotoSend.WaitForSignIn
        val signer = trust() ?: return PhotoSend.WaitForSignIn
        val device = deviceId() ?: return PhotoSend.WaitForSignIn
        val image = runInterruptible(Dispatchers.IO) { files.read(row.id) }
        if (PhotoManifest.sha256Hex(image) != row.sha256) return refuse(row.id, "image_corrupt")
        val manifest = PhotoManifest(
            photoId = row.id, deviceId = device, sha256 = row.sha256, size = row.size, contentType = row.contentType,
            takenAtUtcMs = row.takenAtUtcMs, lat = row.lat, lon = row.lon, accM = row.accM,
            kind = PhotoKind.entries.first { it.wire == row.kind },
            flagId = row.flagId, sessionId = row.sessionId, pairOf = row.pairOf,
            layer = PhotoLayer.entries.first { it.wire == row.layer }, drawingOf = row.drawingOf,
        )
        val signature = signer.signPhotoManifest(manifest.jcs())
        val r = runInterruptible(Dispatchers.IO) { api.putPhoto(row.id, image, row.contentType, manifest.header(), signature) }
        return when (r) {
            is ApiResult.Ok -> {
                dao.sent(row.id, nowUtcMs())
                shred(row.id)
                log("photo ${row.id} sent (${r.value.trailCheck})")
                PhotoSend.Sent
            }
            ApiFailure.NoCredential, is ApiFailure.AuthRequired -> PhotoSend.WaitForSignIn
            is ApiFailure.Network -> retry(row.id, "network: ${r.cause.javaClass.simpleName}")
            is ApiFailure.Http ->
                if (r.retryable) retry(row.id, "http ${r.status}") else refuse(row.id, r.problem?.code ?: "http_${r.status}")
            // A 2xx we couldn't read: the server stored it. Don't send it again.
            is ApiFailure.BadResponse -> {
                dao.sent(row.id, nowUtcMs())
                shred(row.id)
                log("photo ${row.id}: bad response ${r.status}; treated as sent")
                PhotoSend.Sent
            }
        }
    }

    private suspend fun retry(id: String, reason: String): PhotoSend {
        dao().attempted(id, reason)
        return PhotoSend.Retry(reason)
    }

    private suspend fun refuse(id: String, code: String): PhotoSend {
        dao().refused(id, code)
        shred(id)
        log("photo $id refused: $code")
        return PhotoSend.Refused(code)
    }

    private suspend fun shred(id: String) {
        runCatching { runInterruptible(Dispatchers.IO) { files.shred(id) } }.onFailure { log("photo $id: shred failed: ${it.javaClass.simpleName}") }
    }

    private val PhotoEntity.isPhoto get() = layer == PhotoEntity.LAYER_PHOTO

    companion object {
        /** The server's limit (photos.py `MAX_PHOTO_BYTES`). */
        const val MAX_BYTES = 15 * 1024 * 1024

        /** Sent and refused rows are kept a month so "Mark fixed" can see an after photo went out. */
        const val KEEP_ROWS_MS = 30L * 24 * 60 * 60 * 1000

        /** Why a photo taken during a recording waits: the server doesn't have its Session yet (T7.7). */
        const val SESSION_NOT_UPLOADED = "session_not_uploaded"
    }
}

/** What [PhotoUploadWorker] needs, registered by `CaptureSdk.configure` (as for the other workers). */
object PhotoWorkers {
    @Volatile var outbox: (() -> PhotoOutbox)? = null
}

/** One unique work, `fv-photos`, once the phone is online (CONNECTED). Exponential backoff from 30 s. */
class PhotoUploadScheduler(private val workManager: () -> WorkManager) {
    fun kick() {
        workManager().enqueueUniqueWork(NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request())
    }

    companion object {
        const val NAME = "fv-photos"
        const val BACKOFF_S = 30L

        fun forContext(context: Context) = PhotoUploadScheduler { WorkManager.getInstance(context.applicationContext) }

        fun request(): OneTimeWorkRequest = OneTimeWorkRequestBuilder<PhotoUploadWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_S, TimeUnit.SECONDS)
            .build()
    }
}

class PhotoUploadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val outbox = PhotoWorkers.outbox?.invoke() ?: return Result.retry()
        return when (outbox.sendPending()) {
            PhotoSend.Sent, is PhotoSend.Refused -> Result.success()
            is PhotoSend.Retry, PhotoSend.WaitForSignIn -> Result.retry()
        }
    }
}
