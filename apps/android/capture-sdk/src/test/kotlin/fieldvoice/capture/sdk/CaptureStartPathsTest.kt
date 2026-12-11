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

    private val startApis = Regex("""\b(startForegroundService|startService|bindService|getForegroundService|PendingIntent\.getService)\s*\(""")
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

    @Test fun `no push or broadcast handler exists that could start capture`() {
        val handlers = Regex("""(FirebaseMessagingService|BroadcastReceiver|TileService|JobService|Worker)\b""")
        val found = mainSources.filter { f -> handlers.containsMatchIn(f.readText()) }.map(::rel)
        // When one is added (T2.6 worker, T2.7 FCM, T3.x tile/widget), it must not start capture: it may
        // only post a "Start shift" notification (08 §8.3). Review it, then list it here.
        assertEquals(emptyList(), found)
    }
}
