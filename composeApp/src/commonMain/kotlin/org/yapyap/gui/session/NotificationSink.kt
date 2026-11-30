package org.yapyap.gui.session

/** Outbound user-visible notification (desktop: system tray balloon). */
interface NotificationSink {
    fun notify(title: String, body: String)

    object NoOp : NotificationSink {
        override fun notify(title: String, body: String) = Unit
    }
}

expect fun platformNotificationSink(): NotificationSink
