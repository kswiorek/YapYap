package org.yapyap.gui.session

import org.yapyap.protocol.RoomId

/**
 * Outbound user-visible notification: the platform's own notifications where it has them. [roomId] is the room the
 * message came from, so a platform that can act on a tap opens it; [silent] asks a platform that sounds its own
 * notifications to stay quiet (the desktop plays its sound through [NotificationSound] instead).
 */
interface NotificationSink {
    fun notify(kind: NotificationKind, roomId: RoomId, title: String, body: String, silent: Boolean)

    /** Takes the [kind] notification of [roomId] back, where the platform can; one that is gone already is no error. */
    fun clear(kind: NotificationKind, roomId: RoomId)

    object NoOp : NotificationSink {
        override fun notify(kind: NotificationKind, roomId: RoomId, title: String, body: String, silent: Boolean) = Unit
        override fun clear(kind: NotificationKind, roomId: RoomId) = Unit
    }
}

/** What a notification is about. A room shows one of each kind at a time; the next one of its kind replaces it. */
enum class NotificationKind { MESSAGE, FRIEND_REQUEST }

expect fun platformNotificationSink(): NotificationSink
