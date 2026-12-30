package org.yapyap

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposePanel
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.jetbrains.JBR
import com.jetbrains.WindowDecorations
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.files.Path
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.YapMark
import org.yapyap.gui.desktop.DesktopShell
import org.yapyap.gui.desktop.DesktopWindow
import org.yapyap.gui.desktop.SingleInstance
import org.yapyap.gui.desktop.SystemAutostart
import org.yapyap.gui.desktop.WaylandActivation
import org.yapyap.gui.desktop.desktopTray
import org.yapyap.gui.media.JvmStreamWindows
import org.yapyap.gui.media.LocalStreamWindows
import org.yapyap.gui.media.disableGstreamerSegtrap
import org.yapyap.gui.platform.DesktopOs
import org.yapyap.gui.platform.LocalDesktopIntegration
import org.yapyap.gui.platform.LocalPushToTalkHook
import org.yapyap.gui.platform.PrefsFile
import org.yapyap.gui.platform.desktopPushToTalkHook
import org.yapyap.gui.platform.input.desktopInputMonitor
import org.yapyap.gui.platform.loadAppIcon
import org.yapyap.gui.session.DESKTOP_ARGS_USAGE
import org.yapyap.gui.session.DesktopArgs
import org.yapyap.gui.session.DesktopCallSink
import org.yapyap.gui.session.DesktopNotificationSink
import org.yapyap.gui.session.DesktopUpdater
import org.yapyap.gui.session.HIDDEN_FLAG
import org.yapyap.gui.session.BundledCallRinger
import org.yapyap.gui.session.JvmNotificationSound
import org.yapyap.gui.session.JvmTaskbarBadge
import org.yapyap.gui.session.TrayNotificationSink
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.session.parseDesktopArgs
import org.yapyap.gui.session.platformNotificationSink
import org.yapyap.gui.session.resolveDataDirectory
import org.yapyap.gui.session.playSound
import org.yapyap.gui.session.runGuarded
import org.yapyap.gui.theme.YapTheme
import org.yapyap.gui.theme.resolveDarkTheme
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.NodeMode
import org.yapyap.wiring.LoopbackTransport
import org.yapyap.wiring.OrchestratorFactory
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.window_title
import yapyap.composeapp.generated.resources.window_title_local
import yapyap.composeapp.generated.resources.window_title_local_namespace
import java.awt.Component
import java.awt.Desktop
import java.awt.Dimension
import java.awt.Frame
import java.awt.GraphicsConfiguration
import java.awt.GraphicsDevice
import java.awt.GraphicsEnvironment
import java.awt.MouseInfo
import java.awt.Point
import java.awt.Rectangle
import java.awt.Toolkit
import java.awt.desktop.AppReopenedListener
import java.awt.event.ActionListener
import java.awt.event.MouseEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JFrame
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.WindowConstants
import kotlin.concurrent.thread
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.seconds
import java.awt.Color as AwtColor
import java.awt.Window as AwtWindow

/**
 * Desktop entry with custom 32 dp title bar (10-windows.md §0).
 *
 * On the JetBrains Runtime a title-bar drag is handed to the window manager
 * (`WindowMove` in jbr-api), so it snaps, tiles and leaves the screen like any
 * native window. Otherwise, and for the edge resize everywhere, move/resize use
 * ABSOLUTE screen pointer coordinates (`MouseInfo.getPointerInfo().location`)
 * against AWT window bounds — the same technique as JetBrains' own
 * `UndecoratedWindowResizer`. Both sides are physical screen pixels, so there is
 * no DPI/scale factor to get wrong on any OS, display server or monitor.
 *
 * On Windows with the JetBrains Runtime the bar is merged into the OS frame
 * instead ([windowsCaptionBar]): native caption buttons, Snap and resize borders.
 *
 * `--native-titlebar` skips the custom bar and uses the OS frame (native
 * caption buttons): the fallback when the custom bar misbehaves on a given
 * window manager.
 */
