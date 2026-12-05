package org.yapyap.gui.platform

import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.annotations.DBusMemberName
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.types.Variant
import java.io.File
import java.net.URI

// dbus-java reads D-Bus signatures from the Java generic types: no Kotlin `? extends` wildcards.
@JvmSuppressWildcards
@DBusInterfaceName("org.freedesktop.portal.FileChooser")
interface PortalFileChooser : DBusInterface {
    @DBusMemberName("OpenFile")
    fun openFile(parentWindow: String, title: String, options: Map<String, Variant<*>>): DBusPath

    @DBusMemberName("SaveFile")
    fun saveFile(parentWindow: String, title: String, options: Map<String, Variant<*>>): DBusPath
}

/**
 * The desktop's own file dialogs through the XDG desktop portal (the KDE or GNOME dialog, as other
 * modern apps show). Present only when the session bus has the portal; callers fall back to AWT.
 */
class PortalFileDialogs private constructor(private val bus: DBusConnection) {
    private val chooser = bus.getRemoteObject(PORTAL_BUS, PORTAL_OBJECT, PortalFileChooser::class.java)

    /** The files the user picked; empty when cancelled. */
    suspend fun open(title: String): List<File> =
        request(mapOf("multiple" to Variant(true))) { chooser.openFile("", title, it) }

    /** Where the user chose to save [suggestedName]; null when cancelled. */
    suspend fun save(title: String, suggestedName: String): File? =
        request(mapOf("current_name" to Variant(suggestedName))) { chooser.saveFile("", title, it) }.firstOrNull()

    private suspend fun request(
        options: Map<String, Variant<*>>,
        call: (Map<String, Variant<*>>) -> DBusPath,
    ): List<File> {
        val response = bus.portalRequest(options, call)
        return if (response.response.toInt() == PORTAL_RESPONSE_SUCCESS) uris(response.results) else emptyList()
    }

    private fun uris(results: Map<String, Variant<*>>): List<File> {
        val uris = when (val value = results["uris"]?.value) {
            is List<*> -> value
            is Array<*> -> value.toList()
            else -> emptyList()
        }
        return uris.mapNotNull { uri -> (uri as? String)?.let { runCatching { File(URI(it)) }.getOrNull() } }
    }

    companion object {
        /** The portal dialogs, or null when this desktop has no portal. */
        val available: PortalFileDialogs? by lazy {
            sessionBus?.takeIf { it.hasService(PORTAL_BUS) }?.let { PortalFileDialogs(it) }
        }
    }
}
