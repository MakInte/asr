package fieldvoice.ui.security

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.captureRoboImage
import fieldvoice.core.security.GateState
import fieldvoice.ui.review.PRIMARY_TARGET
import fieldvoice.ui.review.Targets
import fieldvoice.ui.theme.FieldVoiceContrast
import fieldvoice.ui.theme.FieldVoiceTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h900dp-mdpi", sdk = [35])
class ReadGateLockedTest {
    @get:Rule val compose = createComposeRule()

    private val labels = ReadGateLabels(
        title = "Reports are locked",
        needsAuth = "Unlock with your fingerprint, PIN, pattern or password to see reports.",
        reenrolled = "Your fingerprints or screen lock changed. Unlock with your PIN, pattern or password.",
        unlock = "Unlock",
        noLockScreen = "Set a screen lock on this phone to see reports.",
        setScreenLock = "Set screen lock",
        offline = { "This phone hasn't reached the office server in $it days. Connect to the internet to see reports." },
        tryNow = "Try now",
        captureContinues = "Recording and sending reports keep working.",
        back = "Back",
        offlineWhy = "For security, reports on this phone lock after 7 days without reaching the office server.",
        whyTitle = "Why it locked",
        captureBlockedTitle = "Screen capture blocked",
        captureBlockedBody = "Screenshots, screen recording and the recent-apps preview don't show reports.",
    )
    private val clicks = mutableListOf<String>()

    private fun show(state: GateState, contrast: FieldVoiceContrast = FieldVoiceContrast.LIGHT, busy: Boolean = false) = compose.setContent {
        FieldVoiceTheme(contrast) {
            Surface(color = MaterialTheme.colorScheme.background) {
                ReadGateLocked(
                    state, labels,
                    onUnlock = { clicks += "unlock" }, onSetScreenLock = { clicks += "lock" },
                    onTryNow = { clicks += "try" }, onBack = { clicks += "back" }, busy = busy,
                )
            }
        }
    }

    @Test fun `needs auth offers unlock and back, 72 dp`() {
        show(GateState.NeedsAuth())
        compose.onNodeWithTag(ReadGateTags.UNLOCK).performClick()
        compose.onNodeWithTag(ReadGateTags.BACK).performClick()
        assertEquals(listOf("unlock", "back"), clicks)
        Targets.assertAtLeast(compose.onNodeWithTag(ReadGateTags.UNLOCK).fetchSemanticsNode(), PRIMARY_TARGET.value, "unlock")
        compose.onRoot().captureRoboImage("src/test/screenshots/read_gate_needs_auth.png")
    }

    @Test fun `a replaced key says why`() {
        show(GateState.NeedsAuth(reenrolled = true), FieldVoiceContrast.DARK)
        compose.onNodeWithText(labels.reenrolled).assertExists()
        compose.onRoot().captureRoboImage("src/test/screenshots/read_gate_reenrolled_dark.png")
    }

    @Test fun `offline counts whole days and a PIN isn't offered`() {
        show(GateState.Offline(8 * 24 * 60 * 60_000L + 5_000))
        compose.onNodeWithText(labels.offline(8)).assertExists()
        compose.onNodeWithText(labels.offlineWhy).assertExists()
        compose.onNodeWithTag(ReadGateTags.UNLOCK).assertDoesNotExist()
        compose.onNodeWithTag(ReadGateTags.TRY_NOW).performClick()
        assertEquals(listOf("try"), clicks)
        compose.onRoot().captureRoboImage("src/test/screenshots/read_gate_offline.png")
    }

    @Test fun `try now is off while a check-in runs`() {
        show(GateState.Offline(8 * 24 * 60 * 60_000L), busy = true)
        compose.onNodeWithTag(ReadGateTags.TRY_NOW).assertIsNotEnabled()
    }

    @Test fun `no lock screen asks for one`() {
        show(GateState.NoLockScreen, FieldVoiceContrast.HIGH)
        compose.onNodeWithTag(ReadGateTags.SET_LOCK).performClick()
        assertEquals(listOf("lock"), clicks)
        compose.onRoot().captureRoboImage("src/test/screenshots/read_gate_no_lock_screen_high.png")
    }
}