fun main(args: Array<String>) {
    if (args.any { it == "--help" || it == "-h" }) {
        println(DESKTOP_ARGS_USAGE)
        return
    }
    val cli = try {
        parseDesktopArgs(args)
    } catch (e: IllegalArgumentException) {
        System.err.println(e.message)
        return
    }
    val dataDir: Path = cli.dataDir?.let(::Path) ?: resolveDataDirectory()
    val instance = if (cli.standalone) null else {
        when (val claim = SingleInstance.claim(java.nio.file.Path.of(dataDir.toString()), cli.hidden)) {
            is SingleInstance.Claim.First -> claim.instance
            SingleInstance.Claim.Running -> return
            SingleInstance.Claim.Unsupported -> null
        }
    }
    disableGstreamerSegtrap()
    // Before anything touches AWT: the toolkit, the app id and the render path are read when AWT loads.
    val wayland = preferWaylandToolkit()
    val prefs = PrefsFile(dataDir)
    val notificationSink = platformNotificationSink()
    val taskbarBadge = JvmTaskbarBadge()
    lateinit var session: YapSession
    session = YapSession(
        orchestratorFactory = OrchestratorFactory(dataDir, NodeMode.FULL_CLIENT, cli.loopback, cli.keyringNamespace),
        dataDirectory = dataDir,
        notificationSink = notificationSink,
        callSink = DesktopCallSink(notificationSink) {
            session.prefsController.prefs.value.notifications.desktopNotifications
        },
        callRinger = BundledCallRinger(::playSound),
        notificationSound = JvmNotificationSound(),
        taskbarBadge = taskbarBadge,
        // Whoever asks for the restart wants the window back.
        updater = DesktopUpdater.ofThisProcess(args.filter { it != HIDDEN_FLAG }) { next -> quit(session, instance, next) },
        inputMonitor = desktopInputMonitor(),
        readPrefs = prefs::read,
        writePrefs = prefs::write,
    )
    val shell = DesktopShell(
        session = session,
        tray = if (cli.standalone) null else desktopTray(),
        // The system starts the app on its usual data directory only.
        autostart = if (cli.dataDir == null) SystemAutostart.ofThisProcess() else null,
        onQuit = { quit(session, instance) },
    )
    stopWithTheSystem(session)
    installMacHandlers(shell)
    instance?.listen(shell::open)
    (notificationSink as? DesktopNotificationSink)?.onClick = shell::openRoom
    if (captionPlatform == CaptionPlatform.Mac && notificationSink is TrayNotificationSink &&
        session.prefsController.prefs.value.notifications.desktopNotifications
    ) {
        notificationSink.prepare()
    }
    if (wayland) {
        SwingUtilities.invokeLater { openWaylandWindow(session, shell, cli) }
        return
    }
    application {
        // Windows keeps neither the size nor the place it would give the window within a small screen.
        val screen = remember { GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds }
        val windowState = rememberWindowState(
            position = if (DesktopOs.current == DesktopOs.Windows) {
                WindowPosition.Aligned(Alignment.Center)
            } else {
                WindowPosition.PlatformDefault
            },
            width = minOf(1280, screen.width).dp,
            height = minOf(800, screen.height).dp,
        )
        val title = windowTitle(cli.loopback, cli.keyringNamespace)
        var visible by remember { mutableStateOf(false) }
        Window(
            onCloseRequest = shell::close,
            visible = visible,
            state = windowState,
            title = title,
            // The Windows caption bar keeps the OS frame (JBR merges our bar into it); the custom bar elsewhere has none.
            undecorated = !cli.nativeTitlebar && !windowsCaptionBar,
            resizable = true,
        ) {
            LaunchedEffect(window) {
                taskbarBadge.attach(window)
                shell.start(
                    object : DesktopWindow {
                        override fun open(activationToken: String?) {
                            visible = true
                            windowState.isMinimized = false
                            window.toFront()
                        }

                        override fun hide() {
                            visible = false
                        }
                    },
                    cli.hidden,
                )
            }
            WindowContent(
                session = session,
                shell = shell,
                cli = cli,
                window = window,
                title = title,
                isMaximized = windowState.placement == WindowPlacement.Maximized,
                onMinimize = { windowState.isMinimized = true },
                onToggleMax = {
                    windowState.placement = if (windowState.placement == WindowPlacement.Maximized) {
                        WindowPlacement.Floating
                    } else {
                        WindowPlacement.Maximized
                    }
                },
                onClose = shell::close,
            )
        }
    }
}

