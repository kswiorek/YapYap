package org.yapyap

import java.awt.Frame
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent

/**
 * Reports whether the user has a window in front of them: it holds the keyboard focus and is not minimized. A window
 * behind another one, hidden or on another workspace has no focus. Minimizing counts by itself, so it does not depend
 * on the toolkit also reporting the focus as lost. Register it as both a window and a window focus listener.
 */
class WindowFocus(
    private var focused: Boolean,
    private var minimized: Boolean,
    private val onChange: (Boolean) -> Unit,
) : WindowAdapter() {
    constructor(window: Frame, onChange: (Boolean) -> Unit) : this(
        window.isFocused, window.extendedState and Frame.ICONIFIED != 0, onChange,
    )

    init {
        report()
    }

    override fun windowGainedFocus(e: WindowEvent) {
        focused = true
        report()
    }

    override fun windowLostFocus(e: WindowEvent) {
        focused = false
        report()
    }

    override fun windowIconified(e: WindowEvent) {
        minimized = true
        report()
    }

    override fun windowDeiconified(e: WindowEvent) {
        minimized = false
        report()
    }

    private fun report() = onChange(focused && !minimized)
}
