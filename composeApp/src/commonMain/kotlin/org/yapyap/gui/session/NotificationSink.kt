package org.yapyap.gui.session

import org.yapyap.protocol.RoomId

/**
 * Outbound user-visible notification: the platform's own notifications where it has them. [roomId] is the room the
 * message came from, so a platform that can act on a tap opens it; [silent] asks a platform that sounds its own
 * notifications to stay quiet (the desktop plays its sound through [NotificationSound] instead).
 */
interface NotificationSink {
    fun notify(roomId: RoomId, title: String, body: String, silent: Boolean)

    /** Takes the notification of [roomId] back, where the platform can; one that is gone already is no error. */
    fun clear(roomId: RoomId)

    object NoOp : NotificationSink {
        override fun notify(roomId: RoomId, title: String, body: String, silent: Boolean) = Unit
        override fun clear(roomId: RoomId) = Unit
    }
}

expect fun platformNotificationSink(): NotificationSink