/**
 * The window on JBR's Wayland toolkit: a Swing frame holding a [ComposePanel]. Compose's own `Window` cannot
 * draw there (Skiko locks its surface through JAWT, which has no Wayland surface), while a panel rendering
 * through Swing's graphics (`compose.swing.render.on.graphics`, set by [preferWaylandToolkit]) can.
 * Placement follows the frame's extended state.
 */
private fun openWaylandWindow(session: YapSession, shell: DesktopShell, cli: DesktopArgs) {
    val frame = JFrame()
    frame.isUndecorated = !cli.nativeTitlebar
    frame.defaultCloseOperation = WindowConstants.DO_NOTHING_ON_CLOSE
    frame.minimumSize = Dimension(WindowResizer.MIN_W, WindowResizer.MIN_H)
    frame.setSize(1280, 800)
    val maximized = mutableStateOf(false)
    frame.addWindowStateListener { e ->
        maximized.value = e.newState and Frame.MAXIMIZED_BOTH == Frame.MAXIMIZED_BOTH
    }
    frame.addWindowListener(object : WindowAdapter() {
        override fun windowClosing(e: WindowEvent) = shell.close()
    })
    val panel = ComposePanel()
    panel.setContent {
        val title = windowTitle(cli.loopback, cli.keyringNamespace)
        LaunchedEffect(title) { frame.title = title }
        WindowContent(
            session = session,
            shell = shell,
            cli = cli,
            window = frame,
            title = title,
            isMaximized = maximized.value,
            onMinimize = { frame.extendedState = frame.extendedState or Frame.ICONIFIED },
            onToggleMax = { frame.extendedState = if (maximized.value) Frame.NORMAL else Frame.MAXIMIZED_BOTH },
            onClose = shell::close,
        )
    }
    frame.contentPane.add(panel)
    shell.start(
        object : DesktopWindow {
            override fun open(activationToken: String?) {
                if (!frame.isVisible) {
                    frame.isVisible = true
                    // TODO [Finishing Touches]: Workaround for JBR's Wayland fractional-scaling bug (JBR-9704/JBR-10596):
                    //  newly mapped windows can keep the 1x buffer of another monitor after a transient enter/leave,
                    //  and only become sharp after being moved between monitors. Check whether the JBR version in use
                    //  still has this bug; if it is fixed, remove this call, scheduleWaylandScaleRecheck and the JVM
                    //  module flags in composeApp/build.gradle.kts.
                    scheduleWaylandScaleRecheck(frame)
                }
                frame.extendedState = frame.extendedState and Frame.ICONIFIED.inv()
                if (activationToken == null || !activateWayland(frame, activationToken)) frame.toFront()
            }

            override fun hide() {
                frame.isVisible = false
            }
        },
        cli.hidden,
    )
}

/**
 * JBR's WLToolkit can leave a newly mapped window on the wrong output scale: KWin briefly
 * sends enter/leave for the other monitor during mapping, and on leave JBR does not restore
 * the scale of the output the window actually stayed on (JBR-9704/JBR-10596). Re-apply the
 * entered output's GraphicsConfiguration shortly after startup, using the same internal AWT
 * path as a monitor change. No-op when already correct or if the internals are unavailable.
 */
private fun scheduleWaylandScaleRecheck(frame: JFrame) {
    for (delay in intArrayOf(100, 350, 900)) {
        Timer(delay, ActionListener {
            if (frame.isDisplayable) runCatching { reapplyEnteredOutputScale(frame) }
        }).apply {
            isRepeats = false
            start()
        }
    }
}

private val awtComponentAccessor: Any? by lazy {
    runCatching {
        Class.forName("sun.awt.AWTAccessor").getMethod("getComponentAccessor").invoke(null)
    }.getOrNull()
}

private val componentAccessorClass: Class<*>? by lazy {
    runCatching { Class.forName("sun.awt.AWTAccessor\$ComponentAccessor") }.getOrNull()
}

private val componentGetPeer: Method? by lazy {
    runCatching { componentAccessorClass?.getMethod("getPeer", Component::class.java) }.getOrNull()
}

private val componentSetGraphicsConfiguration: Method? by lazy {
    runCatching {
        componentAccessorClass?.getMethod(
            "setGraphicsConfiguration",
            Component::class.java,
            GraphicsConfiguration::class.java,
        )
    }.getOrNull()
}

