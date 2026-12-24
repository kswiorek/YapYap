package org.yapyap.gui.session

import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.annotations.DBusMemberName
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import org.yapyap.gui.platform.loadAppIcon
import org.yapyap.gui.platform.sessionBus
import org.yapyap.protocol.RoomId
import java.awt.GraphicsEnvironment
import java.awt.SystemTray
import java.awt.TrayIcon
import javax.swing.SwingUtilities
import kotlin.concurrent.thread

private const val NOTIFICATIONS_BUS = "org.freedesktop.Notifications"
private const val NOTIFICATIONS_OBJECT = "/org/freedesktop/Notifications"
private const val APP_NAME = "YapYap"

/**
 * Linux desktops get their own notifications over D-Bus; elsewhere a tray balloon (native on Windows and macOS). The
 * notification server need not run yet: the bus starts it on the first call, or the desktop does later on.
 */
actual fun platformNotificationSink(): NotificationSink =
    desktopNotifications() ?: trayNotifications() ?: NotificationSink.NoOp

@JvmSuppressWildcards
@DBusInterfaceName("org.freedesktop.Notifications")
interface FreedesktopNotifications : DBusInterface {
    /** Not named `notify`: dbus-java's proxies take a method of that name for [Object.notify] and never send the call. */
    @DBusMemberName("Notify")
    fun raise(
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
    val bus = sessionBus ?: return null
    val service = bus.getRemoteObject(NOTIFICATIONS_BUS, NOTIFICATIONS_OBJECT, FreedesktopNotifications::class.java)
    return DesktopNotificationSink(service)
}

/**
 * One notification per room and kind. Only a [NotificationContent.update] replaces the one shown: a server replaces
 * without any visual cue, so once the popup is gone (Plasma keeps it in its history) a replacement is never seen.
 * Anything else closes the old one and is raised anew.
 */
class DesktopNotificationSink(private val service: FreedesktopNotifications) : NotificationSink {
    /** The server's id of each room's notification of each kind, guarded by itself. */
    private val shown = mutableMapOf<Pair<NotificationKind, RoomId>, UInt32>()

    override fun notify(kind: NotificationKind, roomId: RoomId, content: NotificationContent) {
        if (!content.update) clear(kind, roomId)
        val replaces = synchronized(shown) { shown[kind to roomId] ?: UInt32(0) }
        val hints: Map<String, Variant<*>> =
            if (content.silent) mapOf("suppress-sound" to Variant(true)) else emptyMap()
        // The body may be read as markup, so the message text is escaped; -1 keeps the server's timeout.
        runGuarded {
            service.raise(APP_NAME, replaces, "", content.title, escapeMarkup(content.body), emptyList(), hints, -1)
        }.getOrNull()?.let { id -> synchronized(shown) { shown[kind to roomId] = id } }
    }

    override fun clear(kind: NotificationKind, roomId: RoomId) {
        val id = synchronized(shown) { shown.remove(kind to roomId) } ?: return
        // The server answers with an error for one the user has dismissed.
        runGuarded { service.closeNotification(id) }
    }
}

private fun trayNotifications(): NotificationSink? =
    if (GraphicsEnvironment.isHeadless() || !SystemTray.isSupported()) null else TrayNotificationSink()

/**
 * One tray icon, added on first use, showing each notification as its balloon; the AWT tray has no replace or
 * silent hint. AWT tray components are created, added and shown on the event dispatch thread; a failed creation
 * is retried on the next notification rather than disabling notifications for the process.
 */
class TrayNotificationSink : NotificationSink {
    private val lock = Any()
    private var trayIcon: TrayIcon? = null

    private fun currentTrayIcon(): TrayIcon? = synchronized(lock) {
        trayIcon ?: createTrayIcon().also { trayIcon = it }
    }

    /**
     * Adds the tray icon now. AWT registers with macOS's notification center when it is added, which is when macOS asks
     * the user to allow the app's notifications: better at the start than with the first message, which may be lost.
     */
    fun prepare() {
        // Off the event dispatch thread, which adding the icon waits for.
        thread(isDaemon = true, name = "yapyap-tray") { currentTrayIcon() }
    }

    override fun notify(kind: NotificationKind, roomId: RoomId, content: NotificationContent) {
        currentTrayIcon()?.let { icon ->
            SwingUtilities.invokeLater { icon.displayMessage(content.title, content.body, TrayIcon.MessageType.INFO) }
        }
    }

    /** A balloon goes by itself and cannot be taken back. */
    override fun clear(kind: NotificationKind, roomId: RoomId) = Unit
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
