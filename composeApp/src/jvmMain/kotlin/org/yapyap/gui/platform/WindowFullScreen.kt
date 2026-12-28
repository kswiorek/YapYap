package org.yapyap.gui.platform

import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.win32.StdCallLibrary
import org.yapyap.gui.session.runGuarded
import java.awt.GraphicsDevice
import java.awt.Toolkit
import java.awt.Window
import java.lang.reflect.Proxy
import javax.swing.JFrame
import javax.swing.Timer

/**
 * Gives one window a whole screen, and leaves it there while the user works in another window. All of it is called on the
 * AWT event thread. How a window gets there is the system's: Java's own fullscreen minimises the window on Windows as soon
 * as another one is used, and takes the whole display from every other app on macOS.
 */
internal interface WindowFullScreen {
    /** Whether [enter] can put the window on another screen than its own. */
    val choosesScreen: Boolean

    /** Fills [screen]; from another screen it moves there. */
    fun enter(screen: GraphicsDevice)

    /** Back to the window it was; nothing when it is one. */
    fun leave()

    /** Gives the screen back for a window that is about to be disposed. */
    fun close() = leave()
}

/** The way of this system for [frame]; [onChange] is told the screen it fills, or null once it is a window again. */
internal fun windowFullScreen(frame: JFrame, onChange: (GraphicsDevice?) -> Unit): WindowFullScreen = when (DesktopOs.current) {
    DesktopOs.Windows -> WindowsFullScreen(frame, onChange)
    DesktopOs.MacOs -> MacFullScreen(frame, onChange)
    DesktopOs.Linux, DesktopOs.Other -> JavaFullScreen(frame, onChange)
}

/** Java's own, which on Linux asks the window manager and stays until it is told to leave. */
private class JavaFullScreen(private val frame: Window, private val onChange: (GraphicsDevice?) -> Unit) : WindowFullScreen {
    override val choosesScreen = true
    private var on: GraphicsDevice? = null

    /** The window's place before it went fullscreen. */
    private var place = frame.bounds

    /**
     * Gives the frame a new native window. Java leaves the old one without its title bar on Wayland, and on X11 draws its
     * content too high from the second time on. It waits until the window manager is done with the leaving: before that a
     * new window on X11 is fullscreen too.
     */
    private val renew = once(SETTLE_MILLIS) {
        frame.dispose()
        frame.bounds = place
        frame.isVisible = true
    }

    override fun enter(screen: GraphicsDevice) {
        if (on == screen) return
        // A screen has one such window. The one before is a window again first, or its new one would lie over this.
        holders[screen]?.let { before ->
            before.leave()
            once(2 * SETTLE_MILLIS) {
                if (frame.isDisplayable) {
                    enter(screen)
                    frame.toFront()
                }
            }.start()
            return
        }
        if (on == null && !renew.isRunning) place = frame.bounds
        close()
        holders[screen] = this
        screen.fullScreenWindow = frame
        on = screen
        onChange(screen)
    }

    override fun leave() {
        if (on == null) return
        close()
        renew.start()
        onChange(null)
    }

    override fun close() {
        renew.stop()
        val screen = on ?: return
        holders.remove(screen)
        screen.fullScreenWindow = null
        on = null
    }

    private fun once(millis: Int, action: () -> Unit) = Timer(millis) { action() }.apply { isRepeats = false }

    private companion object {
        const val SETTLE_MILLIS = 250

        /** Read and written on the event thread only. */
        val holders = mutableMapOf<GraphicsDevice, JavaFullScreen>()
    }
}

/** macOS's own fullscreen, a space of its own on the window's screen, which the window's green button enters too. */
private class MacFullScreen(private val frame: Window, private val onChange: (GraphicsDevice?) -> Unit) : WindowFullScreen {
    /** The system fills the screen the window is on. */
    override val choosesScreen = false
    private var on = false

    init {
        // com.apple.eawt is in a Mac's Java only, so the build elsewhere can't name it.
        runGuarded {
            val listener = Class.forName("com.apple.eawt.FullScreenListener")
            val told = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(listener)) { proxy, method, args ->
                when (method.name) {
                    "windowEnteringFullScreen" -> changed(true)
                    "windowExitingFullScreen" -> changed(false)
                    "equals" -> return@newProxyInstance proxy === args[0]
                    "hashCode" -> return@newProxyInstance System.identityHashCode(proxy)
                    "toString" -> return@newProxyInstance "MacFullScreen"
                }
                null
            }
            Class.forName("com.apple.eawt.FullScreenUtilities")
                .getMethod("addFullScreenListenerTo", Window::class.java, listener).invoke(null, frame, told)
        }
    }

    override fun enter(screen: GraphicsDevice) {
        if (!on) toggle()
    }

    override fun leave() {
        if (on) toggle()
    }

    private fun toggle() {
        runGuarded {
            val application = Class.forName("com.apple.eawt.Application")
            application.getMethod("requestToggleFullScreen", Window::class.java)
                .invoke(application.getMethod("getApplication").invoke(null), frame)
        }
    }

    private fun changed(now: Boolean) {
        on = now
        onChange(if (now) frame.graphicsConfiguration.device else null)
    }
}