private val wlSurfaceField: Field? by lazy {
    runCatching {
        Class.forName("sun.awt.wl.WLComponentPeer").getDeclaredField("wlSurface").apply {
            isAccessible = true
        }
    }.getOrNull()
}

private val wlEnteredGraphicsDevice: Method? by lazy {
    runCatching {
        Class.forName("sun.awt.wl.WLMainSurface").getDeclaredMethod("getGraphicsDevice").apply {
            isAccessible = true
        }
    }.getOrNull()
}

/** The `sun.awt.wl.WLMainSurface` of [frame]; null while it is not shown. */
private fun wlSurfaceOf(frame: JFrame): Any? {
    val accessor = awtComponentAccessor ?: return null
    val peer = componentGetPeer?.invoke(accessor, frame) ?: return null
    return wlSurfaceField?.get(peer)
}

private fun activateWayland(frame: JFrame, token: String): Boolean =
    runCatching { wlSurfaceOf(frame)?.let { WaylandActivation.activate(it, token) } }.getOrNull() ?: false

private fun reapplyEnteredOutputScale(frame: JFrame) {
    val accessor = awtComponentAccessor ?: return
    val wlSurface = wlSurfaceOf(frame) ?: return
    val device = wlEnteredGraphicsDevice?.invoke(wlSurface) as? GraphicsDevice ?: return
    val configuration = device.defaultConfiguration
    if (frame.graphicsConfiguration === configuration) return
    componentSetGraphicsConfiguration?.invoke(accessor, frame, configuration)
    frame.repaint()
}

/** The window's chrome (title bar, resize edges) around [App], shared by both window hosts. */
@Composable
private fun WindowContent(
    session: YapSession,
    shell: DesktopShell,
    cli: DesktopArgs,
    window: JFrame,
    title: String,
    isMaximized: Boolean,
    onMinimize: () -> Unit,
    onToggleMax: () -> Unit,
    onClose: () -> Unit,
) {
    // Window chrome follows the same theme pref as App content (it lives
    // outside App's YapTheme, so it gets its own wrapper here).
    val uiPrefs by session.prefsController.prefs.collectAsState()
    val dark = resolveDarkTheme(uiPrefs.appearance.theme)
    YapTheme(uiPrefs.appearance) {
        val streamWindows = remember(window) {
            JvmStreamWindows(
                window,
                savedScreen = { session.prefsController.prefs.value.desktop.streamScreen },
                onScreen = { screen ->
                    session.prefsController.update { it.copy(desktop = it.desktop.copy(streamScreen = screen)) }
                },
            )
        }
        val pushToTalkHook = remember { desktopPushToTalkHook() }
        CompositionLocalProvider(
            LocalStreamWindows provides streamWindows,
            LocalPushToTalkHook provides pushToTalkHook,
            LocalDesktopIntegration provides shell.takeIf { !cli.standalone },
        ) {
            val colors = yapColors
            // AWT background tracks the theme: no light flash behind Compose
            // content in either palette.
            LaunchedEffect(window, colors.bgApp) {
                window.background = AwtColor(
                    (colors.bgApp.red * 255).toInt(),
                    (colors.bgApp.green * 255).toInt(),
                    (colors.bgApp.blue * 255).toInt(),
                )
            }
            // Brand icon instead of the generic Java one.
            LaunchedEffect(window) {
                loadAppIcon()?.let { window.iconImage = it }
            }
            DisposableEffect(window, session) {
                val focus = WindowFocus(window, session::setWindowFocused)
                window.addWindowListener(focus)
                window.addWindowFocusListener(focus)
                onDispose {
                    window.removeWindowListener(focus)
                    window.removeWindowFocusListener(focus)
                }
            }
            if (cli.nativeTitlebar) {
                // OS frame owns min/max/close: no custom bar, no edge overlay.
                Box(Modifier.fillMaxSize().background(colors.bgApp)) {
                    App(session)
                }
            } else if (windowsCaptionBar) {
                // Windows draws the caption buttons and owns move, snap and the resize borders.
                val baseDensity = LocalDensity.current.density
                Column(Modifier.fillMaxSize().background(colors.bgApp)) {
                    WithUiZoom(uiPrefs) {
                        WindowsCaptionBar(window, title, dark, baseDensity)
                    }
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        App(session)
                    }
                }
            } else {
                val mover = remember(window) { WindowMover(window) }
                val resizer = remember(window) { WindowResizer(window) }
                // Same UI zoom as App content (WithUiZoom is a sibling wrapper here,
                // so the bar and the content each scale exactly once).
                Box(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxSize().background(colors.bgApp)) {
                        WithUiZoom(uiPrefs) {
                            TitleBar(
                                mover = mover,
                                title = title,
                                isMaximized = isMaximized,
                                onMinimize = onMinimize,
                                // Never change window.isResizable from the caption buttons: on Wayland a
                                // non-resizable frame has its size pinned, and KWin then ignores the
                                // maximize request even when resizable is restored just before it.
                                onToggleMax = onToggleMax,
                                onClose = onClose,
                            )
                        }
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            App(session)
                        }
                    }
                    WithUiZoom(uiPrefs) {
                        // A maximized window has no edges to drag: the bar and content reach the screen edge.
                        // On Wayland JBR's own border resizes natively (the app cannot place its window there).
                        if (!isMaximized && !waylandToolkit) ResizeOverlay(resizer)
                    }
                }
            }
        }
    }
}

