package org.yapyap.gui.platform

import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.annotations.DBusMemberName
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.interfaces.DBus
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.types.Variant
import org.yapyap.gui.session.runGuarded

/**
 * The application id the portals know us by: they cannot tell an app outside a sandbox from its process, and some
 * (the global shortcuts) keep their settings per app.
 */
const val PORTAL_APP_ID = "org.yapyap.YapYap"

@JvmSuppressWildcards
@DBusInterfaceName("org.freedesktop.host.portal.Registry")
interface PortalRegistry : DBusInterface {
    @DBusMemberName("Register")
    fun register(appId: String, options: Map<String, Variant<*>>)
}

/**
 * The user's D-Bus session on a Linux desktop; null on other systems or when it cannot be reached. Registered with
 * the portal as [PORTAL_APP_ID] first, which must come before any other portal call on the connection; a portal
 * without the registry (older than 1.19) goes without.
 */
val sessionBus: DBusConnection? by lazy {
    if (!System.getProperty("os.name").orEmpty().startsWith("Linux")) return@lazy null
    runGuarded { DBusConnectionBuilder.forSessionBus().build() }.getOrNull()?.also { bus ->
        if (bus.hasService(PORTAL_BUS)) {
            runGuarded {
                bus.getRemoteObject(PORTAL_BUS, PORTAL_OBJECT, PortalRegistry::class.java)
                    .register(PORTAL_APP_ID, emptyMap())
            }
        }
    }
}

/** Whether some program currently owns the well-known bus [name], i.e. the service is running. */
fun DBusConnection.hasService(name: String): Boolean = runGuarded {
    getRemoteObject("org.freedesktop.DBus", "/org/freedesktop/DBus", DBus::class.java).NameHasOwner(name)
}.getOrDefault(false)
