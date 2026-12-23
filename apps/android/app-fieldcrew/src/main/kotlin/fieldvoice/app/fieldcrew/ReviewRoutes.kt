package fieldvoice.app.fieldcrew

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import fieldvoice.capture.sdk.CaptureSdk
import fieldvoice.capture.sdk.review.QueueSnapshot
import fieldvoice.capture.sdk.review.ReportPhase
import fieldvoice.core.model.ReportId
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.review.Revision
import kotlinx.coroutines.launch
import fieldvoice.core.model.session.TrailPoint
import fieldvoice.ui.review.NetworkKind
import fieldvoice.ui.review.CheckTranscriptScreen
import fieldvoice.ui.review.PlaybackCommand
import fieldvoice.ui.review.QueueScreen
import fieldvoice.ui.review.ReviewScreen

/** Where the app is (T4.6): home, the queue, or one report under review with the rest of a "Review all" run. */
sealed interface Route {
    data object Home : Route
    data object Queue : Route
    data object Support : Route
    data object Faults : Route
    data object Guides : Route
    data object Briefing : Route
    /** Rscribe T7.17: dispatch messages. */
    data object Messages : Route
    /** Rscribe T8.3: the offline territory map. */
    data object Map : Route
    data class Review(val reportId: String, val next: List<String> = emptyList()) : Route
    /** Rscribe T7.6: a Session's transcript to check before its report is made. */
    data class Check(val sessionId: String) : Route

    companion object {
        /** A saveable form (rememberSaveable keeps strings). */
        fun encode(r: Route): String = when (r) {
            Home -> "home"
            Queue -> "queue"
            Support -> "support"
            Faults -> "faults"
            Guides -> "guides"
            Briefing -> "briefing"
            Messages -> "messages"
            Map -> "map"
            is Review -> "review:" + (listOf(r.reportId) + r.next).joinToString(",")
            is Check -> "check:" + r.sessionId
        }

        fun decode(s: String): Route = when {
            s == "queue" -> Queue
            s == "support" -> Support
            s == "faults" -> Faults
            s == "guides" -> Guides
            s == "briefing" -> Briefing
            s == "messages" -> Messages
            s == "map" -> Map
            s.startsWith("review:") -> s.removePrefix("review:").split(',').filter { it.isNotEmpty() }
                .let { ids -> if (ids.isEmpty()) Home else Review(ids.first(), ids.drop(1)) }
            s.startsWith("check:") -> s.removePrefix("check:").takeIf { it.isNotEmpty() }?.let(::Check) ?: Home
            else -> Home
        }
    }
}

@Composable
fun QueueRoute(go: (Route) -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val snapshot by remember { CaptureSdk.reviewQueue() }.collectAsState(QueueSnapshot(emptyList(), null))
    var wifiOnly by remember { mutableStateOf(CaptureSdk.wifiOnlyUploads) }
    BackHandler { go(Route.Home) }
    QueueScreen(
        snapshot = snapshot,
        network = remember(snapshot) { network(context) },
        wifiOnly = wifiOnly,
        nowUtcMs = System.currentTimeMillis(),
        onOpen = { go(Route.Review(it)) },
        onReviewAll = {
            val ids = snapshot.needsReview.mapNotNull { it.report?.reportId }
            if (ids.isNotEmpty()) go(Route.Review(ids.first(), ids.drop(1)))
        },
        onConfirmSelected = { reports ->
            reports.forEach { r ->
                CaptureSdk.submitReview(
                    Revision.Confirm(CaptureSdk.newRevisionId(), ReportId(r.reportId), r.version, implicit = false, escalate = false, via = Revision.Via.SCREEN),
                )
            }
        },
        // The 04 §2.4 escape hatch: turns the Wi-Fi-only setting off (the home screen turns it back on).
        onSendOnMobileData = { wifiOnly = false; CaptureSdk.wifiOnlyUploads = false },
        onClose = { go(Route.Home) },
        modifier = modifier,
    )
}

@Composable
fun ReviewRoute(route: Route.Review, go: (Route) -> Unit, modifier: Modifier = Modifier) {
    val view by remember(route.reportId) { CaptureSdk.review(route.reportId) }.collectAsState(null)
    val player = remember(route.reportId) { CaptureSdk.playback() }
    DisposableEffect(player) { onDispose { player.release() } }
    val playback by player.state.collectAsState()
    val session = view?.sessionId
    val track by produceState(emptyList<TrailPoint>(), session) {
        value = session?.let { runCatching { CaptureSdk.reviewTrail(SessionId(it)) }.getOrDefault(emptyList()) }.orEmpty()
    }
    LaunchedEffect(session) { session?.let { runCatching { player.load(SessionId(it)) } } }

    val back = { go(if (route.next.isEmpty()) Route.Queue else Route.Review(route.next.first(), route.next.drop(1))) }
    BackHandler { go(Route.Queue) }

    // "Review all": once this report is decided, the next one opens.
    var opened by remember(route.reportId) { mutableStateOf<ReportPhase?>(null) }
    LaunchedEffect(view?.phase) {
        val p = view?.phase ?: return@LaunchedEffect
        if (opened == null) opened = p
        else if (opened == ReportPhase.NEEDS_REVIEW && p != ReportPhase.NEEDS_REVIEW && route.next.isNotEmpty()) back()
    }

    val v = view ?: return
    ReviewScreen(
        view = v,
        playback = playback,
        track = track,
        newId = CaptureSdk::newRevisionId,
        onRevision = CaptureSdk::submitReview,
        onPlayback = { c ->
            when (c) {
                is PlaybackCommand.PlayFrom -> player.playFrom(c.ms)
                PlaybackCommand.Pause -> player.pause()
                is PlaybackCommand.SeekBy -> player.seekBy(c.ms)
                is PlaybackCommand.Speed -> player.setSpeed(c.x)
            }
        },
        onClose = { go(Route.Queue) },
        modifier = modifier,
    )
}

/**
 * "Check transcript" (Rscribe T7.6). The check goes into the outbox; the screen then says it is on its
 * way, and the report it makes shows in Reports. Back goes home, where the checks card is.
 */
@Composable
fun CheckRoute(route: Route.Check, go: (Route) -> Unit, modifier: Modifier = Modifier) {
    val view by remember(route.sessionId) { CaptureSdk.check(route.sessionId) }.collectAsState(null)
    val driving by CaptureSdk.driving.collectAsState()
    val scope = rememberCoroutineScope()
    BackHandler { go(Route.Home) }
    val v = view ?: return
    CheckTranscriptScreen(
        view = v,
        driving = driving,
        onSubmit = { check, keep -> scope.launch { CaptureSdk.submitCheck(route.sessionId, check, keep) } },
        onClose = { go(Route.Home) },
        modifier = modifier,
    )
}

private fun network(context: Context): NetworkKind {
    val cm = context.getSystemService(ConnectivityManager::class.java) ?: return NetworkKind.NONE
    val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return NetworkKind.NONE
    return when {
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> NetworkKind.WIFI
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) -> NetworkKind.MOBILE
        else -> NetworkKind.NONE
    }
}
