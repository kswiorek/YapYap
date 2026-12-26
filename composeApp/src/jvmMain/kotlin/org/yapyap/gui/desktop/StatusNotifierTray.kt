package org.yapyap.gui.desktop

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.freedesktop.dbus.Struct
import org.freedesktop.dbus.Tuple
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.annotations.DBusMemberName
import org.freedesktop.dbus.annotations.Position
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.interfaces.DBus
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.messages.DBusSignal
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import org.freedesktop.dbus.DBusPath
import org.yapyap.gui.platform.hasService
import org.yapyap.gui.platform.loadAppIcon
import org.yapyap.gui.platform.sessionBus
import org.yapyap.gui.session.raiseNotice
import org.yapyap.gui.session.runGuarded
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.nio.ByteBuffer
import kotlin.concurrent.thread

private const val WATCHER_BUS = "org.kde.StatusNotifierWatcher"
private const val WATCHER_OBJECT = "/StatusNotifierWatcher"
private const val ITEM_INTERFACE = "org.kde.StatusNotifierItem"
private const val MENU_INTERFACE = "com.canonical.dbusmenu"

/** The path desktops look for an item at when it registers by its bus name alone. */
private const val ITEM_OBJECT = "/StatusNotifierItem"
private const val MENU_OBJECT = "/MenuBar"
private const val MENU_SIGNATURE = "(ia{sv}av)"
private const val PIXMAPS_SIGNATURE = "a(iiay)"
private val ICON_SIZES = listOf(22, 32, 48, 64)

/** The desktop's register of tray icons; Plasma's, or an extension's on GNOME. */
@DBusInterfaceName(WATCHER_BUS)
interface StatusNotifierWatcher : DBusInterface {
    @DBusMemberName("RegisterStatusNotifierItem")
    fun registerItem(service: String)

    /** Something that shows the icons came up. */
    class StatusNotifierHostRegistered(path: String) : DBusSignal(path)
}

@DBusInterfaceName(ITEM_INTERFACE)
interface StatusNotifierItem : DBusInterface {
    @DBusMemberName("Activate")
    fun activate(x: Int, y: Int)

    @DBusMemberName("SecondaryActivate")
    fun secondaryActivate(x: Int, y: Int)

    @DBusMemberName("ContextMenu")
    fun contextMenu(x: Int, y: Int)

    @DBusMemberName("Scroll")
    fun scroll(delta: Int, orientation: String)
}

@JvmSuppressWildcards
@DBusInterfaceName(MENU_INTERFACE)
interface DBusMenu : DBusInterface {
    @DBusMemberName("GetLayout")
    fun getLayout(parentId: Int, recursionDepth: Int, propertyNames: List<String>): MenuLayoutReply<UInt32, MenuNode>

    @DBusMemberName("GetGroupProperties")
    fun getGroupProperties(ids: List<Int>, propertyNames: List<String>): List<MenuProperties>

    @DBusMemberName("GetProperty")
    fun getProperty(id: Int, name: String): Variant<*>

    @DBusMemberName("Event")
    fun event(id: Int, eventId: String, data: Variant<*>, timestamp: UInt32)

    @DBusMemberName("EventGroup")
    fun eventGroup(events: List<MenuEvent>): List<Int>

    @DBusMemberName("AboutToShow")
    fun aboutToShow(id: Int): Boolean

    @DBusMemberName("AboutToShowGroup")
    fun aboutToShowGroup(ids: List<Int>): MenuUpdates<List<Int>, List<Int>>
}

class MenuLayoutReply<A, B>(@field:Position(0) val revision: A, @field:Position(1) val layout: B) : Tuple()

class MenuUpdates<A, B>(@field:Position(0) val needUpdate: A, @field:Position(1) val unknownIds: B) : Tuple()

@JvmSuppressWildcards
class MenuNode(
    @field:Position(0) val id: Int,
    @field:Position(1) val properties: Map<String, Variant<*>>,
    @field:Position(2) val children: List<Variant<*>>,
) : Struct()

@JvmSuppressWildcards
class MenuProperties(
    @field:Position(0) val id: Int,
    @field:Position(1) val properties: Map<String, Variant<*>>,
) : Struct()