/**
 * In a Wayland session on the JetBrains Runtime, picks its native Wayland toolkit instead of XWayland and
 * returns true. XWayland places windows in whole X pixels after scaling, so with fractional scaling a
 * maximized window can stop a fraction of a pixel short of the screen edge, where clicks fall through to the
 * window below. JBR's launcher always sets `awt.toolkit.name=XToolkit`, so that property cannot say whether
 * a person chose X11; `YAPYAP_X11=1` does. Another JDK has no Wayland toolkit.
 */
private fun preferWaylandToolkit(): Boolean {
    if (System.getenv("YAPYAP_X11") == "1") return false
    if (System.getenv("WAYLAND_DISPLAY").isNullOrEmpty()) return false
    if (runCatching { Class.forName(WAYLAND_TOOLKIT_CLASS, false, null) }.isFailure) return false
    System.setProperty("awt.toolkit.name", "WLToolkit")
    System.setProperty("compose.swing.render.on.graphics", "true")
    if (System.getProperty("awt.app.id") == null) System.setProperty("awt.app.id", APP_ID)
    return true
}

private const val WAYLAND_TOOLKIT_CLASS = "sun.awt.wl.WLToolkit"

/**
 * The Wayland app id of the window (JBR's `awt.app.id`). The desktop finds the app's name and icon by the
 * desktop entry of the same id, which the Linux package installs as `yapyap-YapYap.desktop` (jpackage names
 * it `<package>-<app>`); without an id JBR falls back to the Java command line and the desktop shows "java".
 */
private const val APP_ID = "yapyap-YapYap"

/**
 * On macOS the application menu's Quit (Cmd+Q, Dock → Quit, logout) would exit without stopping the session: the quit
 * handler cancels the quit and quits as the tray's Quit does. A click on the Dock icon brings a hidden window back.
 */
private fun installMacHandlers(shell: DesktopShell) {
    if (captionPlatform != CaptionPlatform.Mac) return
    runGuarded {
        if (!Desktop.isDesktopSupported()) return@runGuarded
        val desktop = Desktop.getDesktop()
        if (desktop.isSupported(Desktop.Action.APP_QUIT_HANDLER)) {
            desktop.setQuitHandler { _, response ->
                response.cancelQuit()
                shell.quit()
            }
        }
        if (desktop.isSupported(Desktop.Action.APP_EVENT_REOPENED)) {
            desktop.addAppEventListener(AppReopenedListener { shell.open() })
        }
    }
}

/**
 * True on JBR's Wayland toolkit. It gives an undecorated, resizable frame its own 5 px interactive resize
 * border on every side (hard-coded, off while maximized or not resizable), which resizes natively.
 */
private val waylandToolkit: Boolean by lazy { Toolkit.getDefaultToolkit().javaClass.name == WAYLAND_TOOLKIT_CLASS }

private val SHUTDOWN_TIMEOUT = 20.seconds

private val TITLE_BAR_HEIGHT = 32.dp

/**
 * On Windows with the JetBrains Runtime the window keeps its OS frame and JBR merges our title bar into it
 * (`WindowDecorations.CustomTitleBar`): Windows draws the caption buttons (with Snap Layouts on maximize)
 * and owns move, Aero Snap, double-click maximize and the resize borders.
 */
