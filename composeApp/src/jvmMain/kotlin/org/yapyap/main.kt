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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.files.Path
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.YapMark
import org.yapyap.gui.platform.PrefsFile
import org.yapyap.gui.platform.loadAppIcon
import org.yapyap.gui.session.DESKTOP_ARGS_USAGE
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.session.parseDesktopArgs
import org.yapyap.gui.session.JvmNotificationSound
import org.yapyap.gui.session.JvmTaskbarBadge
import org.yapyap.gui.session.platformNotificationSink
import org.yapyap.gui.session.resolveDataDirectory
import org.yapyap.gui.session.runGuarded
import org.yapyap.gui.theme.YapTheme
import org.yapyap.gui.theme.resolveDarkTheme
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.wiring.LoopbackTransport
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.window_title
import yapyap.composeapp.generated.resources.window_title_local
import yapyap.composeapp.generated.resources.window_title_local_namespace
import java.awt.MouseInfo
import java.awt.Point
import java.awt.Rectangle
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.seconds
import java.awt.Color as AwtColor
import java.awt.Window as AwtWindow

/**
 * Desktop entry with custom 32 dp title bar (10-windows.md §0).
 *
 * Move/resize use ABSOLUTE screen pointer coordinates
 * (`MouseInfo.getPointerInfo().location`) against AWT window bounds — the same
 * technique as JetBrains' own `UndecoratedWindowResizer`. Both sides are
 * physical screen pixels, so there is no DPI/scale factor to get wrong on any
 * OS, display server (X11/Wayland) or monitor.
 *
 * `--native-titlebar` skips the custom bar and uses the OS frame (native
 * caption buttons). Firefox-style "custom bar, native buttons" is not something
 * Compose Multiplatform can do: an undecorated window gets no OS buttons, and a
 * decorated one draws the OS title bar above the content — there is no API to
 * embed native caption buttons inside Compose content. Per-OS native code
 * (Windows DWM caption customization, macOS full-size content view, GTK
 * headerbar) could do it later; until then this flag is the fallback when the
 * custom buttons misbehave on a given window manager.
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
    val prefs = PrefsFile(dataDir)
    val session = YapSession(
        dataDirectory = dataDir,
        loopback = cli.loopback,
        keyringNamespace = cli.keyringNamespace,
        notificationSink = platformNotificationSink(),
        notificationSound = JvmNotificationSound(),
        taskbarBadge = JvmTaskbarBadge(),
        readPrefs = prefs::read,
        writePrefs = prefs::write,
    )
    application {
        val windowState = rememberWindowState(
            position = WindowPosition.PlatformDefault,
            width = 1280.dp,
            height = 800.dp,
        )
        val title = windowTitle(cli.loopback, cli.keyringNamespace)
        Window(
            onCloseRequest = {
                // No window handle here (outside the content scope): minimize
                // for instant feedback; the background teardown exits after.
                windowState.isMinimized = true
                beginShutdown(session, ::exitApplication)
            },
            state = windowState,
            title = title,
            undecorated = !cli.nativeTitlebar,
            resizable = true,
        ) {
            // Window chrome follows the same theme pref as App content (it lives
            // outside App's YapTheme, so it gets its own wrapper here).
            val uiPrefs by session.prefsController.prefs.collectAsState()
            YapTheme(darkTheme = resolveDarkTheme(uiPrefs.appearance.theme)) {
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
                    val listener = object : WindowAdapter() {
                        override fun windowGainedFocus(e: WindowEvent) = session.setWindowFocused(true)

                        override fun windowLostFocus(e: WindowEvent) = session.setWindowFocused(false)
                    }
                    session.setWindowFocused(window.isFocused)
                    window.addWindowFocusListener(listener)
                    onDispose { window.removeWindowFocusListener(listener) }
                }
                if (cli.nativeTitlebar) {
                    // OS frame owns min/max/close: no custom bar, no edge overlay.
                    Box(Modifier.fillMaxSize().background(colors.bgApp)) {
                        App(session)
                    }
                } else {
                    val mover = remember(window) { WindowMover(window) }
                    val resizer = remember(window) { WindowResizer(window) }
                    val isMaximized = windowState.placement == WindowPlacement.Maximized
                    // Same UI zoom as App content (WithUiZoom is a sibling wrapper here,
                    // so the bar and the content each scale exactly once).
                    Box(Modifier.fillMaxSize()) {
                        Column(Modifier.fillMaxSize().background(colors.bgApp)) {
                            WithUiZoom(uiPrefs) {
                                TitleBar(
                                    mover = mover,
                                    title = title,
                                    isMaximized = isMaximized,
                                    onMinimize = { windowState.isMinimized = true },
                                    onToggleMax = {
                                        windowState.placement = if (windowState.placement ==
                                            WindowPlacement.Maximized
                                        ) {
                                            WindowPlacement.Floating
                                        } else {
                                            WindowPlacement.Maximized
                                        }
                                    },
                                    onClose = {
                                        window.isVisible = false
                                        beginShutdown(session, ::exitApplication)
                                    },
                                )
                            }
                            Box(Modifier.weight(1f).fillMaxWidth()) {
                                App(session)
                            }
                        }
                        WithUiZoom(uiPrefs) {
                            ResizeOverlay(resizer)
                        }
                    }
                }
            } // YapTheme wrapper for the window chrome (see above)
        }
    }
}

private val SHUTDOWN_TIMEOUT = 20.seconds

private val shutdownStarted = AtomicBoolean(false)

/**
 * Runs process teardown off the UI thread so a slow stop (dead peers, daemon shutdown) never
 * freezes the window, then exits when teardown completes or [SHUTDOWN_TIMEOUT] lapses.
 * Guarded: double-close runs teardown once.
 */
