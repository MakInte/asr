package fieldvoice.sync.upload

import fieldvoice.core.model.session.SessionLifecycle
import fieldvoice.storage.db.SessionRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Where upload work is asked for (08 §1.7 `UploadScheduler`). Thread-safe, never blocks the caller. */
interface UploadScheduler {
    /** A chunk was encoded or the Session was sealed: upload what's pending. [urgent] goes first. */
    fun kick(id: String, urgent: Boolean)

    /** Every Session with something to upload (connectivity back, startup, shift end). */
    fun kickAll()

    /** Sign-in or registration finished: Sessions held for a credential or an enrolment can go. */
    fun onCredentialsChanged() = kickAll()

    object None : UploadScheduler {
        override fun kick(id: String, urgent: Boolean) {}
        override fun kickAll() {}
    }
}

/**
 * The uploader inside the capture service (08 §3.5, F4): during a shift the app is already a foreground
 * service, so uploads run here and never wait for a job. On Android 16 a job that runs while our FGS runs
 * counts against the job runtime quota, so the WorkManager path would stall exactly when chunks should
 * stream (hazard fast path). One coroutine works through a queue, urgent Sessions first; each Session is
 * a [SessionUploader.syncOnce] under the [LeaseOwners.SERVICE] lease.
 *
 * Wi-Fi-only (08 §3.5): while [holdForWifi] says so, a Session that isn't urgent goes to [fallback] instead,
 * whose WorkManager request waits for an unmetered network. Urgent Sessions ignore it (T3.6).
 *
 * Retries back off here (exponential from [initialBackoffMs], or the server's `Retry-After`).
 * [close] at shift end (or service death) stops the loop and hands every Session with work left to
 * [fallback] (WorkManager), so nothing waits for the next shift.
 */
class InServiceUploader(
    private val uploader: SessionUploader,
    private val repo: SessionRepository,
    private val fallback: UploadScheduler,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val initialBackoffMs: Long = 10_000,
    private val maxBackoffMs: Long = 5 * 60_000,
    /** How long to wait before looking again at a Session the worker holds (the lease TTL). */
    private val leasedRecheckMs: Long = SessionRepository.LEASE_TTL_MS,
    private val log: (String) -> Unit = {},
    /** True while the worker chose Wi-Fi-only and the network is metered. */
    private val holdForWifi: () -> Boolean = { false },
) : UploadScheduler {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val lock = Any()
    /** Queued Session → urgent. */
    private val queue = LinkedHashMap<String, Boolean>()
    /** Sessions waiting for a retry timer, a lease, or a sign-in (handed off at [close]). */
    private val parked = HashMap<String, Boolean>()
    private val waitingForSignIn = HashSet<String>()
    private val timers = HashMap<String, Job>()
    private val failures = HashMap<String, Int>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var closed = false
    @Volatile var running: String? = null
        private set

    private val loop: Job = scope.launch { run() }

    override fun kick(id: String, urgent: Boolean) {
        if (closed) return fallback.kick(id, urgent)
        synchronized(lock) {
            if (id in waitingForSignIn) return // a kick doesn't bring a credential back
            queueLocked(id, urgent)
        }
        wake.trySend(Unit)
    }

    private fun queueLocked(id: String, urgent: Boolean) {
        timers.remove(id)?.cancel()
        parked.remove(id)
        queue[id] = (queue[id] ?: false) || urgent
    }

    override fun kickAll() {
        scope.launch {
            repo.inStatus(SessionLifecycle.UPLOADABLE).forEach { kick(it.id, it.urgentHint) }
        }
    }

    override fun onCredentialsChanged() {
        if (closed) return fallback.onCredentialsChanged()
        synchronized(lock) {
            waitingForSignIn.forEach { queueLocked(it, parked[it] ?: false) }
            waitingForSignIn.clear()
        }
        wake.trySend(Unit)
        kickAll()
    }

    /** Sessions queued or parked right now (tests and diagnostics). */
    fun pending(): Set<String> = synchronized(lock) { queue.keys + parked.keys }

    private suspend fun run() {
        while (scope.isActive) {
            val next = synchronized(lock) {
                (queue.entries.firstOrNull { it.value } ?: queue.entries.firstOrNull())?.also { queue.remove(it.key) }?.toPair()
            }
            if (next == null) {
                wake.receive()
                continue
            }
            val (id, queuedUrgent) = next
            // The hint may have come after the kick that queued it: Room says.
            val urgent = queuedUrgent || runCatching { repo.get(id)?.urgentHint }.getOrNull() == true
            if (!urgent && holdForWifi()) {
                fallback.kick(id, false)
                log("upload $id waits for Wi-Fi (handed to WorkManager)")
                continue
            }
            running = id
            val out = try {
                uploader.syncOnce(id, LeaseOwners.SERVICE)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SyncOutcome.Retry(null, "uploader crashed: ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                running = null
            }
            handle(id, urgent, out)
        }
    }

    private fun handle(id: String, urgent: Boolean, out: SyncOutcome) {
        when (out) {
            SyncOutcome.Done, SyncOutcome.MoreLater, is SyncOutcome.Failed -> synchronized(lock) { failures.remove(id) }
            is SyncOutcome.Retry -> {
                val n = synchronized(lock) { (failures[id] ?: 0).also { failures[id] = it + 1 } }
                val backoff = (initialBackoffMs shl n.coerceAtMost(16)).coerceAtMost(maxBackoffMs)
                later(id, urgent, maxOf(out.afterMs ?: 0, backoff))
                log("upload $id: retry in ${maxOf(out.afterMs ?: 0, backoff)} ms (${out.reason})")
            }
            SyncOutcome.Leased -> later(id, urgent, leasedRecheckMs)
            is SyncOutcome.WaitForSignIn -> synchronized(lock) {
                waitingForSignIn += id
                parked[id] = urgent
                log("upload $id waits for sign-in: ${out.reason}")
            }
        }
    }

    private fun later(id: String, urgent: Boolean, delayMs: Long) {
        synchronized(lock) {
            if (closed) return
            parked[id] = urgent
            timers.remove(id)?.cancel()
            timers[id] = scope.launch {
                delay(delayMs)
                synchronized(lock) { timers.remove(id) }
                kick(id, urgent)
            }
        }
    }

    /**
     * Shift end (or the service is going away): stop, then give everything with work left to [fallback].
     * A [SessionUploader.syncOnce] in flight is cancelled; its lease is released on the way out.
     */
    suspend fun close() {
        closed = true
        val (held, signIn) = synchronized(lock) {
            timers.values.forEach { it.cancel() }
            timers.clear()
            (queue + parked) to waitingForSignIn.toSet()
        }
        loop.cancelAndJoin()
        val rows = repo.inStatus(SessionLifecycle.UPLOADABLE).associate { it.id to it.urgentHint }
        (rows.keys + held.keys).forEach { id -> fallback.kick(id, rows[id] == true || held[id] == true) }
        log("upload hand-off to WorkManager: ${(rows.keys + held.keys).size} sessions (${signIn.size} waiting for sign-in)")
        scope.coroutineContext[Job]?.cancel()
    }
}
