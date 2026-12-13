package org.yapyap.gui.session

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import org.yapyap.YapYapApplication
import org.yapyap.composeapp.R
import org.yapyap.gui.state.roomKey
import org.yapyap.protocol.RoomId
import kotlin.uuid.Uuid

private const val MESSAGES_CHANNEL = "messages"
private const val MESSAGE_NOTIFICATION_ID = 1
private const val ACTION_OPEN_ROOM = "org.yapyap.action.OPEN_ROOM"
private const val ROOM_URI_SCHEME = "yapyap-room"

actual fun platformNotificationSink(): NotificationSink =
    AndroidNotificationSink(checkNotNull(YapYapApplication.appContext) { "The application has not been created" })

/**
 * Android's notifications, on the messages channel: one per room, which the room's next message replaces. Tapping
 * one opens the app on its room ([openRoomFrom]). Without the notification permission (Android 13+) nothing is
 * posted.
 */
class AndroidNotificationSink(private val context: Context) : NotificationSink {
    private val manager = NotificationManagerCompat.from(context)

    init {
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(MESSAGES_CHANNEL, NotificationManagerCompat.IMPORTANCE_HIGH)
                .setName(context.getString(R.string.channel_messages))
                .setDescription(context.getString(R.string.channel_messages_desc))
                .build(),
        )
    }

    override fun notify(roomId: RoomId, title: String, body: String, silent: Boolean) {
        if (!mayPost()) return
        val notification = NotificationCompat.Builder(context, MESSAGES_CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setSilent(silent)
            .setAutoCancel(true)
            .setContentIntent(openRoomIntent(roomId))
            .build()
        manager.notify(roomKey(roomId), MESSAGE_NOTIFICATION_ID, notification)
    }

    private fun mayPost(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED

    /**
     * Opens the launcher activity on [roomId]: an existing one gets it through `onNewIntent`. The room rides in the
     * intent's data, so each room keeps its own pending intent.
     */
    private fun openRoomIntent(roomId: RoomId): PendingIntent {
        val launcher = checkNotNull(context.packageManager.getLaunchIntentForPackage(context.packageName)) {
            "The app has no launcher activity"
        }
        val intent = Intent(ACTION_OPEN_ROOM, Uri.fromParts(ROOM_URI_SCHEME, roomKey(roomId), null))
            .setComponent(launcher.component)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}

/** Opens the room a tapped message notification names; any other intent, or one replayed from recents, is ignored. */
fun YapSession.openRoomFrom(intent: Intent) {
    if (intent.action != ACTION_OPEN_ROOM) return
    if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
    val id = intent.data?.takeIf { it.scheme == ROOM_URI_SCHEME }?.schemeSpecificPart ?: return
    runCatching { Uuid.parse(id) }.onSuccess { openRoom(RoomId(it)) }
}