@JvmSuppressWildcards
class MenuEvent(
    @field:Position(0) val id: Int,
    @field:Position(1) val eventId: String,
    @field:Position(2) val data: Variant<*>,
    @field:Position(3) val timestamp: UInt32,
) : Struct()

class IconPixmap(
    @field:Position(0) val width: Int,
    @field:Position(1) val height: Int,
    @field:Position(2) val argb: ByteArray,
) : Struct()

/** Read-only D-Bus properties of one [propertiesOf] interface. */
abstract class ReadOnlyProperties(private val propertiesOf: String) : Properties {
    protected abstract val values: Map<String, Variant<*>>

    @Suppress("UNCHECKED_CAST")
    override fun <A : Any?> Get(interfaceName: String, propertyName: String): A =
        requireNotNull(values[propertyName].takeIf { interfaceName == propertiesOf }) { "No property $propertyName" } as A

    override fun <A : Any?> Set(interfaceName: String, propertyName: String, value: A) =
        throw IllegalArgumentException("Property $propertyName is read-only")

    override fun GetAll(interfaceName: String): Map<String, Variant<*>> =
        if (interfaceName == propertiesOf) values else emptyMap()
}

/** The icon itself; a click calls [onOpen], a right click opens the menu at [MENU_OBJECT]. */
class TrayItem(private val onOpen: () -> Unit) : ReadOnlyProperties(ITEM_INTERFACE), StatusNotifierItem {
    override val values: Map<String, Variant<*>> = mapOf(
        "Category" to Variant("Communications"),
        "Id" to Variant("YapYap"),
        "Title" to Variant("YapYap"),
        "Status" to Variant("Active"),
        "WindowId" to Variant(0),
        "IconName" to Variant(""),
        "IconPixmap" to Variant(iconPixmaps(), PIXMAPS_SIGNATURE),
        "ItemIsMenu" to Variant(false),
        "Menu" to Variant(DBusPath(MENU_OBJECT)),
    )

    override fun getObjectPath(): String = ITEM_OBJECT
    override fun activate(x: Int, y: Int) = onOpen()
    override fun secondaryActivate(x: Int, y: Int) = onOpen()

    /** For a desktop that asks the app to draw its own menu; every current one draws [TrayMenu]. */
    override fun contextMenu(x: Int, y: Int) = Unit
    override fun scroll(delta: Int, orientation: String) = Unit
}

/** The icon's menu, which the desktop draws: open, a separator, quit. It never changes. */
@JvmSuppressWildcards
class TrayMenu(labels: TrayLabels, private val onOpen: () -> Unit, private val onQuit: () -> Unit) :
    ReadOnlyProperties(MENU_INTERFACE), DBusMenu {
    override val values: Map<String, Variant<*>> = mapOf(
        "Version" to Variant(UInt32(DBUS_MENU_VERSION)),
        "Status" to Variant("normal"),
        "TextDirection" to Variant("ltr"),
        "IconThemePath" to Variant(emptyList<String>(), "as"),
    )

    private val entries: Map<Int, Map<String, Variant<*>>> = mapOf(
        ROOT to mapOf("children-display" to Variant("submenu")),
        OPEN to mapOf("label" to Variant(labels.open)),
        SEPARATOR to mapOf("type" to Variant("separator")),
        QUIT to mapOf("label" to Variant(labels.quit)),
    )

    override fun getObjectPath(): String = MENU_OBJECT

    override fun getLayout(
        parentId: Int,
        recursionDepth: Int,
        propertyNames: List<String>,
    ): MenuLayoutReply<UInt32, MenuNode> {
        val children = if (parentId != ROOT || recursionDepth == 0) {
            emptyList()
        } else {
            listOf(OPEN, SEPARATOR, QUIT).map { Variant(node(it, emptyList()), MENU_SIGNATURE) }
        }
        return MenuLayoutReply(UInt32(1), node(parentId, children))
    }

    private fun node(id: Int, children: List<Variant<*>>) = MenuNode(id, entries[id].orEmpty(), children)

    override fun getGroupProperties(ids: List<Int>, propertyNames: List<String>): List<MenuProperties> =
        ids.ifEmpty { entries.keys.toList() }.mapNotNull { id -> entries[id]?.let { MenuProperties(id, it) } }

    override fun getProperty(id: Int, name: String): Variant<*> =
        requireNotNull(entries[id]?.get(name)) { "No property $name of item $id" }

    override fun event(id: Int, eventId: String, data: Variant<*>, timestamp: UInt32) = onEvent(id, eventId)

    override fun eventGroup(events: List<MenuEvent>): List<Int> {
        events.forEach { onEvent(it.id, it.eventId) }
        return events.map { it.id }.filter { it !in entries }
    }

    override fun aboutToShow(id: Int): Boolean = false

    override fun aboutToShowGroup(ids: List<Int>): MenuUpdates<List<Int>, List<Int>> =
        MenuUpdates(emptyList(), ids.filter { it !in entries })

    private fun onEvent(id: Int, eventId: String) {
        if (eventId != "clicked") return
        when (id) {
            OPEN -> onOpen()
            QUIT -> onQuit()
        }
    }

    private companion object {
        const val DBUS_MENU_VERSION = 3L
        const val ROOT = 0
        const val OPEN = 1
        const val SEPARATOR = 2
        const val QUIT = 3
    }
}

