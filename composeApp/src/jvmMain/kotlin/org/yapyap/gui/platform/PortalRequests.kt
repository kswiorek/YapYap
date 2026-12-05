package org.yapyap.gui.platform

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.messages.DBusSignal
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

internal const val PORTAL_BUS = "org.freedesktop.portal.Desktop"
internal const val PORTAL_OBJECT = "/org/freedesktop/portal/desktop"
internal const val PORTAL_RESPONSE_SUCCESS = 0

@DBusInterfaceName("org.freedesktop.portal.Request")
interface PortalRequest : DBusInterface {
    /** The portal's answer to one request: [response] 0 is success, 1 cancelled, 2 failed. */
    @JvmSuppressWildcards
    class Response(path: String, val response: UInt32, val results: Map<String, Variant<*>>) :
        DBusSignal(path, response, results)
}

/** A fresh token for a portal's `handle_token` or `session_handle_token`. */
internal fun portalToken(): String = "yapyap${Random.nextInt(0, Int.MAX_VALUE)}"

/**
 * Asks the portal through [call], handed [options] with a `handle_token` added, and waits for its answer. The answer
 * arrives as a signal on a request object whose path follows from that token, so the handler is in place before the
 * call.
 */
internal suspend fun DBusConnection.portalRequest(
    options: Map<String, Variant<*>>,
    call: (Map<String, Variant<*>>) -> DBusPath,
): PortalRequest.Response {
    val token = portalToken()
    val sender = uniqueName.removePrefix(":").replace('.', '_')
    val expected = "$PORTAL_OBJECT/request/$sender/$token"
    // Portals older than the handle_token scheme answer on the path the call returns instead.
    val returned = AtomicReference<String?>(null)
    val answer = CompletableDeferred<PortalRequest.Response>()
    val handler = addSigHandler(PortalRequest.Response::class.java) { signal ->
        if (signal.path == expected || signal.path == returned.get()) answer.complete(signal)
    }
    return handler.use {
        returned.set(withContext(Dispatchers.IO) { call(options + ("handle_token" to Variant(token))) }.path)
        answer.await()
    }
}
