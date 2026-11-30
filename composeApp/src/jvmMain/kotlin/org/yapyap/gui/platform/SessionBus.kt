package org.yapyap.gui.platform

import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.interfaces.DBus
import org.yapyap.gui.session.runGuarded

/** The user's D-Bus session on a Linux desktop; null on other systems or when it cannot be reached. */
val sessionBus: DBusConnection? by lazy {
    if (!System.getProperty("os.name").orEmpty().startsWith("Linux")) return@lazy null
    runGuarded { DBusConnectionBuilder.forSessionBus().build() }.getOrNull()
}

/** Whether some program currently owns the well-known bus [name], i.e. the service is running. */
fun DBusConnection.hasService(name: String): Boolean = runGuarded {
    getRemoteObject("org.freedesktop.DBus", "/org/freedesktop/DBus", DBus::class.java).NameHasOwner(name)
}.getOrDefault(false)
