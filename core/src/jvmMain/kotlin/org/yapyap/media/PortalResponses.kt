package org.yapyap.media

import com.sun.jna.Callback
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import java.util.concurrent.CompletableFuture

/**
 * Listens for the xdg desktop portal's answers (`org.freedesktop.portal.Request.Response`) while libwebrtc asks it
 * for a screen: libwebrtc reports neither a pick nor a cancel, and a cancelled dialog would leave a share that never
 * sends a frame. [picked] completes true when the portal starts a stream (its answer lists `streams`), false when
 * any of its answers is not a success (the dialog was cancelled or failed). The answers arrive on the GLib main
 * loop's thread ([GlibMainLoop] must run). [close] stops listening.
 */
internal class PortalResponses : AutoCloseable {
    val picked = CompletableFuture<Boolean>()

    private val gio = NativeLibrary.getInstance("gio-2.0")
    private val glib = NativeLibrary.getInstance("glib-2.0")
    private val gobject = NativeLibrary.getInstance("gobject-2.0")
    private val connection: Pointer =
        gio.getFunction("g_bus_get_sync").invokePointer(arrayOf(G_BUS_TYPE_SESSION, null, null))
            ?: error("No D-Bus session bus")

    private val onResponse = SignalCallback { _, _, _, _, _, parameters, _ ->
        try {
            val codeValue = glib.getFunction("g_variant_get_child_value").invokePointer(arrayOf(parameters, 0))
            val code = glib.getFunction("g_variant_get_uint32").invokeInt(arrayOf(codeValue))
            glib.getFunction("g_variant_unref").invokeVoid(arrayOf(codeValue))
            if (code != 0) {
                picked.complete(false)
            } else {
                val results = glib.getFunction("g_variant_get_child_value").invokePointer(arrayOf(parameters, 1))
                val streams =
                    glib.getFunction("g_variant_lookup_value").invokePointer(arrayOf(results, "streams", null))
                if (streams != null) {
                    glib.getFunction("g_variant_unref").invokeVoid(arrayOf(streams))
                    picked.complete(true)
                }
                glib.getFunction("g_variant_unref").invokeVoid(arrayOf(results))
            }
        } catch (e: Exception) {
            picked.completeExceptionally(e)
        }
    }

    private val subscription: Int = gio.getFunction("g_dbus_connection_signal_subscribe").invokeInt(
        arrayOf(
            connection, PORTAL_SERVICE, "org.freedesktop.portal.Request", "Response", null, null,
            G_DBUS_SIGNAL_FLAGS_NONE, onResponse, null, null,
        ),
    )

    override fun close() {
        gio.getFunction("g_dbus_connection_signal_unsubscribe").invokeVoid(arrayOf(connection, subscription))
        gobject.getFunction("g_object_unref").invokeVoid(arrayOf(connection))
    }

    internal fun interface SignalCallback : Callback {
        @Suppress("LongParameterList")
        fun invoke(
            connection: Pointer?,
            sender: String?,
            path: String?,
            iface: String?,
            signal: String?,
            parameters: Pointer,
            userData: Pointer?,
        )
    }

    private companion object {
        const val G_BUS_TYPE_SESSION = 2
        const val G_DBUS_SIGNAL_FLAGS_NONE = 0
        const val PORTAL_SERVICE = "org.freedesktop.portal.Desktop"
    }
}