/** A window without its frame over the whole screen, as browsers do it. */
private class WindowsFullScreen(private val frame: JFrame, private val onChange: (GraphicsDevice?) -> Unit) : WindowFullScreen {
    override val choosesScreen = true
    private val user32 by lazy { Native.load("user32", WindowUser32::class.java) }

    /** The window as it was: its style and its place, maximized or not. */
    private var before: Pair<Long, WindowPlacement>? = null

    override fun enter(screen: GraphicsDevice) {
        val window = Native.getWindowPointer(frame)
        if (before == null) {
            val placement = WindowPlacement().apply { length = size() }
            if (!user32.GetWindowPlacement(window, placement)) return
            val style = user32.GetWindowLongPtrW(window, GWL_STYLE)
            before = style to placement
            user32.SetWindowLongPtrW(window, GWL_STYLE, style and FRAME_STYLES.inv())
        }
        // Java knows the screen by its own scaled coordinates: it moves the window there, and Windows then tells the pixels.
        if (frame.graphicsConfiguration.device != screen) frame.location = screen.defaultConfiguration.bounds.location
        val monitor = MonitorInfo().apply { cbSize = size() }
        if (user32.GetMonitorInfoW(user32.MonitorFromWindow(window, MONITOR_DEFAULTTONEAREST), monitor)) {
            val area = monitor.rcMonitor
            user32.SetWindowPos(
                window, null, area.left, area.top, area.right - area.left, area.bottom - area.top, SWP_REFRAME,
            )
        }
        onChange(screen)
    }

    override fun leave() {
        val (style, placement) = before ?: return
        before = null
        val window = Native.getWindowPointer(frame)
        user32.SetWindowLongPtrW(window, GWL_STYLE, style)
        user32.SetWindowPlacement(window, placement)
        user32.SetWindowPos(window, null, 0, 0, 0, 0, SWP_REFRAME or SWP_NOMOVE or SWP_NOSIZE)
        onChange(null)
    }
}

private const val GWL_STYLE = -16

/** `WS_CAPTION` and `WS_THICKFRAME`: the title bar and the resize border. */
private const val FRAME_STYLES = 0x00C40000L
private const val MONITOR_DEFAULTTONEAREST = 2
private const val SWP_NOSIZE = 0x0001
private const val SWP_NOMOVE = 0x0002

/** `SWP_NOZORDER`, `SWP_FRAMECHANGED` and `SWP_NOOWNERZORDER`: keeps the order of windows and applies a new style. */
private const val SWP_REFRAME = 0x0004 or 0x0020 or 0x0200

/** `RECT`. */
@Structure.FieldOrder("left", "top", "right", "bottom")
class WindowRect : Structure() {
    @JvmField
    var left: Int = 0

    @JvmField
    var top: Int = 0

    @JvmField
    var right: Int = 0

    @JvmField
    var bottom: Int = 0
}

/** `MONITORINFO`. */
@Structure.FieldOrder("cbSize", "rcMonitor", "rcWork", "dwFlags")
class MonitorInfo : Structure() {
    @JvmField
    var cbSize: Int = 0

    @JvmField
    var rcMonitor: WindowRect = WindowRect()

    @JvmField
    var rcWork: WindowRect = WindowRect()

    @JvmField
    var dwFlags: Int = 0
}

/** `WINDOWPLACEMENT`, its two points as plain numbers. */
@Structure.FieldOrder("length", "flags", "showCmd", "minX", "minY", "maxX", "maxY", "normal")
class WindowPlacement : Structure() {
    @JvmField
    var length: Int = 0

    @JvmField
    var flags: Int = 0

    @JvmField
    var showCmd: Int = 0

    @JvmField
    var minX: Int = 0

    @JvmField
    var minY: Int = 0

    @JvmField
    var maxX: Int = 0

    @JvmField
    var maxY: Int = 0

    @JvmField
    var normal: WindowRect = WindowRect()
}

@Suppress("FunctionName")
interface WindowUser32 : StdCallLibrary {
    fun GetWindowPlacement(window: Pointer, placement: WindowPlacement): Boolean
    fun SetWindowPlacement(window: Pointer, placement: WindowPlacement): Boolean
    fun GetWindowLongPtrW(window: Pointer, index: Int): Long
    fun SetWindowLongPtrW(window: Pointer, index: Int, value: Long): Long
    fun MonitorFromWindow(window: Pointer, flags: Int): Pointer
    fun GetMonitorInfoW(monitor: Pointer, info: MonitorInfo): Boolean
    fun SetWindowPos(window: Pointer, after: Pointer?, x: Int, y: Int, width: Int, height: Int, flags: Int): Boolean
}
