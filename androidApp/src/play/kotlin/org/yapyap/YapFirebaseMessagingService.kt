package org.yapyap

import android.util.Log
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

private const val TAG = "YapYapPush"

/**
 * Receives what FCM delivers for this app's Firebase project: a gateway's high-priority wake, and a new token, which
 * [AndroidPushManager] publishes as this device's push target. Runs on FCM's own thread.
 */
class YapFirebaseMessagingService : FirebaseMessagingService() {
    private val app get() = application as YapYapApplication

    /**
     * FCM sends a high-priority message as normal, and so later in Doze, when the app's high-priority messages have not
     * led to a notification: the two priorities show that.
     */
    override fun onMessageReceived(message: RemoteMessage) {
        val handling = app.background.onPushWake()
        Log.i(
            TAG,
            "Push wake through FCM: $handling; delivered at " +
                "${priority(message.priority)} priority, sent at ${priority(message.originalPriority)}",
        )
    }

    /** FCM dropped wakes it had stored for too long, or too many: something may be waiting. */
    override fun onDeletedMessages() {
        Log.i(TAG, "FCM dropped stored push wakes: ${app.background.onPushWake()}")
    }

    /** The token is a capability and is never logged. Deprecated with the token flow ([PlayFcmBridge] says why). */
    @Suppress("OVERRIDE_DEPRECATION")
    override fun onNewToken(token: String) {
        app.push.onFcmTokenRefreshed()
    }

    private fun priority(value: Int): String = when (value) {
        RemoteMessage.PRIORITY_HIGH -> "high"
        RemoteMessage.PRIORITY_NORMAL -> "normal"
        else -> "unknown"
    }
}
