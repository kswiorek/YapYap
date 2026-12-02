package org.yapyap.gui.session

import java.awt.Taskbar

private const val MAX_SHOWN_COUNT = 99
private const val DOT = "•"

/**
 * Shows the badge through `java.awt.Taskbar` where the platform supports it. Linux desktops and
 * other unsupported systems fail the lookup once and stay silent afterwards.
 */
class JvmTaskbarBadge : TaskbarBadge {
    private val taskbar: Taskbar? by lazy {
        runGuarded { Taskbar.getTaskbar() }.getOrNull()?.takeIf { Taskbar.isTaskbarSupported() }
    }

    override fun show(state: TaskbarBadgeState) {
        val bar = taskbar ?: return
        if (!supports(bar, state)) return
        runGuarded { bar.setIconBadge(textOf(state)) }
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