private val windowsCaptionBar: Boolean by lazy {
    captionPlatform == CaptionPlatform.Windows &&
            runGuarded { JBR.isWindowDecorationsSupported() }.getOrDefault(false)
}

private val stopStarted = AtomicBoolean(false)
private val stopped = CountDownLatch(1)

/**
 * Stops the node, for [SHUTDOWN_TIMEOUT] at most, once per process: a later call waits for the first. Off the UI
 * thread, so a slow stop (dead peers, daemon shutdown) never freezes the window.
 */
private fun stopNode(session: YapSession) {
    if (stopStarted.compareAndSet(false, true)) {
        try {
            runBlocking { withTimeoutOrNull(SHUTDOWN_TIMEOUT) { session.awaitStop() } }
        } finally {
            stopped.countDown()
        }
    } else {
        stopped.await(SHUTDOWN_TIMEOUT.inWholeMilliseconds, TimeUnit.MILLISECONDS)
    }
}

private val quitStarted = AtomicBoolean(false)

/**
 * Quits the app: hides its windows at once, stops the node, runs [next] (starting what replaces the app) and ends the
 * process. A start from now on is a new app's, not one for [instance] to answer.
 */
private fun quit(session: YapSession, instance: SingleInstance?, next: () -> Unit = {}) {
    if (!quitStarted.compareAndSet(false, true)) return
    SwingUtilities.invokeLater { Frame.getFrames().forEach { it.isVisible = false } }
    thread(isDaemon = true, name = "yapyap-shutdown") {
        try {
            instance?.close()
            stopNode(session)
            runGuarded { next() }
            // JBR's shutdown hook would otherwise detach its Wayland frames off the event thread, which Compose rejects.
            if (waylandToolkit) SwingUtilities.invokeAndWait { Frame.getFrames().forEach { it.dispose() } }
        } finally {
            exitProcess(0)
        }
    }
}

/** Stops the node when the system ends the process (logout, shutdown, `kill`), as quitting does. */
private fun stopWithTheSystem(session: YapSession) {
    Runtime.getRuntime().addShutdownHook(thread(start = false, name = "yapyap-stop") { stopNode(session) })
}

@Composable
private fun windowTitle(loopback: LoopbackTransport, keyringNamespace: String?): String = when {
    loopback == LoopbackTransport.NONE -> stringResource(Res.string.window_title)
    keyringNamespace == null -> stringResource(Res.string.window_title_local)
    else -> stringResource(Res.string.window_title_local_namespace, keyringNamespace)
}

private fun pointerLocation(): Point? = runGuarded { MouseInfo.getPointerInfo()?.location }.getOrNull()

/**
 * Moves the window from the title bar. On the JetBrains Runtime a press hands the move to the window
 * manager ([startNativeMove]), which then owns the drag: snapping, edge gestures and moving partly off
 * screen work as for any native window. Elsewhere the drag moves the window itself by absolute pointer
 * position (physical screen pixels), which window managers treat as the app placing its window.
 */
private class WindowMover(private val window: AwtWindow) {
    private var startPointer: Point? = null
    private var startWindow: Point? = null

    /** True when the window manager takes over a move started with [startNativeMove]. */
    val native: Boolean = runGuarded { JBR.isWindowMoveSupported() }.getOrDefault(false)

    fun startNativeMove() {
        runGuarded { JBR.getWindowMove()?.startMovingTogetherWithMouse(window, MouseEvent.BUTTON1) }
    }

    fun onStart() {
        startPointer = pointerLocation()
        startWindow = runCatching { window.locationOnScreen }.getOrNull()
    }

    fun onMove() {
        val anchor = startPointer ?: return
        val origin = startWindow ?: return
        val now = pointerLocation() ?: return
        window.setLocation(origin.x + now.x - anchor.x, origin.y + now.y - anchor.y)
    }
}

/** Absolute-pointer edge resizer (360×480 minimum per 10-windows.md §0). */
private class WindowResizer(private val window: AwtWindow) {
    private var startPointer: Point? = null
    private var startBounds: Rectangle? = null

    fun onStart() {
        startPointer = pointerLocation()
        startBounds = runCatching { window.bounds }.getOrNull()
    }