/**
 * The tray of a Linux desktop: a StatusNotifierItem over D-Bus, which works on Wayland as on X11. It registers with the
 * desktop's watcher and again with each new one, since the tray may start after the app or restart while it runs.
 */
class StatusNotifierTray(private val bus: DBusConnection) : DesktopTray {
    private val _available = MutableStateFlow(false)
    override val available: StateFlow<Boolean> = _available.asStateFlow()

    override fun start(labels: TrayLabels, onOpen: () -> Unit, onQuit: () -> Unit) {
        val exported = runGuarded {
            bus.exportObject(ITEM_OBJECT, TrayItem(onOpen))
            bus.exportObject(MENU_OBJECT, TrayMenu(labels, onOpen, onQuit))
            bus.addSigHandler(DBus.NameOwnerChanged::class.java) { if (it.name == WATCHER_BUS) registerLater() }
            bus.addSigHandler(StatusNotifierWatcher.StatusNotifierHostRegistered::class.java) { registerLater() }
        }
        if (exported.isSuccess) registerLater()
    }

    /** Off the thread the signals come on, which a call back over the bus would block. */
    private fun registerLater() {
        thread(isDaemon = true, name = "yapyap-tray") { synchronized(this) { _available.value = register() } }
    }

    private fun register(): Boolean {
        if (!bus.hasService(WATCHER_BUS)) return false
        return runGuarded {
            bus.getRemoteObject(WATCHER_BUS, WATCHER_OBJECT, StatusNotifierWatcher::class.java).registerItem(bus.uniqueName)
            bus.getRemoteObject(WATCHER_BUS, WATCHER_OBJECT, Properties::class.java)
                .Get<Boolean>(WATCHER_BUS, "IsStatusNotifierHostRegistered")
        }.getOrDefault(false)
    }

    override fun notice(title: String, body: String) = raiseNotice(bus, title, body)

    companion object {
        /** Null without a session bus. */
        fun ofThisSession(): StatusNotifierTray? = sessionBus?.let(::StatusNotifierTray)
    }
}

private fun iconPixmaps(): List<IconPixmap> {
    val source = loadAppIcon() ?: return emptyList()
    return ICON_SIZES.map { size ->
        val scaled = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
        val graphics = scaled.createGraphics()
        graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
        graphics.drawImage(source.getScaledInstance(size, size, java.awt.Image.SCALE_SMOOTH), 0, 0, null)
        graphics.dispose()
        // ARGB in network byte order, which is ByteBuffer's own.
        val argb = ByteBuffer.allocate(size * size * Int.SIZE_BYTES)
        scaled.getRGB(0, 0, size, size, null, 0, size).forEach(argb::putInt)
        IconPixmap(size, size, argb.array())
    }
}
