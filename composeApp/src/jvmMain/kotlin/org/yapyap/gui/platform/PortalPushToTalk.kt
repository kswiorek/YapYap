package org.yapyap.gui.platform

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.nativeKeyCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.Struct
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.annotations.DBusMemberName
import org.freedesktop.dbus.annotations.Position
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.messages.DBusSignal
import org.freedesktop.dbus.types.UInt64
import org.freedesktop.dbus.types.Variant
import org.yapyap.gui.session.runGuarded
import java.awt.event.KeyEvent

/** One shortcut as the global shortcuts portal lists it: its id and its properties. */
@JvmSuppressWildcards
class PortalShortcut(
    @field:Position(0) val id: String,
    @field:Position(1) val properties: Map<String, Variant<*>>,
) : Struct()

// dbus-java reads D-Bus signatures from the Java generic types: no Kotlin `? extends` wildcards.
@JvmSuppressWildcards
@DBusInterfaceName("org.freedesktop.portal.GlobalShortcuts")
interface PortalGlobalShortcuts : DBusInterface {
    @DBusMemberName("CreateSession")
    fun createSession(options: Map<String, Variant<*>>): DBusPath

    @DBusMemberName("BindShortcuts")
    fun bindShortcuts(
        session: DBusPath,
        shortcuts: List<PortalShortcut>,
        parentWindow: String,
        options: Map<String, Variant<*>>,
    ): DBusPath

    @DBusMemberName("ConfigureShortcuts")
    fun configureShortcuts(session: DBusPath, parentWindow: String, options: Map<String, Variant<*>>)

    /** A shortcut of [session] went down. */
    @JvmSuppressWildcards
    class Activated(
        path: String,
        val session: DBusPath,
        val shortcutId: String,
        val timestamp: UInt64,
        val options: Map<String, Variant<*>>,
    ) : DBusSignal(path, session, shortcutId, timestamp, options)

    /** A shortcut of [session] came back up. */
    @JvmSuppressWildcards
    class Deactivated(
        path: String,
        val session: DBusPath,
        val shortcutId: String,
        val timestamp: UInt64,
        val options: Map<String, Variant<*>>,
    ) : DBusSignal(path, session, shortcutId, timestamp, options)

    /** The user bound [session]'s shortcuts anew, in the desktop's settings. */
    @JvmSuppressWildcards
    class ShortcutsChanged(path: String, val session: DBusPath, val shortcuts: List<PortalShortcut>) :
        DBusSignal(path, session, shortcuts)
}

@DBusInterfaceName("org.freedesktop.portal.Session")
interface PortalSession : DBusInterface {
    @DBusMemberName("Close")
    fun close()
}

/**
 * Push-to-talk through the xdg desktop portal's global shortcuts (Wayland, where no app sees keys outside its own
 * windows): one shortcut, bound in a session that lives while [presses] is collected, reports its key going down
 * and up. The desktop decides the key: ours is only its preferred trigger, and the first bind shows the desktop's
 * dialog, where the user confirms or picks another; [systemTrigger] says what it bound.
 */
class PortalPushToTalk private constructor(private val bus: DBusConnection) : PushToTalkHook {
    private val portal = bus.getRemoteObject(PORTAL_BUS, PORTAL_OBJECT, PortalGlobalShortcuts::class.java)

    private val trigger = MutableStateFlow<String?>(null)
    override val systemTrigger: StateFlow<String?> = trigger.asStateFlow()

    override val configurable: Boolean = true

    override fun presses(key: Long): Flow<Boolean> = callbackFlow {
        val session = runGuarded { openSession(key) }.getOrNull()
        if (session == null) {
            close()
            return@callbackFlow
        }
        val pressed = bus.addSigHandler(PortalGlobalShortcuts.Activated::class.java) { signal ->
            if (signal.session.path == session.path && signal.shortcutId == SHORTCUT_ID) trySend(true)
        }
        val released = bus.addSigHandler(PortalGlobalShortcuts.Deactivated::class.java) { signal ->
            if (signal.session.path == session.path && signal.shortcutId == SHORTCUT_ID) trySend(false)
        }
        val changed = bus.addSigHandler(PortalGlobalShortcuts.ShortcutsChanged::class.java) { signal ->
            if (signal.session.path == session.path) triggerOf(signal.shortcuts)?.let { trigger.value = it }
        }
        send(false)
        awaitClose {
            runGuarded { pressed.close() }
            runGuarded { released.close() }
            runGuarded { changed.close() }
            closeSession(session)
        }
    }.distinctUntilChanged().flowOn(Dispatchers.IO)

    override suspend fun configure(key: Long?) {
        withContext(Dispatchers.IO) {
            val session = runGuarded { openSession(key) }.getOrNull() ?: return@withContext
            try {
                runGuarded { portal.configureShortcuts(session, "", emptyMap()) }
            } finally {
                closeSession(session)
            }
        }
    }

