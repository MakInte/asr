package fieldvoice.app.fieldcrew.push

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import fieldvoice.capture.sdk.CaptureSdk

/**
 * FCM's entry point (08 §6.6, 10 §7.4, T4.2). Not exported: only this app's Firebase receiver starts it.
 * It hands the data message to [CaptureSdk.push], which acts only on `{"t": "sync"}` by enqueueing result
 * fetches. No network I/O here, no notification from the message itself, and nothing that can start
 * capture, the service or an activity (10 §0 item 2).
 */
class FieldVoiceMessagingService : FirebaseMessagingService() {
    override fun onMessageReceived(message: RemoteMessage) {
        // FCM's delivered priority: high means "something to review", so fetch with expedited work (08 F9).
        CaptureSdk.push.onMessage(message.data, highPriority = message.priority == RemoteMessage.PRIORITY_HIGH)
    }

    override fun onNewToken(token: String) {
        CaptureSdk.push.onNewToken(token)
    }
}
