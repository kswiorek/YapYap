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
import javax.swing.SwingUtilities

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

    @DBusMemberName("CloseNotification")
    fun closeNotification(id: UInt32)
}

private fun desktopNotifications(): NotificationSink? {
    val bus = sessionBus?.takeIf { it.hasService(NOTIFICATIONS_BUS) } ?: return null
    val service = bus.getRemoteObject(NOTIFICATIONS_BUS, NOTIFICATIONS_OBJECT, FreedesktopNotifications::class.java)
    return DesktopNotificationSink(service)
}

private class DesktopNotificationSink(private val service: FreedesktopNotifications) : NotificationSink {
    /** The server's id of each room's notification of each kind, guarded by itself. */
    private val shown = mutableMapOf<Pair<NotificationKind, RoomId>, UInt32>()

    override fun notify(kind: NotificationKind, roomId: RoomId, content: NotificationContent) {
        val replaces = synchronized(shown) { shown[kind to roomId] ?: UInt32(0) }
        val hints: Map<String, Variant<*>> =
            if (content.silent) mapOf("suppress-sound" to Variant(true)) else emptyMap()
        // The body may be read as markup, so the message text is escaped; -1 keeps the server's timeout.
        runGuarded {
            service.notify(APP_NAME, replaces, "", content.title, escapeMarkup(content.body), emptyList(), hints, -1)
        }.getOrNull()?.let { id -> synchronized(shown) { shown[kind to roomId] = id } }
    }

    override fun clear(kind: NotificationKind, roomId: RoomId) {
        val id = synchronized(shown) { shown.remove(kind to roomId) } ?: return
        // The server answers with an error for one the user has dismissed.
        runGuarded { service.closeNotification(id) }
    }
}

/**
 * One tray icon, added on first use, showing each notification as its balloon; the AWT tray has no replace or
 * silent hint. AWT tray components are created, added and shown on the event dispatch thread; a failed creation
 * is retried on the next notification rather than disabling notifications for the process.
 */
private fun trayNotifications(): NotificationSink? {
    if (GraphicsEnvironment.isHeadless() || !SystemTray.isSupported()) return null
    val lock = Any()
    var trayIcon: TrayIcon? = null
    fun currentTrayIcon(): TrayIcon? = synchronized(lock) {
        trayIcon ?: createTrayIcon().also { if (it != null) trayIcon = it }
    }
    return object : NotificationSink {
        override fun notify(kind: NotificationKind, roomId: RoomId, content: NotificationContent) {
            currentTrayIcon()?.let { icon ->
                SwingUtilities.invokeLater { icon.displayMessage(content.title, content.body, TrayIcon.MessageType.INFO) }
            }
        }

        /** A balloon goes by itself and cannot be taken back. */
        override fun clear(kind: NotificationKind, roomId: RoomId) = Unit
    }
}

private fun createTrayIcon(): TrayIcon? = runGuarded {
    var icon: TrayIcon? = null
    val add = Runnable {
        icon = loadAppIcon()?.let { TrayIcon(it).apply { isImageAutoSize = true }.also(SystemTray.getSystemTray()::add) }
    }
    if (SwingUtilities.isEventDispatchThread()) add.run() else SwingUtilities.invokeAndWait(add)
    icon
}.getOrNull()

private fun escapeMarkup(text: String): String =
    text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
