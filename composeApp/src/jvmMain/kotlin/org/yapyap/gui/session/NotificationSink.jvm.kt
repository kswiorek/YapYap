package org.yapyap.gui.session

import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.annotations.DBusMemberName
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.messages.DBusSignal
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import org.yapyap.gui.desktop.AwtTrayIcon
import org.yapyap.gui.platform.sessionBus
import org.yapyap.protocol.RoomId
import kotlin.concurrent.thread

private const val NOTIFICATIONS_BUS = "org.freedesktop.Notifications"
private const val NOTIFICATIONS_OBJECT = "/org/freedesktop/Notifications"
private const val APP_NAME = "YapYap"

/** The action a click on the notification itself invokes. */
private const val OPEN_ACTION = "default"

/** The action and its name, for the few servers that show it as a button. */
private val OPEN_ON_CLICK = listOf(OPEN_ACTION, APP_NAME)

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

    /** The user clicked the notification [id] ([OPEN_ACTION]) or a button of it. */
    class ActionInvoked(path: String, val id: UInt32, val action: String) : DBusSignal(path, id, action)

    /** Comes before [ActionInvoked] on desktops that let a window come forward only with a [token] of theirs. */
    class ActivationToken(path: String, val id: UInt32, val token: String) : DBusSignal(path, id, token)
}

private fun desktopNotifications(): NotificationSink? {
    val bus = sessionBus ?: return null
    val service = bus.getRemoteObject(NOTIFICATIONS_BUS, NOTIFICATIONS_OBJECT, FreedesktopNotifications::class.java)
    val sink = DesktopNotificationSink(service)
    runGuarded {
        bus.addSigHandler(FreedesktopNotifications.ActivationToken::class.java) { sink.onToken(it.id, it.token) }
        bus.addSigHandler(FreedesktopNotifications.ActionInvoked::class.java) {
            if (it.action == OPEN_ACTION) sink.onAction(it.id)
        }
    }
    return sink
}

/**
 * One notification per room and kind. Only a [NotificationContent.update] replaces the one shown: a server replaces
 * without any visual cue, so once the popup is gone (Plasma keeps it in its history) a replacement is never seen.
 * Anything else closes the old one and is raised anew.
 */
class DesktopNotificationSink(private val service: FreedesktopNotifications) : NotificationSink {
    /** Told the room of a notification the user clicked and the token that lets the window come forward, if one came. */
    @Volatile
    var onClick: (roomId: RoomId, activationToken: String?) -> Unit = { _, _ -> }

    /** The last token that came, and the notification it is for. Signals come one after another, on the bus's thread. */
    @Volatile
    private var token: Pair<UInt32, String>? = null

    /** The server's id of each room's notification of each kind, guarded by itself. */
    private val shown = mutableMapOf<Pair<NotificationKind, RoomId>, UInt32>()

    override fun notify(kind: NotificationKind, roomId: RoomId, content: NotificationContent) {
        if (!content.update) clear(kind, roomId)
        val replaces = synchronized(shown) { shown[kind to roomId] ?: UInt32(0) }
        val hints: Map<String, Variant<*>> =
            if (content.silent) mapOf("suppress-sound" to Variant(true)) else emptyMap()
        // The body may be read as markup, so the message text is escaped; -1 keeps the server's timeout.
        runGuarded {
            service.raise(APP_NAME, replaces, "", content.title, escapeMarkup(content.body), OPEN_ON_CLICK, hints, -1)
        }.getOrNull()?.let { id -> synchronized(shown) { shown[kind to roomId] = id } }
    }

    override fun clear(kind: NotificationKind, roomId: RoomId) {
        val id = synchronized(shown) { shown.remove(kind to roomId) } ?: return
        // The server answers with an error for one the user has dismissed.
        runGuarded { service.closeNotification(id) }
    }

    /** The server sent [token] for a click on its notification [id], which every program on the bus is told. */
    internal fun onToken(id: UInt32, token: String) {
        this.token = id to token
    }

    /** The user clicked the server's notification [id], maybe another program's. */
    internal fun onAction(id: UInt32) {
        val room = synchronized(shown) { shown.entries.firstOrNull { it.value == id } }?.key?.second ?: return
        onClick(room, token?.takeIf { it.first == id }?.second)
        token = null
    }
}

/** A notification of the app itself, about no room, over [bus]. */
fun raiseNotice(bus: DBusConnection, title: String, body: String) {
    runGuarded {
        bus.getRemoteObject(NOTIFICATIONS_BUS, NOTIFICATIONS_OBJECT, FreedesktopNotifications::class.java)
            .raise(APP_NAME, UInt32(0), "", title, escapeMarkup(body), emptyList(), emptyMap(), -1)
    }
}

private fun trayNotifications(): NotificationSink? = if (AwtTrayIcon.supported) TrayNotificationSink(AwtTrayIcon) else null

/**
 * Shows each notification as a balloon of the shared tray [icon], without the system's sound: the app plays its own when
 * there is one to play. The tray has no way to replace a balloon.
 */
class TrayNotificationSink(private val icon: AwtTrayIcon) : NotificationSink {
    /**
     * Adds the tray icon now. AWT registers with macOS's notification center when it is added, which is when macOS asks
     * the user to allow the app's notifications: better at the start than with the first message, which may be lost.
     */
    fun prepare() {
        // Off the event dispatch thread, which adding the icon waits for.
        thread(isDaemon = true, name = "yapyap-tray") { icon.get() }
    }

    override fun notify(kind: NotificationKind, roomId: RoomId, content: NotificationContent) {
        icon.showSilently(content.title, content.body)
    }

    /** A balloon goes by itself and cannot be taken back. */
    override fun clear(kind: NotificationKind, roomId: RoomId) = Unit
}

private fun escapeMarkup(text: String): String =
    text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
