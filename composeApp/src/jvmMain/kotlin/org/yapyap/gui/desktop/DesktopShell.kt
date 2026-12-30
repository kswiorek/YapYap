package org.yapyap.gui.desktop

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.getString
import org.yapyap.gui.platform.Autostart
import org.yapyap.gui.platform.DesktopIntegration
import org.yapyap.gui.session.YapSession
import org.yapyap.protocol.RoomId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.tray_notice_body
import yapyap.composeapp.generated.resources.tray_notice_title
import yapyap.composeapp.generated.resources.tray_open
import yapyap.composeapp.generated.resources.tray_quit
import javax.swing.SwingUtilities
import kotlin.time.Duration.Companion.seconds

/** How long a hidden start waits for the desktop's tray to come up before it shows the window instead. */
private val TRAY_WAIT = 15.seconds

/** The app's window, on the event dispatch thread. */
interface DesktopWindow {
    /**
     * Shows the window, restores it when minimized, and brings it to the front; with the [activationToken] of the program
     * the user came from, where the desktop wants one for that.
     */
    fun open(activationToken: String? = null)

    /** Hides the window; the app keeps running. */
    fun hide()
}

/**
 * The app around its window: closing the window hides it while the tray shows the app's icon and the user keeps
 * "Keep running in the tray" on, and quits otherwise. A null [tray] is a start without one (`--standalone`). [onQuit]
 * stops the node and ends the process.
 */
class DesktopShell(
    private val session: YapSession,
    private val tray: DesktopTray?,
    override val autostart: Autostart?,
    private val onQuit: () -> Unit,
) : DesktopIntegration {
    override val trayAvailable: StateFlow<Boolean> = tray?.available ?: MutableStateFlow(false).asStateFlow()
    private var window: DesktopWindow? = null

    /**
     * Takes the app's [window] and shows it, or with [hidden] leaves it to the tray icon; a desktop that shows no icon
     * in time gets the window after all, since nothing else would lead to it.
     */
    fun start(window: DesktopWindow, hidden: Boolean) {
        this.window = window
        session.scope.launch {
            tray?.start(TrayLabels(getString(Res.string.tray_open), getString(Res.string.tray_quit)), ::open, ::quit)
        }
        if (!hidden) {
            window.open()
            return
        }
        // Nobody looks at a window that is not there, so everything may notify; and no composition starts the node.
        session.setWindowFocused(false)
        session.start()
        session.scope.launch {
            if (withTimeoutOrNull(TRAY_WAIT) { trayAvailable.first { it } } == null) open()
        }
    }

    /** Brings the window up; from any thread. */
    fun open() = openWith(activationToken = null)

    /** The user clicked the notification of [roomId]: brings the window up on that room; from any thread. */
    fun openRoom(roomId: RoomId, activationToken: String?) {
        session.openRoom(roomId)
        openWith(activationToken)
    }

    private fun openWith(activationToken: String?) = SwingUtilities.invokeLater { window?.open(activationToken) }

    /** The user closed the window. */
    fun close() {
        val prefs = session.prefsController.prefs.value.desktop
        if (!prefs.keepInTray || !trayAvailable.value) {
            quit()
            return
        }
        window?.hide()
        if (prefs.trayNoticeShown) return
        session.prefsController.update { it.copy(desktop = it.desktop.copy(trayNoticeShown = true)) }
        session.scope.launch {
            tray?.notice(getString(Res.string.tray_notice_title), getString(Res.string.tray_notice_body))
        }
    }

    fun quit() = onQuit()
}
