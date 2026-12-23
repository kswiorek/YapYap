package org.yapyap.gui.session

import org.yapyap.protocol.RoomId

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

/** What a notification is about. A room shows one of each kind at a time; the next one of its kind replaces it. */
enum class NotificationKind {
    MESSAGE,
    FRIEND_REQUEST,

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
 */
data class NotificationContent(
    val title: String,
    val body: String,
    val lockedBody: String? = null,
    val silent: Boolean = false,
)

expect fun platformNotificationSink(): NotificationSink
