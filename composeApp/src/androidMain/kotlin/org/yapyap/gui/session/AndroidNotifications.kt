package org.yapyap.gui.session

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationManagerCompat
import org.yapyap.gui.state.roomKey
import org.yapyap.protocol.RoomId

/**
 * The Android notification plumbing shared by message, call and node-service notifications: channel creation, one
 * place for notification ids and launch intents, and the room intent format [RoomIntents] reads back.
 */
internal object AndroidNotifications {
    const val MESSAGE_NOTIFICATION_ID = 1
    const val CALL_NOTIFICATION_ID = 2
    const val NODE_NOTIFICATION_ID = 3
    const val UPDATE_NOTIFICATION_ID = 4
    const val FRIEND_REQUEST_NOTIFICATION_ID = 5
    const val MISSING_MESSAGES_NOTIFICATION_ID = 6
    const val ROOM_URI_SCHEME = "yapyap-room"

    fun createChannel(
        context: Context,
        id: String,
        importance: Int,
        nameRes: Int,
        descriptionRes: Int,
        configure: NotificationChannelCompat.Builder.() -> Unit = {},
    ) {
        val builder = NotificationChannelCompat.Builder(id, importance)
            .setName(context.getString(nameRes))
            .setDescription(context.getString(descriptionRes))
        builder.configure()
        NotificationManagerCompat.from(context).createNotificationChannel(builder.build())
    }

    private fun launcherActivity(context: Context): Intent =
        checkNotNull(context.packageManager.getLaunchIntentForPackage(context.packageName)) {
            "The app has no launcher activity"
        }

    /** Opens the app's launcher activity, for a notification that names no room. */
    fun appLaunchIntent(context: Context): PendingIntent =
        PendingIntent.getActivity(context, 0, launcherActivity(context), PendingIntent.FLAG_IMMUTABLE)

    /**
     * Opens the launcher activity with [action] on [roomId]: an existing one gets it through `onNewIntent`. The room
     * rides in the intent's data, so each room and action keeps its own pending intent.
     */
    fun launcherIntent(context: Context, action: String, roomId: RoomId): PendingIntent {
        val intent = Intent(action, roomUri(roomId))
            .setComponent(launcherActivity(context).component)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    fun roomUri(roomId: RoomId): Uri = Uri.fromParts(ROOM_URI_SCHEME, roomKey(roomId), null)
}
