package org.yapyap.gui.platform

import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.Struct
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.annotations.DBusMemberName
import org.freedesktop.dbus.annotations.Position
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.types.UInt32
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

    /** One file the user picked, offered only the files matching [filter]; null when cancelled. */
    suspend fun openOne(title: String, filter: PortalFileFilter): File? =
        request(mapOf("filters" to Variant(listOf(filter), FILTERS_SIGNATURE))) { chooser.openFile("", title, it) }
            .firstOrNull()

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

/** A named file filter of the portal's `filters` option: one `(sa(us))` entry, its glob patterns tagged 0. */
class PortalFileFilter(
    @field:Position(0) @JvmField val name: String,
    @field:Position(1) @JvmField val patterns: List<PortalFilePattern>,
) : Struct() {
    constructor(name: String, globs: Collection<String>) : this(name, globs.map { PortalFilePattern(GLOB_PATTERN, it) })
}

/** One `(us)` pattern of a [PortalFileFilter]: kind 0 is a glob, 1 a MIME type. */
class PortalFilePattern(
    @field:Position(0) @JvmField val kind: UInt32,
    @field:Position(1) @JvmField val pattern: String,
) : Struct()

private val GLOB_PATTERN = UInt32(0)
private const val FILTERS_SIGNATURE = "a(sa(us))"
