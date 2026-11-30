package org.yapyap.gui.session

/** Outbound user-visible notification: the desktop's own notifications where the platform has them. */
fun interface NotificationSink {
    fun notify(title: String, body: String)

    object NoOp : NotificationSink {
        override fun notify(title: String, body: String) = Unit
    }
}

expect fun platformNotificationSink(): NotificationSink