    fun onDrag(edge: Edge) {
        val anchor = startPointer ?: return
        val start = startBounds ?: return
        val now = pointerLocation() ?: return
        var x = start.x
        val y = start.y
        var w = start.width
        var h = start.height
        val dx = now.x - anchor.x
        val dy = now.y - anchor.y
        if (edge == Edge.LEFT) {
            val dw = dx.coerceAtMost(w - MIN_W)
            x += dw
            w -= dw
        }
        if (edge == Edge.RIGHT) w = (w + dx).coerceAtLeast(MIN_W)
        if (edge == Edge.BOTTOM) h = (h + dy).coerceAtLeast(MIN_H)
        window.setBounds(x, y, w, h)
    }

    companion object {
        const val MIN_W = 360
        const val MIN_H = 480
    }
}

private enum class Edge(val alignment: Alignment) {
    LEFT(Alignment.CenterStart),
    RIGHT(Alignment.CenterEnd),
    BOTTOM(Alignment.BottomCenter),
}

@Composable
private fun TitleBar(
    mover: WindowMover,
    title: String,
    isMaximized: Boolean,
    onMinimize: () -> Unit,
    onToggleMax: () -> Unit,
    onClose: () -> Unit,
) {
    val colors = yapColors
    val isMac = captionPlatform == CaptionPlatform.Mac
    Row(
        Modifier.fillMaxWidth().height(TITLE_BAR_HEIGHT).background(colors.bgApp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (isMac) {
            // Traffic lights sit on the left, like every native macOS window.
            TrafficLights(onClose = onClose, onMinimize = onMinimize, onZoom = onToggleMax)
        }
        // The drag region stops at the caption buttons, so a press on a button never starts a move.
        Row(
            Modifier.weight(1f).fillMaxHeight().titleBarDrag(mover, onToggleMax),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            YapMark(size = 18.dp, modifier = Modifier.padding(start = 12.dp))
            BasicText(
                title,
                style = yapType.bodySmMedium.copy(color = colors.textSubtle),
                modifier = Modifier.padding(start = 8.dp).weight(1f),
            )
        }
        if (!isMac) {
            Row(Modifier.fillMaxHeight()) {
                TitleButton(CaptionKind.Minimize, isMaximized, onMinimize)
                TitleButton(CaptionKind.MaximizeRestore, isMaximized, onToggleMax)
                TitleButton(CaptionKind.Close, isMaximized, onClose, hoverDanger = true)
            }
        }
    }
}

/**
 * The 32 dp bar of [windowsCaptionBar]: the mark and title, then room for the caption buttons Windows draws
 * over its right end. [baseDensity] is the density outside the UI zoom: JBR measures the bar in window
 * pixels, so the zoomed height and the buttons' inset convert through it.
 */
@Composable
private fun WindowsCaptionBar(window: JFrame, title: String, dark: Boolean, baseDensity: Float) {
    val colors = yapColors
    val zoom = LocalDensity.current.density / baseDensity
    val titleBar = remember(window) { JBR.getWindowDecorations().createCustomTitleBar() }
    var buttonsWidth by remember { mutableStateOf(0.dp) }
    LaunchedEffect(titleBar, zoom, dark) {
        titleBar.height = TITLE_BAR_HEIGHT.value * zoom
        titleBar.putProperty("controls.dark", dark)
        JBR.getWindowDecorations().setCustomTitleBar(window, titleBar)
        buttonsWidth = (titleBar.rightInset / zoom).dp
    }
    Row(
        Modifier.fillMaxWidth().height(TITLE_BAR_HEIGHT).background(colors.bgApp).nativeTitleBarHitTest(titleBar),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        YapMark(size = 18.dp, modifier = Modifier.padding(start = 12.dp))
        BasicText(
            title,
            style = yapType.bodySmMedium.copy(color = colors.textSubtle),
            modifier = Modifier.padding(start = 8.dp).weight(1f),
            maxLines = 1,
        )
        Spacer(Modifier.width(buttonsWidth))
    }
}

/**
 * Tells JBR, for each pointer event over the bar, whether Windows treats the spot as title bar (drag,
 * double-click, snap) or as content. Everything unclaimed is title bar; a press something in the bar
 * consumed stays content until its release. JBR asks for this answer on every mouse event but exit and wheel.
 */
private fun Modifier.nativeTitleBarHitTest(titleBar: WindowDecorations.CustomTitleBar): Modifier =
    pointerInput(titleBar) {
        awaitPointerEventScope {
            var inControl = false
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Main)
                if (event.type == PointerEventType.Exit || event.type == PointerEventType.Scroll) continue
                val claimed = event.changes.any { it.isConsumed }
                if (claimed && event.type == PointerEventType.Press) inControl = true
                titleBar.forceHitTest(claimed || inControl)
                if (event.type == PointerEventType.Release) inControl = false
            }
        }
    }

