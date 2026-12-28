package org.yapyap.gui.session

import org.yapyap.protocol.RoomId
import kotlin.time.Instant

/**
 * Outbound user-visible notification: the platform's own notifications where it has them. The room is the one the
 * notification is about, so a platform that can act on a tap opens it.
 */
interface NotificationSink {
    fun notify(kind: NotificationKind, roomId: RoomId, content: NotificationContent)

    /** Takes the [kind] notification of [roomId] back, where the platform can; one that is gone already is no error. */
    fun clear(kind: NotificationKind, roomId: RoomId)

    object NoOp : NotificationSink {
        override fun notify(kind: NotificationKind, roomId: RoomId, content: NotificationContent) = Unit
        override fun clear(kind: NotificationKind, roomId: RoomId) = Unit
    }
}

/**
 * What a notification is about. A room shows one of each kind at a time: the next one of its kind replaces it, or adds
 * its messages to it where the platform can ([NotificationContent.conversation]).
 */
enum class NotificationKind {
    MESSAGE,
    FRIEND_REQUEST,

    /** A call rings; only where [CallSink] shows it as a notification like any other (a desktop). */
    CALL,

    /** The room has messages this device could not fetch before its run in the background ended. */
    MISSING_MESSAGES,
}

/**
 * What a notification shows.
 *
 * @property lockedBody shown in place of [body] on a locked screen, where the platform can tell; null shows [body]
 *   there too, unless the system hides it.
 * @property silent asks a platform that sounds its own notifications to stay quiet (the desktop plays its sound through
 *   [NotificationSound] instead).
 * @property update whether this only changes what the room's last notification of its kind says (a burst that has
 *   alerted already); otherwise it is news of its own, and must be seen even where the last one is still listed.
 * @property conversation the new messages one by one, for a platform that lists them; [title] and [body] are the last
 *   one's. Null for a notification of anything else.
 */
data class NotificationContent(
    val title: String,
    val body: String,
    val lockedBody: String? = null,
    val silent: Boolean = false,
    val update: Boolean = false,
    val conversation: ConversationContent? = null,
)

/**
 * The [messages] a notification adds to those its room's notification lists already, oldest first.
 *
 * @property roomName null for a room without a name, which goes by who writes in it.
 * @property group whether more than one other account may write in the room.
 */
data class ConversationContent(val roomName: String?, val group: Boolean, val messages: List<NotifiedMessage>)

data class NotifiedMessage(val sender: String, val text: String, val sentAt: Instant)

expect fun platformNotificationSink(): NotificationSink
