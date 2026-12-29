package org.yapyap.gui.session

import android.Manifest
import android.app.KeyguardManager
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationCompat.MessagingStyle.Message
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

/** In the extras of a notification with a single message: that message, for the notification that adds the next one. */
private const val EXTRA_SENDER = "org.yapyap.message.SENDER"
private const val EXTRA_TEXT = "org.yapyap.message.TEXT"
private const val EXTRA_SENT_AT = "org.yapyap.message.SENT_AT"

/**
 * Android's notifications, on the messages channel: one per room and kind. A room's messages are listed under each other
 * with who sent them, until the notification is dismissed or cleared; any other kind's next one replaces it. A single
 * message is an ordinary notification, as Android draws a list taller than those even when it is folded. Tapping one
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
        val messages = content.conversation
            ?.let { withShown(kind, roomId, it.messages, hiddenAs = lockedBody.takeIf { locked }) }.orEmpty()
        val builder = NotificationCompat.Builder(context, MESSAGES_CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(content.title)
            .setContentText(body)
            .setStyle(
                content.conversation?.takeIf { messages.size > 1 }?.let { listStyle(it, messages) }
                    ?: NotificationCompat.BigTextStyle().bigText(body),
            )
            .addExtras(messages.singleOrNull()?.let(::extrasOf) ?: Bundle.EMPTY)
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
     * [added] after the messages the room's notification shows now. The system holds these, so they outlive this
     * process, and are gone once the user dismisses the notification. [hiddenAs] stands in for every text.
     */
    private fun withShown(
        kind: NotificationKind,
        roomId: RoomId,
        added: List<NotifiedMessage>,
        hiddenAs: String?,
    ): List<Message> {
        val shown = manager.activeNotifications
            .firstOrNull { it.tag == roomKey(roomId) && it.id == notificationId(kind) }
            ?.let { messagesOf(it.notification) }.orEmpty()
        // A process that ended before it noted what it showed shows that again at the next start.
        val new = added.filterNot { message ->
            shown.any {
                it.timestamp == message.sentAt.toEpochMilliseconds() && it.person?.name?.toString() == message.sender
            }
        }.map { message(it.sender, it.text.take(MAX_MESSAGE_CHARS), it.sentAt.toEpochMilliseconds()) }
        return (shown + new).map { if (hiddenAs == null) it else Message(hiddenAs, it.timestamp, it.person) }
    }

    /** The messages [notification] shows: its list's, or the single one in its extras. */
    private fun messagesOf(notification: Notification): List<Message> {
        NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)?.let { return it.messages }
        val sender = notification.extras.getString(EXTRA_SENDER) ?: return emptyList()
        val text = notification.extras.getString(EXTRA_TEXT) ?: return emptyList()
        return listOf(message(sender, text, notification.extras.getLong(EXTRA_SENT_AT)))
    }

    private fun extrasOf(message: Message): Bundle = Bundle().apply {
        putString(EXTRA_SENDER, message.person?.name?.toString())
        putString(EXTRA_TEXT, message.text?.toString())
        putLong(EXTRA_SENT_AT, message.timestamp)
    }

    private fun message(sender: String, text: String, sentAt: Long) =
        Message(text, sentAt, Person.Builder().setName(sender).build())

    private fun listStyle(conversation: ConversationContent, messages: List<Message>): NotificationCompat.MessagingStyle {
        // The style wants a name for the user, and shows it only at their own messages, which are never listed.
        val user = Person.Builder().setName(context.applicationInfo.loadLabel(context.packageManager)).build()
        val style = NotificationCompat.MessagingStyle(user)
            .setConversationTitle(conversation.roomName)
            .setGroupConversation(conversation.group || conversation.roomName != null)
        messages.forEach(style::addMessage)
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