/**
 * Move on drag, maximize/restore on double-click. A native move starts on the press itself, and the
 * window manager then holds the pointer until release, so the double-click is told from two presses
 * close together rather than from a click gesture.
 */
private fun Modifier.titleBarDrag(mover: WindowMover, onToggleMax: () -> Unit): Modifier =
    if (mover.native) {
        pointerInput(mover, onToggleMax) {
            var lastPress = 0L
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent()
                    if (event.type != PointerEventType.Press || !event.buttons.isPrimaryPressed) continue
                    val now = System.currentTimeMillis()
                    if (now - lastPress <= viewConfiguration.doubleTapTimeoutMillis) {
                        lastPress = 0L
                        onToggleMax()
                    } else {
                        lastPress = now
                        mover.startNativeMove()
                    }
                }
            }
        }
    } else {
        pointerInput(mover) {
            detectDragGestures(
                onDragStart = { mover.onStart() },
                onDrag = { change, _ ->
                    change.consume()
                    mover.onMove()
                },
            )
        }.combinedClickable(
            interactionSource = null,
            indication = null,
            onDoubleClick = onToggleMax,
            onClick = {},
        )
    }

@Composable
private fun TitleButton(
    kind: CaptionKind,
    isMaximized: Boolean,
    onClick: () -> Unit,
    hoverDanger: Boolean = false,
) {
    val colors = yapColors
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val isWin = captionPlatform == CaptionPlatform.Windows
    // Windows keeps the 46-wide full-flood button (Win11 style); other desks get
    // slightly narrower buttons with a circular hover disc (Breeze/Adwaita style).
    // The shape is a platform-family constant, not per-OS artwork: there is no
    // reliable runtime lookup for control geometry (icon themes carry glyphs,
    // not hover shapes; GTK CSS is parseable in theory but brittle in practice
    // — theme resolution, @imports, variables — so Firefox/Chrome hardcode this
    // exact distinction too).
    val hoverBg = when {
        hovered && hoverDanger -> colors.danger
        hovered -> colors.modHover
        else -> Color.Transparent
    }
    Box(
        Modifier.width(if (isWin) 46.dp else 32.dp).height(TITLE_BAR_HEIGHT)
            .background(if (isWin) (if (hovered) hoverBg else colors.bgApp) else Color.Transparent)
            .clickable(interactionSource = interaction, indication = null) { onClick() },
        contentAlignment = Alignment.Center,
    ) {
        val glyph = @Composable {
            CaptionGlyph(
                kind = kind,
                isMaximized = isMaximized,
                tint = if (hovered) colors.textStrong else colors.textSubtle,
            )
        }
        if (isWin) {
            glyph()
        } else {
            Box(
                Modifier.size(20.dp).clip(CircleShape).background(hoverBg),
                contentAlignment = Alignment.Center,
            ) {
                glyph()
            }
        }
    }
}

/**
 * 6 px resize borders on the left, right and bottom of the window content. The side borders start below
 * the title bar, so the caption buttons own the whole bar up to the window's corners.
 */
@Composable
private fun ResizeOverlay(resizer: WindowResizer) {
    val t = 6.dp
    Box(Modifier.fillMaxSize()) {
        Edge.entries.forEach { edge ->
            val bar = if (edge == Edge.BOTTOM) {
                Modifier.fillMaxWidth().height(t)
            } else {
                Modifier.padding(top = TITLE_BAR_HEIGHT).width(t).fillMaxHeight()
            }
            Box(
                bar.align(edge.alignment).pointerInput(resizer) {
                    detectDragGestures(
                        onDragStart = { resizer.onStart() },
                        onDrag = { change, _ ->
                            change.consume()
                            resizer.onDrag(edge)
                        },
                    )
                },
            )
        }
    }
}