    /** A session with our shortcut bound, preferring [key]; null when the portal refused either. */
    private suspend fun openSession(key: Long?): DBusPath? {
        val created = bus.portalRequest(mapOf("session_handle_token" to Variant(portalToken()))) {
            portal.createSession(it)
        }
        if (created.response.toInt() != PORTAL_RESPONSE_SUCCESS) return null
        val session = DBusPath(created.results["session_handle"]?.value as? String ?: return null)
        val properties = buildMap<String, Variant<*>> {
            put("description", Variant(SHORTCUT_DESCRIPTION))
            key?.let { xdgTrigger(Key(it).nativeKeyCode) }?.let { put("preferred_trigger", Variant(it)) }
        }
        val bound = bus.portalRequest(emptyMap()) {
            portal.bindShortcuts(session, listOf(PortalShortcut(SHORTCUT_ID, properties)), "", it)
        }
        if (bound.response.toInt() != PORTAL_RESPONSE_SUCCESS) {
            closeSession(session)
            return null
        }
        triggerOf(bound.results["shortcuts"]?.value)?.let { trigger.value = it }
        return session
    }

    private fun closeSession(session: DBusPath) {
        runGuarded { bus.getRemoteObject(PORTAL_BUS, session.path, PortalSession::class.java).close() }
    }

    /** Our shortcut's `trigger_description` among [shortcuts], as the portal lists them. */
    private fun triggerOf(shortcuts: Any?): String? {
        val list = when (shortcuts) {
            is List<*> -> shortcuts
            is Array<*> -> shortcuts.toList()
            else -> return null
        }
        return list.firstNotNullOfOrNull { entry ->
            when (entry) {
                is PortalShortcut -> entry.takeIf { it.id == SHORTCUT_ID }?.properties
                is Array<*> -> entry.takeIf { it.getOrNull(0) == SHORTCUT_ID }?.getOrNull(1) as? Map<*, *>
                is List<*> -> entry.takeIf { it.getOrNull(0) == SHORTCUT_ID }?.getOrNull(1) as? Map<*, *>
                else -> null
            }?.get("trigger_description")?.let { (it as? Variant<*>)?.value ?: it } as? String
        }?.takeIf { it.isNotBlank() }
    }

    companion object {
        private const val SHORTCUT_ID = "push-to-talk"
        private const val SHORTCUT_DESCRIPTION = "Push to talk"
        private const val GLOBAL_SHORTCUTS = "org.freedesktop.portal.GlobalShortcuts"

        /** The portal's global shortcuts, or null where this desktop has none (not Linux, no portal, too old). */
        fun available(): PortalPushToTalk? {
            val bus = sessionBus?.takeIf { it.hasService(PORTAL_BUS) } ?: return null
            val version = runGuarded {
                bus.getRemoteObject(PORTAL_BUS, PORTAL_OBJECT, Properties::class.java)
                    .Get<Any>(GLOBAL_SHORTCUTS, "version")
            }.getOrNull()
            return if (version != null) PortalPushToTalk(bus) else null
        }

        /**
         * [awtKeyCode] as a trigger in the xdg shortcuts format (an XKB key name); null for a key it has no name for
         * here, which the desktop's dialog then asks for.
         */
        fun xdgTrigger(awtKeyCode: Int): String? = when (awtKeyCode) {
            in KeyEvent.VK_A..KeyEvent.VK_Z -> ('a' + (awtKeyCode - KeyEvent.VK_A)).toString()
            in KeyEvent.VK_0..KeyEvent.VK_9 -> ('0' + (awtKeyCode - KeyEvent.VK_0)).toString()
            in KeyEvent.VK_F1..KeyEvent.VK_F12 -> "F${awtKeyCode - KeyEvent.VK_F1 + 1}"
            in KeyEvent.VK_F13..KeyEvent.VK_F24 -> "F${awtKeyCode - KeyEvent.VK_F13 + 13}"
            KeyEvent.VK_SPACE -> "space"
            KeyEvent.VK_BACK_QUOTE -> "grave"
            KeyEvent.VK_CAPS_LOCK -> "Caps_Lock"
            KeyEvent.VK_TAB -> "Tab"
            KeyEvent.VK_INSERT -> "Insert"
            KeyEvent.VK_HOME -> "Home"
            KeyEvent.VK_END -> "End"
            KeyEvent.VK_PAGE_UP -> "Prior"
            KeyEvent.VK_PAGE_DOWN -> "Next"
            KeyEvent.VK_SCROLL_LOCK -> "Scroll_Lock"
            KeyEvent.VK_PAUSE -> "Pause"
            else -> null
        }
    }
}
