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

actual fun platformNotificationSink(): NotificationSink =
    AndroidNotificationSink(checkNotNull(YapYapApplication.appContext) { "The application has not been created" })

/**
 * Android's notifications, on the messages channel: one per room, which the room's next message replaces. Tapping
 * one opens the app on its room ([RoomIntents.open]). Without the notification permission (Android 13+) nothing is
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
        if (!context.mayPostNotifications()) return
        val notification = NotificationCompat.Builder(context, MESSAGES_CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setSilent(silent)
            .setAutoCancel(true)
            .setContentIntent(RoomIntents.openIntent(context, roomId))
            .build()
        manager.notify(roomKey(roomId), MESSAGE_NOTIFICATION_ID, notification)
    }
}

/**
 * The intents that carry a room: a launcher-activity [PendingIntent] with an action and the room in its data, and
 * their reading back in the activity. Every reader goes through [roomFrom], so an intent replayed from recents is
 * ignored in one place.
 */
object RoomIntents {
    private const val ACTION_OPEN_ROOM = "org.yapyap.action.OPEN_ROOM"
    private const val ROOM_URI_SCHEME = "yapyap-room"

    /** Opens the launcher activity on [roomId] ([open]). */
    internal fun openIntent(context: Context, roomId: RoomId): PendingIntent =
        launcherIntent(context, ACTION_OPEN_ROOM, roomId)

    /**
     * Opens the launcher activity with [action] on [roomId]: an existing one gets it through `onNewIntent`. The room
     * rides in the intent's data, so each room and action keeps its own pending intent.
     */
    internal fun launcherIntent(context: Context, action: String, roomId: RoomId): PendingIntent {
        val launcher = checkNotNull(context.packageManager.getLaunchIntentForPackage(context.packageName)) {
            "The app has no launcher activity"
        }
        val intent = Intent(action, roomUri(roomId))
            .setComponent(launcher.component)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    internal fun roomUri(roomId: RoomId): Uri = Uri.fromParts(ROOM_URI_SCHEME, roomKey(roomId), null)

    /** Whether Android is replaying [intent] from recents, where its one-time grants and actions are gone. */
    internal fun isReplayed(intent: Intent): Boolean = intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0

    /** The room an intent built by [launcherIntent] or with [roomUri] names, if it carries [action], one, and is no replay. */
    internal fun roomFrom(intent: Intent, action: String): RoomId? {
        if (intent.action != action || isReplayed(intent)) return null
        val id = intent.data?.takeIf { it.scheme == ROOM_URI_SCHEME }?.schemeSpecificPart ?: return null
        return runCatching { RoomId(Uuid.parse(id)) }.getOrNull()
    }

    /** Opens the room a tapped message notification names; any other intent, or one replayed from recents, is ignored. */
    fun open(session: YapSession, intent: Intent) {
        roomFrom(intent, ACTION_OPEN_ROOM)?.let(session::openRoom)
    }
}

/** Whether this app may post notifications: from Android 13 the user grants it. */
internal fun Context.mayPostNotifications(): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
