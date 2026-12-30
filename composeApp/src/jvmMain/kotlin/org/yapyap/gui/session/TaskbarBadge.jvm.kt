package org.yapyap.gui.session

import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.Taskbar
import java.awt.Window
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.image.BufferedImage
import javax.swing.SwingUtilities

private const val MAX_SHOWN_COUNT = 99
private const val DOT = "•"

/** The badge's side in pixels: twice the size Windows shows it at on an unscaled screen. */
private const val PICTURE_SIZE = 32
private val BADGE_COLOR = Color(0xDA3E44)

/**
 * Shows the badge through `java.awt.Taskbar` where the platform supports it: as text on the app's icon (macOS), or as a
 * picture on a window's taskbar button (Windows), the one of [attach]. Linux desktops and other unsupported systems fail
 * the lookup once and stay silent afterwards.
 */
class JvmTaskbarBadge : TaskbarBadge {
    private val taskbar: Taskbar? by lazy {
        runGuarded { Taskbar.getTaskbar() }.getOrNull()?.takeIf { Taskbar.isTaskbarSupported() }
    }

    // Both on the event dispatch thread.
    private var window: Window? = null
    private var shown: TaskbarBadgeState = TaskbarBadgeState.None

    /** Puts the badge on [window]'s taskbar button where a button has one, anew whenever the window comes back to it. */
    fun attach(window: Window) {
        if (taskbar?.isSupported(Taskbar.Feature.ICON_BADGE_IMAGE_WINDOW) != true) return
        this.window = window
        window.addComponentListener(object : ComponentAdapter() {
            override fun componentShown(e: ComponentEvent) = showOnWindow()
        })
        showOnWindow()
    }

    override fun show(state: TaskbarBadgeState) {
        val bar = taskbar ?: return
        if (bar.isSupported(Taskbar.Feature.ICON_BADGE_IMAGE_WINDOW)) {
            SwingUtilities.invokeLater {
                shown = state
                showOnWindow()
            }
        } else if (supports(bar, state)) {
            runGuarded { bar.setIconBadge(textOf(state)) }
        }
    }

    private fun showOnWindow() {
        val window = window?.takeIf { it.isShowing } ?: return
        runGuarded { taskbar?.setWindowIconBadge(window, badgePicture(shown)) }
    }

    private fun supports(bar: Taskbar, state: TaskbarBadgeState): Boolean = when (state) {
        TaskbarBadgeState.None -> true
        TaskbarBadgeState.Dot -> bar.isSupported(Taskbar.Feature.ICON_BADGE_TEXT)
        is TaskbarBadgeState.Count -> bar.isSupported(Taskbar.Feature.ICON_BADGE_NUMBER) ||
                bar.isSupported(Taskbar.Feature.ICON_BADGE_TEXT)
    }

    private fun textOf(state: TaskbarBadgeState): String = when (state) {
        TaskbarBadgeState.None -> ""
        TaskbarBadgeState.Dot -> DOT
        is TaskbarBadgeState.Count -> if (state.rooms > MAX_SHOWN_COUNT) "$MAX_SHOWN_COUNT+" else state.rooms.toString()
    }
}

/** The badge for [state] as a picture: a disc, with the number in it if there is one; null for none. */
internal fun badgePicture(state: TaskbarBadgeState): BufferedImage? {
    val number = when (state) {
        TaskbarBadgeState.None -> return null
        TaskbarBadgeState.Dot -> ""
        // Three characters would be too small to read.
        is TaskbarBadgeState.Count -> state.rooms.coerceAtMost(MAX_SHOWN_COUNT).toString()
    }
    val picture = BufferedImage(PICTURE_SIZE, PICTURE_SIZE, BufferedImage.TYPE_INT_ARGB)
    val graphics = picture.createGraphics()
    graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
    graphics.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
    graphics.color = BADGE_COLOR
    graphics.fillOval(0, 0, PICTURE_SIZE, PICTURE_SIZE)
    graphics.color = Color.WHITE
    graphics.font = Font(Font.SANS_SERIF, Font.BOLD, PICTURE_SIZE * 2 / 3)
    val metrics = graphics.fontMetrics
    graphics.drawString(
        number,
        (PICTURE_SIZE - metrics.stringWidth(number)) / 2,
        (PICTURE_SIZE - metrics.height) / 2 + metrics.ascent,
    )
    graphics.dispose()
    return picture
}
