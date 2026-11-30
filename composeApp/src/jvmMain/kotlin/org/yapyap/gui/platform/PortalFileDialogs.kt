package org.yapyap.gui.platform

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.annotations.DBusMemberName
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.messages.DBusSignal
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import java.io.File
import java.net.URI
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

private const val PORTAL_BUS = "org.freedesktop.portal.Desktop"
private const val PORTAL_OBJECT = "/org/freedesktop/portal/desktop"
private const val RESPONSE_SUCCESS = 0

// dbus-java reads D-Bus signatures from the Java generic types: no Kotlin `? extends` wildcards.
@JvmSuppressWildcards
@DBusInterfaceName("org.freedesktop.portal.FileChooser")
interface PortalFileChooser : DBusInterface {
    @DBusMemberName("OpenFile")
    fun openFile(parentWindow: String, title: String, options: Map<String, Variant<*>>): DBusPath

    @DBusMemberName("SaveFile")
    fun saveFile(parentWindow: String, title: String, options: Map<String, Variant<*>>): DBusPath
}

@DBusInterfaceName("org.freedesktop.portal.Request")
interface PortalRequest : DBusInterface {
    /** The portal's answer to one request: [response] 0 is success, 1 cancelled, 2 failed. */
    @JvmSuppressWildcards
    class Response(path: String, val response: UInt32, val results: Map<String, Variant<*>>) :
        DBusSignal(path, response, results)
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

    /**
     * Asks the portal and waits for its answer. The answer arrives as a signal on a request object
     * whose path follows from our `handle_token`, so the handler is in place before the call.
     */
    private suspend fun request(
        options: Map<String, Variant<*>>,
        call: (Map<String, Variant<*>>) -> DBusPath,
    ): List<File> {
        val token = "yapyap${Random.nextInt(0, Int.MAX_VALUE)}"
        val sender = bus.uniqueName.removePrefix(":").replace('.', '_')
        val expected = "$PORTAL_OBJECT/request/$sender/$token"
        // Portals older than the handle_token scheme answer on the path the call returns instead.
        val returned = AtomicReference<String?>(null)
        val answer = CompletableDeferred<PortalRequest.Response>()
        val handler = bus.addSigHandler(PortalRequest.Response::class.java) { signal ->
            if (signal.path == expected || signal.path == returned.get()) answer.complete(signal)
        }
        return handler.use {
            returned.set(withContext(Dispatchers.IO) { call(options + ("handle_token" to Variant(token))) }.path)
            val response = answer.await()
            if (response.response.toInt() == RESPONSE_SUCCESS) uris(response.results) else emptyList()
        }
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
