package fieldvoice.ui.messages

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.github.takahirom.roborazzi.captureRoboImage
import fieldvoice.ui.theme.FieldVoiceTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals

/** Rscribe T7.17: the dispatch inbox. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h900dp-mdpi", sdk = [35])
class InboxScreenTest {
    @get:Rule val compose = createComposeRule()

    private val labels = InboxLabels(
        title = "Messages", back = "Back", empty = "No messages from dispatch.", urgent = "Urgent",
        acknowledge = "Got it", acknowledged = "Acknowledged", expired = "Expired", sending = "Sending",
        reply = "Reply", replyHint = "A short answer", send = "Send reply", yourReply = "Your reply",
        fromCrew = { f, c -> "$f · $c crew" },
    )

    private val items = listOf(
        InboxItem("msg_3", "Dana Ruiz", "North", "2:41 PM", "Wire down reported at Elm and 3rd. Hold the road until the crew arrives.", urgent = true, state = InboxItemState.UNREAD),
        InboxItem("msg_2", "Dana Ruiz", null, "1:15 PM", "Can you check the switch at Oak substation on your way back?", urgent = false, state = InboxItemState.ACKNOWLEDGED, sending = true),
        InboxItem("msg_1", "Sam Ito", "North", "9:05 AM", "Storm briefing at noon in the yard.", urgent = false, state = InboxItemState.ACKNOWLEDGED, reply = "On my way"),
        InboxItem("msg_0", "Sam Ito", null, "Yesterday 4:30 PM", "Roads closed east of the river.", urgent = false, state = InboxItemState.EXPIRED),
    )

    private fun show(list: List<InboxItem>, acked: MutableList<String> = mutableListOf(), replies: MutableList<Pair<String, String>> = mutableListOf()) =
        compose.setContent {
            FieldVoiceTheme {
                Surface(color = MaterialTheme.colorScheme.background) {
                    InboxScreen(list, labels, onAcknowledge = { acked += it }, onReply = { id, t -> replies += id to t }, onBack = {})
                }
            }
        }

    @Test fun `the inbox shows each state`() {
        show(items)
        compose.onNodeWithText("Dana Ruiz · North crew").assertExists()
        compose.onNodeWithText("Urgent").assertExists()
        compose.onNodeWithText("On my way").assertExists()
        compose.onNodeWithText("Expired").assertExists()
        compose.onRoot().captureRoboImage("src/test/screenshots/inbox.png")
    }

    @Test fun `the button acknowledges, and a reply goes only once it has text`() {
        val acked = mutableListOf<String>()
        val replies = mutableListOf<Pair<String, String>>()
        show(items, acked, replies)
        compose.onNodeWithTag(InboxTags.ack("msg_3")).performClick()
        assertEquals(listOf("msg_3"), acked)
        compose.onNodeWithTag(InboxTags.send("msg_2")).assertIsNotEnabled()
        compose.onNodeWithTag(InboxTags.replyField("msg_2")).performTextInput("  Checked, all clear ")
        compose.onNodeWithTag(InboxTags.send("msg_2")).assertIsEnabled().performClick()
        assertEquals(listOf("msg_2" to "Checked, all clear"), replies)
    }

    @Test fun `an empty inbox says so`() {
        show(emptyList())
        compose.onNodeWithText("No messages from dispatch.").assertExists()
    }
}
