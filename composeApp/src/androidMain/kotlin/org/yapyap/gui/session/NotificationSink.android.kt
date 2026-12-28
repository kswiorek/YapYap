package org.yapyap.gui.session

import android.Manifest
import android.app.KeyguardManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import org.yapyap.YapYapApplication
import org.yapyap.composeapp.R
import org.yapyap.gui.state.roomKey
import org.yapyap.protocol.RoomId
import kotlin.uuid.Uuid

private const val MESSAGES_CHANNEL = "messages"

/** Of one message in a notification: far more than Android shows, and all of its messages must fit one Binder call. */
private const val MAX_MESSAGE_CHARS = 1000

actual fun platformNotificationSink(): NotificationSink =
    AndroidNotificationSink(checkNotNull(YapYapApplication.appContext) { "The application has not been created" })

/**
 * Android's notifications, on the messages channel: one per room and kind. A room's messages are listed under each other
 * with who sent them, until the notification is dismissed or cleared; any other kind's next one replaces it. Tapping one
 * opens the app on its room ([RoomIntents.open]). Without the notification permission (Android 13+) nothing is
 * posted.
 */
class AndroidNotificationSink(private val context: Context) : NotificationSink {
    private val manager = NotificationManagerCompat.from(context)

    init {
        AndroidNotifications.createChannel(
            context,
            MESSAGES_CHANNEL,
            NotificationManagerCompat.IMPORTANCE_HIGH,
            R.string.channel_messages,
            R.string.channel_messages_desc,
        )
    }

    override fun notify(kind: NotificationKind, roomId: RoomId, content: NotificationContent) {
        if (!context.mayPostNotifications()) return
        // A dark screen locks after a delay, and shows the notification from then on.
        val locked = context.getSystemService<KeyguardManager>()?.isKeyguardLocked == true ||
                context.getSystemService<PowerManager>()?.isInteractive == false
        val lockedBody = content.lockedBody
        val body = if (locked && lockedBody != null) lockedBody else content.body
        val builder = NotificationCompat.Builder(context, MESSAGES_CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(content.title)
            .setContentText(body)
            .setStyle(
                content.conversation?.let { conversationStyle(kind, roomId, it, lockedBody.takeIf { locked }) }
                    ?: NotificationCompat.BigTextStyle().bigText(body),
            )
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setSilent(content.silent)
            .setAutoCancel(true)
            .setContentIntent(RoomIntents.openIntent(context, roomId))
        if (lockedBody != null) {
            // What the system shows once the phone is locked, when the user has it hide sensitive content.
            builder.setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPublicVersion(
                NotificationCompat.Builder(context, MESSAGES_CHANNEL)
                    .setSmallIcon(R.drawable.ic_notification)
                    .setContentTitle(content.title)
                    .setContentText(lockedBody)
                    .build(),
            )
        }
        manager.notify(roomKey(roomId), notificationId(kind), builder.build())
    }

    /**
     * [conversation]'s messages after those the room's notification shows now. The system holds these, so they outlive
     * this process, and are gone once the user dismisses the notification. [hiddenAs] stands in for every text.
     */
    private fun conversationStyle(
        kind: NotificationKind,
        roomId: RoomId,
        conversation: ConversationContent,
        hiddenAs: String?,
    ): NotificationCompat.MessagingStyle {
        val shown = manager.activeNotifications
            .firstOrNull { it.tag == roomKey(roomId) && it.id == notificationId(kind) }
            ?.let { NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(it.notification) }
            ?.messages.orEmpty()
        // A process that ended before it noted what it showed shows that again at the next start.
        val added = conversation.messages.filterNot { new ->
            shown.any { it.timestamp == new.sentAt.toEpochMilliseconds() && it.person?.name?.toString() == new.sender }
        }
        // The style wants a name for the user, and shows it only at their own messages, which are never listed.
        val user = Person.Builder().setName(context.applicationInfo.loadLabel(context.packageManager)).build()
        val style = NotificationCompat.MessagingStyle(user)
            .setConversationTitle(conversation.roomName)
            .setGroupConversation(conversation.group || conversation.roomName != null)
        shown.forEach { style.addMessage(hiddenAs ?: it.text, it.timestamp, it.person) }
        added.forEach {
            val sender = Person.Builder().setName(it.sender).build()
            style.addMessage(hiddenAs ?: it.text.take(MAX_MESSAGE_CHARS), it.sentAt.toEpochMilliseconds(), sender)
        }
        return style
    }

    override fun clear(kind: NotificationKind, roomId: RoomId) = manager.cancel(roomKey(roomId), notificationId(kind))

    private fun notificationId(kind: NotificationKind): Int = when (kind) {
        NotificationKind.MESSAGE -> AndroidNotifications.MESSAGE_NOTIFICATION_ID
        NotificationKind.FRIEND_REQUEST -> AndroidNotifications.FRIEND_REQUEST_NOTIFICATION_ID
        NotificationKind.CALL -> AndroidNotifications.CALL_NOTIFICATION_ID
        NotificationKind.MISSING_MESSAGES -> AndroidNotifications.MISSING_MESSAGES_NOTIFICATION_ID
    }
}

/**
 * The intents that carry a room: a launcher-activity [PendingIntent] with an action and the room in its data, and
 * their reading back in the activity. Every reader goes through [roomFrom], so an intent replayed from recents is
 * ignored in one place.
 */
object RoomIntents {
    private const val ACTION_OPEN_ROOM = "org.yapyap.action.OPEN_ROOM"

    /** Opens the launcher activity on [roomId] ([open]). */
    internal fun openIntent(context: Context, roomId: RoomId): PendingIntent =
        AndroidNotifications.launcherIntent(context, ACTION_OPEN_ROOM, roomId)

    /** Whether Android is replaying [intent] from recents, where its one-time grants and actions are gone. */
    internal fun isReplayed(intent: Intent): Boolean = intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0

    /** The room an intent built by [AndroidNotifications.launcherIntent] or with [AndroidNotifications.roomUri] names, if it carries [action], one, and is no replay. */
    internal fun roomFrom(intent: Intent, action: String): RoomId? {
        if (intent.action != action || isReplayed(intent)) return null
        val id = intent.data?.takeIf { it.scheme == AndroidNotifications.ROOM_URI_SCHEME }?.schemeSpecificPart ?: return null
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
