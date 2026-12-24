package fieldvoice.capture.sdk

import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * No remote start (10 §0 item 2, F11): `CaptureService` is started only by [CaptureIntents] — from a
 * visible Activity (Start shift) or its own notification's PendingIntents. This scans every main
 * source of the Android app so a new start path (a receiver, FCM handler, worker, widget…) fails the
 * build until it is reviewed. The app's `checkDebugMergedManifest` task checks the manifest side
 * (service not exported, no intent filter, no dataSync).
 */
class CaptureStartPathsTest {
    private val root = generateSequence(File("").absoluteFile) { it.parentFile }
        .first { File(it, "settings.gradle.kts").isFile && File(it, "capture-sdk").isDirectory }

    private val mainSources: List<File> = root.listFiles()!!.filter { it.isDirectory && it.name != "build-logic" }
        .flatMap { m -> File(m, "src/main").walkTopDown().filter { it.isFile && (it.extension == "kt" || it.extension == "java") }.toList() }

    private val startApis = Regex("""\b(startForegroundService|startService|bindService|getForegroundService|PendingIntent\.getService|actionStartService)\s*\(""")
    private val intentsFile = "capture-sdk/src/main/kotlin/fieldvoice/capture/sdk/CaptureIntents.kt"

    private fun rel(f: File) = f.relativeTo(root).path

    @Test fun `only CaptureIntents starts, binds or wraps a service`() {
        assertTrue(mainSources.size > 20, "source scan found too little: ${mainSources.size}")
        val offenders = mainSources.filter { startApis.containsMatchIn(it.readText()) }.map(::rel)
        assertEquals(listOf(intentsFile), offenders)
    }

    @Test fun `CaptureIntents starts the service only from an Activity or as an immutable notification PendingIntent`() {
        val text = File(root, intentsFile).readText()
        // startForegroundService is called once, inside the function that takes the visible Activity.
        val fg = Regex("""fun (\w+)\(([^)]*)\)[^{]*\{([^}]*)startForegroundService""").findAll(text).toList()
        assertEquals(1, fg.size, "one startForegroundService call")
        assertEquals("startShift", fg[0].groupValues[1])
        assertTrue(fg[0].groupValues[2].contains("from: Activity"), "startShift must take the visible Activity: ${fg[0].groupValues[2]}")
        // Every service PendingIntent is immutable and limited to the notification's actions.
        val pis = Regex("""PendingIntent\.getService\(([^;]*?)\)\s*\n""", RegexOption.DOT_MATCHES_ALL).findAll(text).toList()
        assertEquals(1, pis.size, "one PendingIntent factory")
        assertTrue("FLAG_IMMUTABLE" in pis[0].groupValues[1])
        assertTrue("require(action in NOTIFICATION_ACTIONS)" in text)
        assertTrue("ACTION_START_SHIFT" !in CaptureIntents.NOTIFICATION_ACTIONS)
    }

    @Test fun `nothing references CaptureService outside the SDK's own start and host code`() {
        val allowed = setOf(
            intentsFile,
            "capture-sdk/src/main/kotlin/fieldvoice/capture/sdk/CaptureService.kt",
            "capture-sdk/src/main/kotlin/fieldvoice/capture/sdk/CaptureSdk.kt",
        )
        val refs = mainSources.filter { Regex("""\bCaptureService\b""").containsMatchIn(it.readText()) }.map(::rel).toSet()
        val extra = refs - allowed
        if (extra.isNotEmpty()) fail("CaptureService referenced from $extra: route starts through CaptureIntents")
    }

