package fieldvoice.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Assignment
import androidx.compose.material3.MaterialTheme
import fieldvoice.ui.components.NavCard
import androidx.compose.material3.Surface
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.captureRoboImage
import com.github.takahirom.roborazzi.captureScreenRoboImage
import fieldvoice.capture.sdk.Preflight
import fieldvoice.capture.sdk.SessionSummary
import fieldvoice.capture.sdk.ShiftUiState
import fieldvoice.capture.sdk.UiPhase
import fieldvoice.ui.review.Targets
import fieldvoice.ui.theme.FieldVoiceContrast
import fieldvoice.ui.theme.FieldVoiceTheme
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.Locale
import java.util.TimeZone
import kotlin.test.assertEquals

/** The home screen (ShiftHome) off, listening and recording; captured like the review screens. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h900dp-mdpi", sdk = [35])
class ShiftHomeScreenshotTest {
    @get:Rule val compose = createComposeRule()

    private var stopped = 0
    private var photos = 0
    private var highContrastSet: Boolean? = null

    @Before fun fixedClock() {
        TimeZone.setDefault(TimeZone.getTimeZone("America/Chicago"))
        Locale.setDefault(Locale.US)
    }

    private fun show(
        state: ShiftUiState,
        preflight: Preflight = Preflight(emptyList(), emptyList()),
        contrast: FieldVoiceContrast = FieldVoiceContrast.LIGHT,
        noVoice: Boolean = false,
    ) = compose.setContent {
        FieldVoiceTheme(contrast) {
            Surface(color = MaterialTheme.colorScheme.background) {
                ShiftHome(
                    state = state,
                    sessions = HomeFixtures.SESSIONS,
                    preflight = preflight,
                    labels = HomeFixtures.LABELS,
                    elapsedRealtimeMs = { 72_000L },
                    highContrast = contrast == FieldVoiceContrast.HIGH,
                    onHighContrast = { highContrastSet = it },
                    onGrantPermissions = {}, onStartShift = {}, onRecord = {}, onStopRecording = {}, onStopShift = { stopped++ },
                    onPhoto = { photos++ },
                    noVoice = noVoice,
                    urgentSessions = setOf(HomeFixtures.SESSIONS.first().id),
                    // The app's way to its reports, under "Navigate".
                    afterActions = {
                        NavCard("Reports", onClick = {}, subtitle = "2 ready to review", icon = Icons.AutoMirrored.Outlined.Assignment, badge = 2)
                    },
                )
            }
        }
    }

    @Test fun `off`() {
        show(ShiftUiState(UiPhase.OFF))
        capture("home_off")
    }

    @Test fun `off with permissions missing`() {
        show(ShiftUiState(UiPhase.OFF), Preflight(listOf("android.permission.RECORD_AUDIO", "android.permission.POST_NOTIFICATIONS"), emptyList()))
        compose.onNodeWithText("Needed before a shift: Microphone, Notifications").assertExists()
        capture("home_off_missing")
    }

    @Test fun `missing permissions are named once, an unknown one generically`() {
        val missing = listOf(
            "android.permission.ACCESS_FINE_LOCATION", "android.permission.ACCESS_COARSE_LOCATION", "android.permission.SOMETHING_NEW",
        )
        assertEquals("Location, a permission", ShiftHomeText.missing(missing, HomeFixtures.LABELS))
    }

    @Test fun `listening`() {
        show(ShiftUiState(UiPhase.LISTENING, shiftId = "sh1"))
        capture("home_listening")
    }

    @Test fun `recording`() {
        show(ShiftUiState(UiPhase.RECORDING, shiftId = "sh1", sessionId = "s9", recordingSinceElapsedMs = 0L))
        capture("home_recording")
    }

    @Test fun `recording high contrast`() {
        show(ShiftUiState(UiPhase.RECORDING, shiftId = "sh1", sessionId = "s9", recordingSinceElapsedMs = 0L), contrast = FieldVoiceContrast.HIGH)
        capture("home_recording_high")
    }

    @Test fun `a recording reads as words, never wire names or ids`() {
        show(ShiftUiState(UiPhase.OFF))
        compose.onNodeWithText("· 1 min 5 sec", substring = true).assertExists()
        compose.onNodeWithText("You pressed Record · You stopped it").assertExists()
        compose.onNodeWithText("Wake word · Stopped after you went quiet").assertExists()
        for (raw in listOf("wake_word", "app_button", "chunk", HomeFixtures.SESSIONS[0].id)) {
            compose.onAllNodesWithText(raw, substring = true).assertCountEquals(0)
        }
        val odd = HomeFixtures.SESSIONS[0].copy(trigger = "system", endReason = "something_new")
        assertEquals("Started by the app", ShiftHomeText.howItWent(odd, HomeFixtures.LABELS))
    }

    @Test fun `a photo can be taken while recording, and only then (T7_7)`() {
        show(ShiftUiState(UiPhase.RECORDING, shiftId = "sh1", sessionId = "s9", recordingSinceElapsedMs = 0L))
        compose.onNodeWithTag(ShiftHomeTags.PHOTO).assertTextEquals("Take a photo").performClick()
        assertEquals(1, photos)
    }

    @Test fun `no photo button while only listening`() {
        show(ShiftUiState(UiPhase.LISTENING, shiftId = "sh1"))
        compose.onNodeWithTag(ShiftHomeTags.PHOTO).assertDoesNotExist()
    }

    @Test fun `stop shift asks first, and keep listening keeps it on`() {
        show(ShiftUiState(UiPhase.RECORDING, shiftId = "sh1", sessionId = "s9", recordingSinceElapsedMs = 0L))
        compose.onNodeWithTag(ShiftHomeTags.STOP_SHIFT).performScrollTo().performClick()
        assertEquals(0, stopped)
        compose.onNodeWithText("Listening stops until you start a new shift.").assertExists()
        captureScreenRoboImage("src/test/screenshots/home_stop_shift_confirm.png")
        compose.onNodeWithText("Keep listening").performClick()
        compose.onNodeWithText("Stop your shift?").assertDoesNotExist()
        assertEquals(0, stopped)
        compose.onNodeWithTag(ShiftHomeTags.STOP_SHIFT).performScrollTo().performClick()
        compose.onNodeWithTag(ShiftHomeTags.STOP_SHIFT_CONFIRM).performClick()
        assertEquals(1, stopped)
    }

    @Test fun `high contrast is a setting on the home screen`() {
        show(ShiftUiState(UiPhase.OFF))
        compose.onNodeWithTag(ShiftHomeTags.HIGH_CONTRAST).performScrollTo().assertIsOff().performClick()
        assertEquals(true, highContrastSet)
    }

    @Test fun `no offline voice is a warning in the settings (T7_9)`() {
        show(ShiftUiState(UiPhase.OFF), noVoice = true)
        compose.onNodeWithTag(ShiftHomeTags.VOICE_WARNING).performScrollTo().assertExists()
        compose.onNodeWithText(HomeFixtures.LABELS.voiceWarning, substring = true).assertExists()
        captureScreenRoboImage("src/test/screenshots/home_no_voice.png")
    }

    @Test fun `with a voice there is no warning`() {
        show(ShiftUiState(UiPhase.OFF))
        compose.onNodeWithTag(ShiftHomeTags.VOICE_WARNING).assertDoesNotExist()
    }

    private fun capture(name: String) {
        Targets.assertAllClickable(compose)
        compose.onRoot().captureRoboImage("src/test/screenshots/$name.png")
    }
}

object HomeFixtures {
    /** 2026-12-15 9:19 AM Central. */
    private const val T0 = 1_797_347_940_000L

    val SESSIONS = listOf(
        SessionSummary("01JF0000000000000000000002", "sh1", T0 + 40 * 60_000L, 23_000L, 1, "wake_word", "silence_timeout"),
        SessionSummary("01JF0000000000000000000001", "sh1", T0, 65_000L, 3, "app_button", "button"),
    )

    val LABELS = ShiftHomeLabels(
        off = "Shift not started", listening = "Shift on", recording = "Recording", paused = "Listening paused",
        startShift = "Start shift", stopShift = "Stop shift", record = "Record", stopRecording = "Stop recording",
        grantPermissions = "Allow these", missingPrefix = "Needed before a shift:",
        locationWarning = "Location is off: reports will have no position.",
        sessionsTitle = "Waiting to send", noSessions = "Nothing waiting. Your reports are under Reports.",
        pause = "Pause 15 min", resume = "Resume",
        hazard = "Hazard", markUrgent = "Mark urgent", urgent = "Urgent. Sending while you record.",
        photo = "Take a photo",
        wifiOnly = "Upload on Wi-Fi only (urgent reports always send)",
        startedBy = mapOf("app_button" to "You pressed Record", "wake_word" to "Wake word"),
        startedOther = "Started by the app",
        endedBy = mapOf("button" to "You stopped it", "silence_timeout" to "Stopped after you went quiet"),
        duration = { if (it >= 60) "${it / 60} min ${it % 60} sec" else "$it sec" },
        urgentSession = "Urgent",
        permissionNames = mapOf(
            "android.permission.RECORD_AUDIO" to "Microphone",
            "android.permission.POST_NOTIFICATIONS" to "Notifications",
            "android.permission.ACCESS_FINE_LOCATION" to "Location",
            "android.permission.ACCESS_COARSE_LOCATION" to "Location",
        ),
        permissionOther = "a permission",
        stopShiftTitle = "Stop your shift?",
        stopShiftBody = "Listening stops until you start a new shift.",
        keepListening = "Keep listening",
        highContrast = "High contrast (for bright sunlight)",
        appTitle = "Rscribe",
        detailOff = "Start your shift to report by voice",
        detailListening = "Ready to record voice notes or hazards",
        detailRecording = "Recording your report",
        detailPaused = "Listening is paused",
        conflictsTitle = "Update conflict", actionNeeded = "Action needed",
        sessionsNote = "Urgent recordings upload while you're talking. Others wait for Wi-Fi if that setting is on.",
        navigateTitle = "Navigate", settingsTitle = "Settings",
        voiceWarning = "No offline voice on this phone: prompts play as tones and show on screen.",
    )
}
