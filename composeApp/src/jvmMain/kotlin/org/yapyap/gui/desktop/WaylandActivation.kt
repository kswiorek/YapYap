package org.yapyap.gui.desktop

import com.sun.jna.Callback
import com.sun.jna.CallbackReference
import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import org.yapyap.gui.session.runGuarded

/**
 * Brings a window of Java's Wayland toolkit to the front with an activation token another program handed over, such as
 * the one that comes with a click on a notification. Desktops let no window come forward by itself, and Java can't use
 * a token it did not ask for, so this speaks `xdg_activation_v1` on Java's own connection, which the window belongs to.
 */
internal object WaylandActivation {
    /** `xdg_activation_v1` bound on a queue of our own, once; null where the desktop has none. */
    private val activation: Pointer? by lazy { runGuarded(::bind).getOrNull() }

    /** Kept for as long as the process runs, since the connection goes on pointing to them. */
    private val kept = mutableListOf<Any>()

    /**
     * Activates the window of [wlSurface] (a `sun.awt.wl.WLSurface`) with [token]; false when that cannot be asked for.
     * The desktop tells nobody whether it then did. On the event dispatch thread.
     */
    fun activate(wlSurface: Any, token: String): Boolean = runGuarded {
        val activation = activation ?: return false
        val toolkit = Class.forName("sun.awt.SunToolkit")
        // Java's surface may go away without its lock.
        toolkit.getMethod("awtLock").invoke(null)
        try {
            val surface = Class.forName("sun.awt.wl.WLSurface").getMethod("getWlSurfacePtr")
                .apply { isAccessible = true }.invoke(wlSurface) as Long
            // The call copies the token.
            val text = cString(token)
            wayland("wl_proxy_marshal_array").invokeVoid(arrayOf(activation, ACTIVATE, arguments(text, Pointer(surface))))
            wayland("wl_display_flush").invokeInt(arrayOf(display()))
        } finally {
            toolkit.getMethod("awtUnlock").invoke(null)
        }
        true
    }.getOrDefault(false)

    private fun bind(): Pointer? {
        val display = display()
        val queue = wayland("wl_display_create_queue").invokePointer(arrayOf(display))
        val onOurQueue = wayland("wl_proxy_create_wrapper").invokePointer(arrayOf(display))
        wayland("wl_proxy_set_queue").invokeVoid(arrayOf(onOurQueue, queue))
        val registry = construct(onOurQueue, GET_REGISTRY, arguments(null), library.getGlobalVariableAddress("wl_registry_interface"), 1)
        wayland("wl_proxy_wrapper_destroy").invokeVoid(arrayOf(onOurQueue))
        var global: Int? = null
        val listener = RegistryListener { _, _, name, type, _ -> if (type.getString(0) == ACTIVATION) global = name }
        val removed = RegistryRemoveListener { _, _, _ -> }
        val listeners = pointers(CallbackReference.getFunctionPointer(listener), CallbackReference.getFunctionPointer(removed))
        kept.addAll(listOf(listener, removed, listeners))
        wayland("wl_proxy_add_listener").invokeInt(arrayOf(registry, listeners, null))
        wayland("wl_display_roundtrip_queue").invokeInt(arrayOf(display, queue))
        val name = global ?: return null
        val type = activationInterface()
        return construct(registry, BIND, arguments(name, type.getPointer(0), 1, null), type, 1)
    }

    /** The protocol as `wayland-scanner` would describe it, as far as version 1's requests; it has no events. */
    private fun activationInterface(): Memory {
        val anyTypes = pointers(null, null)
        fun request(name: String, signature: String): List<Pointer> = listOf(cString(name), cString(signature), anyTypes).also(kept::addAll)
        val requests = pointers(
            *(request("destroy", "") + request("get_activation_token", "n") + request("activate", "so")).toTypedArray(),
        )
        return Memory(INTERFACE_SIZE).apply {
            clear()
            setPointer(0, cString(ACTIVATION).also { kept += it })
            setInt(8, 1)
            setInt(12, 3)
            setPointer(16, requests)
            kept += this
        }
    }

    private fun display(): Pointer {
        val type = Class.forName("sun.awt.wl.WLDisplay")
        val instance = type.getDeclaredMethod("getInstance").apply { isAccessible = true }.invoke(null)
        return Pointer(type.getDeclaredMethod("getDisplayPtr").apply { isAccessible = true }.invoke(instance) as Long)
    }

    private fun construct(proxy: Pointer, request: Int, arguments: Memory, type: Pointer, version: Int): Pointer =
        checkNotNull(
            wayland("wl_proxy_marshal_array_constructor_versioned")
                .invokePointer(arrayOf(proxy, request, arguments, type, version)),
        )

    /** An array of `union wl_argument`. */
    private fun arguments(vararg values: Any?): Memory = Memory(values.size * 8L).apply {
        clear()
        values.forEachIndexed { index, value ->
            if (value is Int) setInt(index * 8L, value) else setPointer(index * 8L, value as Pointer?)
        }
    }

    private fun pointers(vararg values: Pointer?): Memory = arguments(*values).also { kept += it }

    private fun cString(text: String): Memory {
        val bytes = text.encodeToByteArray()
        return Memory(bytes.size + 1L).apply {
            write(0, bytes, 0, bytes.size)
            setByte(bytes.size.toLong(), 0)
        }
    }

    private val library: NativeLibrary by lazy { NativeLibrary.getInstance("libwayland-client.so.0") }

    private fun wayland(name: String): Function = library.getFunction(name)

    private const val ACTIVATION = "xdg_activation_v1"

    /** `wl_display.get_registry`, `wl_registry.bind` and `xdg_activation_v1.activate`. */
    private const val GET_REGISTRY = 1
    private const val BIND = 0
    private const val ACTIVATE = 2

    /** `struct wl_interface`: name, version, request count, requests, event count, events. */
    private const val INTERFACE_SIZE = 40L
}

private fun interface RegistryListener : Callback {
    fun invoke(data: Pointer?, registry: Pointer?, name: Int, type: Pointer, version: Int)
}

private fun interface RegistryRemoveListener : Callback {
    fun invoke(data: Pointer?, registry: Pointer?, name: Int)
}
