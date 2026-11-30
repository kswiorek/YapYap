package org.yapyap.gui.session

import org.yapyap.gui.platform.loadAppIcon
import java.awt.GraphicsEnvironment
import java.awt.SystemTray
import java.awt.TrayIcon

actual fun platformNotificationSink(): NotificationSink =
    if (GraphicsEnvironment.isHeadless() || !SystemTray.isSupported()) NotificationSink.NoOp else TrayNotificationSink

/** Shows notifications as balloons of one tray icon, added on first use; stays silent if the tray refuses it. */
private object TrayNotificationSink : NotificationSink {
    private val trayIcon: TrayIcon? by lazy {
        runGuarded {
            loadAppIcon()?.let { TrayIcon(it).apply { isImageAutoSize = true }.also(SystemTray.getSystemTray()::add) }
        }.getOrNull()
    }

    override fun notify(title: String, body: String) {
        trayIcon?.displayMessage(title, body, TrayIcon.MessageType.INFO)
    }
}
