package org.yapyap.gui.session

/** What the taskbar or dock icon should show: nothing, an unknown-count dot, or the number of rooms with mentions. */
sealed interface TaskbarBadgeState {
    data object None : TaskbarBadgeState

    /** Unread messages exist but no mention; the count is not shown. */
    data object Dot : TaskbarBadgeState

    /** Rooms whose latest message mentions the local account. [rooms] is always at least 1. */
    data class Count(val rooms: Int) : TaskbarBadgeState
}

/**
 * Best-effort taskbar/dock badge seam. Platforms without badge support do nothing; failures are
 * swallowed, because a missing badge must never break the window.
 */
fun interface TaskbarBadge {
    fun show(state: TaskbarBadgeState)

    object NoOp : TaskbarBadge {
        override fun show(state: TaskbarBadgeState) = Unit
    }
}
