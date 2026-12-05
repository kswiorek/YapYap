package org.yapyap.media

import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import kotlin.time.Duration

/**
 * Runs GLib's default main context on a thread of its own, on Linux. libwebrtc's Wayland screen capture talks to the
 * xdg desktop portal through GLib's asynchronous D-Bus calls, which complete only while something runs that
 * context; a JVM never does, so without this the portal's picker never opens and no frame arrives.
 *
 * [start] starts it once (later calls do nothing); [close] stops it and waits for the thread. Off Linux, or without
 * GLib, it does nothing.
 */
internal class GlibMainLoop(private val quitRetry: Duration) {
    private var loop: Pointer? = null
    private var thread: Thread? = null

    @Synchronized
    fun start() {
        if (loop != null || !isLinux()) return
        val glib = try {
            NativeLibrary.getInstance("glib-2.0")
        } catch (_: UnsatisfiedLinkError) {
            return
        }
        val created = glib.getFunction("g_main_loop_new").invokePointer(arrayOf(null, 0)) ?: return
        loop = created
        thread = Thread({ glib.getFunction("g_main_loop_run").invokeVoid(arrayOf<Any>(created)) }, "glib-main-loop")
            .apply {
                isDaemon = true
                start()
            }
    }

    @Synchronized
    fun close() {
        val running = loop ?: return
        val glib = NativeLibrary.getInstance("glib-2.0")
        // A quit before the thread entered g_main_loop_run is lost (run starts the loop afresh): ask until it ends.
        val quit = glib.getFunction("g_main_loop_quit")
        while (thread?.isAlive == true) {
            quit.invokeVoid(arrayOf<Any>(running))
            thread?.join(quitRetry.inWholeMilliseconds)
        }
        glib.getFunction("g_main_loop_unref").invokeVoid(arrayOf<Any>(running))
        loop = null
        thread = null
    }

    private fun isLinux() = "linux" in System.getProperty("os.name").orEmpty().lowercase()
}
