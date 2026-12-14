package fieldvoice.core.security

import java.io.File
import java.io.IOException

/**
 * The read gate's settings (10 §4.4, §6.6). Org settings; these are the compiled defaults until
 * managed config (10 §9) delivers them.
 */
data class ReadGateConfig(
    /** Content screens need the device credential or a strong biometric after this long idle (default 5 min). */
    val idleMs: Long = 5 * 60_000L,
    /** Content screens lock after this long without server contact, until the phone reaches it (default 7 days). */
    val offlineLockMs: Long = 7 * DAY_MS,
) {
    init {
        require(idleMs in MIN_IDLE_MS..MAX_IDLE_MS) { "idleMs out of range: $idleMs" }
        require(offlineLockMs >= DAY_MS) { "offlineLockMs under a day: $offlineLockMs" }
    }

    /** The gate key's Keystore timeout, in whole seconds. */
    val keyTimeoutSec: Int get() = (idleMs / 1000).toInt()

    companion object {
        const val DAY_MS = 24 * 60 * 60_000L
        const val MIN_IDLE_MS = 1_000L
        const val MAX_IDLE_MS = 60 * 60_000L
    }
}

/** What the Keystore said when the gate key was used (10 §4.4–4.5). */
enum class GateKeyResult {
    /** The token unwrapped: the user authenticated within the key's timeout. */
    OPEN,

    /** `UserNotAuthenticatedException`: ask for the device credential or a strong biometric. */
    NEEDS_AUTH,

    /** `KeyPermanentlyInvalidatedException`: a new biometric was enrolled or the lock screen was reset. */
    INVALIDATED,

    /** No secure lock screen, so an auth-bound key can't exist. */
    NO_LOCK_SCREEN,
}

/**
 * The Keystore half of the gate: a key bound to user authentication wraps a small token, so whether the
 * gate opens is decided by the Keystore and not by a stored boolean (10 §4.4).
 */
interface GateKey {
    /** Unwraps the token (creating key and token first if absent). Never throws for the four outcomes. */
    fun open(): GateKeyResult

    /** Drops the key and its token; the next [open] makes a new one (10 §4.5 re-enrolment). */
    fun reset()
}

/** When the phone last reached the server with a credential (10 §6.6). */
interface ServerContact {
    fun lastUtcMs(): Long?

    fun record(utcMs: Long)
}

/** [ServerContact] in one small file, so it survives restarts (written whole and renamed into place). */
class FileServerContact(private val file: File) : ServerContact {
    @Volatile private var cached: Long? = null

    override fun lastUtcMs(): Long? = cached ?: runCatching { file.readText().trim().toLong() }.getOrNull()?.also { cached = it }

    @Synchronized
    override fun record(utcMs: Long) {
        if ((cached ?: lastUtcMs() ?: Long.MIN_VALUE) >= utcMs) return
        cached = utcMs
        try {
            file.parentFile?.mkdirs()
            val tmp = File(file.path + ".tmp")
            tmp.writeText(utcMs.toString())
            if (!tmp.renameTo(file)) throw IOException("rename failed")
        } catch (_: IOException) {
            // Best effort: the next successful request writes it again.
        }
    }
}

/** Why content screens are closed. */
sealed interface GateState {
    data object Open : GateState

    /** Ask for the PIN, pattern, password or a strong biometric ([reenrolled]: the old key was invalidated). */
    data class NeedsAuth(val reenrolled: Boolean = false) : GateState

    /** No server contact for [sinceMs]: closed until the phone reaches the server; a PIN doesn't open it. */
    data class Offline(val sinceMs: Long) : GateState

    /** The device has no secure lock screen; the worker must set one. */
    data object NoLockScreen : GateState
}

/**
 * The read gate for content screens: report list, transcript, playback, map (10 §4.4, §6.6). Capture,
 * upload and the hands-free voice review never ask it; only screens that show content do.
 *
 * Every opening is the Keystore's decision ([GateKey.open]). Once open, the gate stays open while the
 * worker keeps using the screens ([touch]) and closes after [ReadGateConfig.idleMs] without use; the key's
 * own timeout is the same length, so after an idle period the Keystore refuses until the user authenticates
 * again. Separately, no server contact for [ReadGateConfig.offlineLockMs] closes the gate whatever the key
 * says, until a request with a credential succeeds; a phone that never reached the server (not enrolled)
 * has nothing a remote wipe could reach, so that rule waits for the first contact.
 */
class ReadGate(
    private val key: GateKey,
    private val contact: ServerContact,
    private val config: () -> ReadGateConfig = { ReadGateConfig() },
    private val nowUtcMs: () -> Long = System::currentTimeMillis,
    /** Monotonic, for the idle window (wall-clock changes mustn't extend it). */
    private val nowMonoMs: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private var openUntilMono: Long? = null

    /** The current state; asks the Keystore only when the idle window has run out. */
    @Synchronized
    fun state(): GateState {
        val cfg = config()
        offline(cfg)?.let { openUntilMono = null; return it }
        val now = nowMonoMs()
        openUntilMono?.let { if (now < it) return GateState.Open }
        openUntilMono = null
        return when (key.open()) {
            GateKeyResult.OPEN -> GateState.Open.also { openUntilMono = now + cfg.idleMs }
            GateKeyResult.NEEDS_AUTH -> GateState.NeedsAuth()
            GateKeyResult.NO_LOCK_SCREEN -> GateState.NoLockScreen
            GateKeyResult.INVALIDATED -> {
                // 10 §4.5: never reuse an invalidated key. A new one needs the credential again.
                key.reset()
                when (key.open()) {
                    GateKeyResult.OPEN -> GateState.Open.also { openUntilMono = now + cfg.idleMs }
                    GateKeyResult.NO_LOCK_SCREEN -> GateState.NoLockScreen
                    else -> GateState.NeedsAuth(reenrolled = true)
                }
            }
        }
    }

    /** The worker used a content screen: an open gate stays open for another idle period. */
    @Synchronized
    fun touch() {
        val until = openUntilMono ?: return
        val now = nowMonoMs()
        openUntilMono = if (now < until) now + config().idleMs else null
    }

    /** Closes the gate now (sign-out, a wipe, or the worker's "Lock" action). */
    @Synchronized
    fun lock() {
        openUntilMono = null
    }

    private fun offline(cfg: ReadGateConfig): GateState.Offline? {
        val last = contact.lastUtcMs() ?: return null
        val since = nowUtcMs() - last
        return if (since > cfg.offlineLockMs) GateState.Offline(since) else null
    }
}
