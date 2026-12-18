package org.yapyap.gui.session

import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.annotations.DBusMemberName
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import org.yapyap.gui.platform.hasService
import org.yapyap.gui.platform.loadAppIcon
import org.yapyap.gui.platform.sessionBus
import org.yapyap.protocol.RoomId
import java.awt.GraphicsEnvironment
import java.awt.SystemTray
import java.awt.TrayIcon

private const val NOTIFICATIONS_BUS = "org.freedesktop.Notifications"
private const val NOTIFICATIONS_OBJECT = "/org/freedesktop/Notifications"
private const val APP_NAME = "YapYap"

/** Linux desktops get their own notifications over D-Bus; elsewhere a tray balloon (native on Windows and macOS). */
actual fun platformNotificationSink(): NotificationSink =
    desktopNotifications() ?: trayNotifications() ?: NotificationSink.NoOp

@JvmSuppressWildcards
@DBusInterfaceName("org.freedesktop.Notifications")
interface FreedesktopNotifications : DBusInterface {
    @DBusMemberName("Notify")
    fun notify(
        appName: String,
        replacesId: UInt32,
        appIcon: String,
        summary: String,
        body: String,
        actions: List<String>,
        hints: Map<String, Variant<*>>,
        expireTimeout: Int,
    ): UInt32
}

private fun desktopNotifications(): NotificationSink? {
    val bus = sessionBus?.takeIf { it.hasService(NOTIFICATIONS_BUS) } ?: return null
    val service = bus.getRemoteObject(NOTIFICATIONS_BUS, NOTIFICATIONS_OBJECT, FreedesktopNotifications::class.java)
    val shown = mutableMapOf<RoomId, UInt32>()
    return NotificationSink { roomId, title, body, silent ->
        val replaces = synchronized(shown) { shown[roomId] ?: UInt32(0) }
        val hints: Map<String, Variant<*>> =
            if (silent) mapOf("suppress-sound" to Variant(true)) else emptyMap()
        // The body may be read as markup, so the message text is escaped; -1 keeps the server's timeout.
        runGuarded {
            service.notify(APP_NAME, replaces, "", title, escapeMarkup(body), emptyList(), hints, -1)
        }.getOrNull()?.let { id -> synchronized(shown) { shown[roomId] = id } }
    }
}

/** One tray icon, added on first use, showing each notification as its balloon; the AWT tray has no replace or silent hint. */
private fun trayNotifications(): NotificationSink? {
    if (GraphicsEnvironment.isHeadless() || !SystemTray.isSupported()) return null
    val trayIcon by lazy {
        runGuarded {
            loadAppIcon()?.let { TrayIcon(it).apply { isImageAutoSize = true }.also(SystemTray.getSystemTray()::add) }
        }.getOrNull()
    }
    return NotificationSink { _, title, body, _ -> trayIcon?.displayMessage(title, body, TrayIcon.MessageType.INFO) }
}

private fun escapeMarkup(text: String): String =
    text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