    /**
     * Every background handler (push, broadcast, tile, widget, media session, worker). Each was reviewed:
     * none starts capture. A new one fails this test until it is reviewed and listed (08 §8.3).
     */
    private val reviewedHandlers = mapOf(
        // T2.7: only posts the "Start shift" notification (F12); T2.9: or waits for startup recovery to post it.
        "capture-sdk/src/main/kotlin/fieldvoice/capture/sdk/SystemEventsReceiver.kt" to "boot",
        // Red team: battery, thermal and clock readings, registered by the running capture service only. They
        // can pause or seal a report (the reducer's guards) and log a clock change; none starts capture.
        "capture-sdk/src/main/kotlin/fieldvoice/capture/sdk/EnvironmentReceivers.kt" to "environment",
        // T2.7: opens the visible trampoline with startActivityAndCollapse; Stop goes to the running service.
        "capture-sdk/src/main/kotlin/fieldvoice/capture/sdk/ShiftTileService.kt" to "tile",
        // T2.7: off by default; toggles recording in a running shift only.
        "capture-sdk/src/main/kotlin/fieldvoice/capture/sdk/MediaButtonTrigger.kt" to "media",
        // T2.7: Start shift is an activity action to the trampoline; the rest go to the running service.
        "ui-components/src/main/kotlin/fieldvoice/ui/widget/ShiftWidget.kt" to "widget",
        // T2.6: uploads one Session's package with the upload-only client; never touches capture.
        "sync/src/main/kotlin/fieldvoice/sync/upload/SessionSyncWorker.kt" to "worker",
        // Red team: CancelSessionWorker sends DELETE for a discarded Session with the upload client. Never starts capture.
        "sync/src/main/kotlin/fieldvoice/sync/upload/SessionCanceller.kt" to "cancel worker",
        // Red team (round 2): DiscardSessionWorker POSTs the discard of a trashed sealed Session (its manifest and
        // JWS, no audio) with the upload client. Never starts capture.
        "sync/src/main/kotlin/fieldvoice/sync/upload/SessionDiscarder.kt" to "discard worker",
        // T2.9: SweepWorker runs recovery and posts "Tap to resume" (its tap opens the trampoline);
        // RetentionWorker deletes files. Neither starts capture.
        "capture-sdk/src/main/kotlin/fieldvoice/capture/sdk/work/MaintenanceWork.kt" to "maintenance",
        // T4.2: GET /result into Room and a content-free notification that opens the launcher activity.
        "sync/src/main/kotlin/fieldvoice/sync/result/FetchResultWorker.kt" to "fetch",
        // T4.5: POSTs review revisions with the read client and posts a content-free conflict notice
        // that opens the launcher activity. Never touches capture.
        "sync/src/main/kotlin/fieldvoice/sync/review/RevisionOutboxWorker.kt" to "revisions",
        // Rscribe T7.6: POSTs the scouter's transcript checks with the read client. Never touches capture.
        "sync/src/main/kotlin/fieldvoice/sync/check/SubmissionOutboxWorker.kt" to "checks",
        // T5.18: POSTs the stored, content-free metrics with the upload client and deletes them. Nothing else.
        "sync/src/main/kotlin/fieldvoice/sync/metrics/MetricsExporter.kt" to "metrics",
        // T6.10: PUTs the queued fault photos with the upload client, then shreds them. Never touches capture.
        "sync/src/main/kotlin/fieldvoice/sync/photos/PhotoOutbox.kt" to "photos",
        // T6.18: GETs the guide manifest and files with the read client and writes them to its own folder.
        "sync/src/main/kotlin/fieldvoice/sync/guides/GuideSyncWorker.kt" to "guides",
        // Rscribe T8.3: GETs the basemap, assets and the crew's zones with the read client into its own folder.
        "sync/src/main/kotlin/fieldvoice/sync/map/OfflineMapWorker.kt" to "offline map",
        // Rscribe T8.11: the package installer's status for an app update. Opens Android's own install prompt or
        // shows a toast; not exported (only this app's PendingIntent reaches it). Never touches capture.
        "app-fieldcrew/src/main/kotlin/fieldvoice/app/fieldcrew/update/AppInstaller.kt" to "app update",
    )

    private val handlerApis = Regex("""\b(FirebaseMessagingService|BroadcastReceiver|TileService|JobService|Worker|CoroutineWorker|ListenableWorker|GlanceAppWidgetReceiver|ActionCallback|MediaSession)\b""")

    @Test fun `no unreviewed push, broadcast, tile, widget or media handler exists`() {
        val found = mainSources.filter { f -> handlerApis.containsMatchIn(f.readText()) }.map(::rel).toSet()
        assertEquals(reviewedHandlers.keys, found)
    }

    @Test fun `background handlers never start a shift themselves`() {
        // They may reach the trampoline (an activity the user sees) or CaptureSdk.handle (which never
        // starts the service), but not the start APIs or the intent factory's start path.
        val forbidden = Regex("""\b(CaptureSdk\.startShift|CaptureIntents\.startShift|ACTION_START_SHIFT|startForegroundService)\b""")
        for (path in reviewedHandlers.keys) {
            val text = File(root, path).readText()
            assertTrue(!forbidden.containsMatchIn(text), "$path starts a shift: ${forbidden.find(text)?.value}")
        }
        // The boot receiver doesn't even open the trampoline: it only posts the notification.
        val boot = File(root, reviewedHandlers.entries.single { it.value == "boot" }.key).readText()
        assertTrue("postStartShiftPrompt" in boot)
        assertTrue(Regex("""\bstartActivity""").find(boot) == null, "the boot receiver opens an activity")
    }

    @Test fun `only the trampoline and the app's own screen call startShift`() {
        val callers = mainSources.filter { Regex("""CaptureSdk\.startShift\(""").containsMatchIn(it.readText()) }.map(::rel).toSet()
        assertEquals(
            setOf(
                "capture-sdk/src/main/kotlin/fieldvoice/capture/sdk/StartShiftTrampolineActivity.kt",
                "app-fieldcrew/src/main/kotlin/fieldvoice/app/fieldcrew/MainActivity.kt",
            ),
            callers,
        )
    }
}