private fun beginShutdown(session: YapSession, exit: () -> Unit) {
    if (!shutdownStarted.compareAndSet(false, true)) return
    thread(isDaemon = true, name = "yapyap-shutdown") {
        runBlocking {
            withTimeoutOrNull(SHUTDOWN_TIMEOUT) { session.awaitStop() }
        }
        exit()
    }
}

@Composable
private fun windowTitle(loopback: LoopbackTransport, keyringNamespace: String?): String = when {
    loopback == LoopbackTransport.NONE -> stringResource(Res.string.window_title)
    keyringNamespace == null -> stringResource(Res.string.window_title_local)
    else -> stringResource(Res.string.window_title_local_namespace, keyringNamespace)
}

private fun pointerLocation(): Point? = runGuarded { MouseInfo.getPointerInfo()?.location }.getOrNull()

/** Absolute-pointer window mover. All coordinates are physical screen pixels. */
private class WindowMover(private val window: AwtWindow) {
    private var startPointer: Point? = null
    private var startWindow: Point? = null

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
        Modifier.fillMaxWidth().height(32.dp).background(colors.bgApp)
            .pointerInput(mover) {
                detectDragGestures(
                    onDragStart = { mover.onStart() },
                    onDrag = { change, _ ->
                        change.consume()
                        mover.onMove()
                    },
                )
            }
            .combinedClickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onDoubleClick = onToggleMax,
                onClick = {},
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (isMac) {
            // Traffic lights sit on the left, like every native macOS window.
            TrafficLights(onClose = onClose, onMinimize = onMinimize, onZoom = onToggleMax)
        }
        YapMark(size = 18.dp, modifier = Modifier.padding(start = 12.dp))
        BasicText(
            title,
            style = yapType.bodySmMedium.copy(color = colors.textSubtle),
            modifier = Modifier.padding(start = 8.dp).weight(1f),
        )
        if (!isMac) {
            TitleButton(CaptionKind.Minimize, isMaximized, onMinimize)
            TitleButton(CaptionKind.MaximizeRestore, isMaximized, onToggleMax)
            TitleButton(CaptionKind.Close, isMaximized, onClose, hoverDanger = true)
        }
    }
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
        Modifier.width(if (isWin) 46.dp else 32.dp).height(32.dp)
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

/** 6 px resize borders around the window content. */
@Composable
private fun ResizeOverlay(resizer: WindowResizer) {
    val t = 6.dp
    Box(Modifier.fillMaxSize()) {
        Edge.entries.forEach { edge ->
            val bar = if (edge == Edge.BOTTOM) Modifier.fillMaxWidth().height(t) else Modifier.width(t).fillMaxHeight()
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
