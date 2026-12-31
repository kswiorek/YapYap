package org.yapyap.gui.desktop

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.yapyap.gui.platform.loadAppIcon
import org.yapyap.gui.session.runGuarded
import java.awt.GraphicsEnvironment
import java.awt.MenuItem
import java.awt.PopupMenu
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.SwingUtilities
import org.yapyap.gui.platform.DesktopOs

/**
 * The process's one icon in AWT's tray (Windows, macOS), shared by the tray menu and the notifications, which Windows
 * and macOS show as its balloons. It is added on first use; a failed creation is retried on the next one rather than
 * going without for the process. AWT tray components are created, added and changed on the event dispatch thread.
 */
object AwtTrayIcon {
    private val lock = Any()
    private var icon: TrayIcon? = null

    /** Windows' id of the icon: AWT numbers those it is asked to add from 1, also one that then failed. */
    private var id = 0

    val supported: Boolean get() = !GraphicsEnvironment.isHeadless() && SystemTray.isSupported()

    /** The icon, added now if it was not yet; null when it cannot be. Off the event dispatch thread it waits for it. */
    fun get(): TrayIcon? = synchronized(lock) { icon ?: create().also { icon = it } }

    /** A balloon that makes no sound, unlike [TrayIcon.displayMessage]'s, which stands in where the system refuses it. */
    fun showSilently(title: String, body: String) {
        val tray = get() ?: return
        SwingUtilities.invokeLater {
            val shown = runGuarded {
                when (DesktopOs.current) {
                    DesktopOs.Windows -> showSilentWindowsBalloon(id, title, body)
                    DesktopOs.MacOs -> showSilentMacNotification(title, body)
                    else -> false
                }
            }.getOrDefault(false)
            if (!shown) tray.displayMessage(title, body, TrayIcon.MessageType.INFO)
        }
    }

    private fun create(): TrayIcon? = runGuarded {
        var created: TrayIcon? = null
        val add = Runnable {
            created = loadAppIcon()
                ?.let { TrayIcon(it, "YapYap").apply { isImageAutoSize = true } }
                ?.also {
                    id++
                    SystemTray.getSystemTray().add(it)
                }
        }
        if (SwingUtilities.isEventDispatchThread()) add.run() else SwingUtilities.invokeAndWait(add)
        created
    }.getOrNull()
}

/** The tray of Windows and macOS on the shared [icon]. A click opens the window on Windows; on macOS it opens the menu. */
class AwtTray(private val icon: AwtTrayIcon) : DesktopTray {
    private val _available = MutableStateFlow(false)
    override val available: StateFlow<Boolean> = _available.asStateFlow()

    override fun start(labels: TrayLabels, onOpen: () -> Unit, onQuit: () -> Unit) {
        if (!icon.supported) return
        SwingUtilities.invokeLater {
            val trayIcon = icon.get() ?: return@invokeLater
            trayIcon.popupMenu = PopupMenu().apply {
                add(MenuItem(labels.open).apply { addActionListener { onOpen() } })
                addSeparator()
                add(MenuItem(labels.quit).apply { addActionListener { onQuit() } })
            }
            // The action is a click on a balloon, or a double click on the icon.
            trayIcon.addActionListener { onOpen() }
            if (DesktopOs.current == DesktopOs.Windows) {
                trayIcon.addMouseListener(object : MouseAdapter() {
                    override fun mouseClicked(e: MouseEvent) {
                        if (e.button == MouseEvent.BUTTON1) onOpen()
                    }
                })
            }
            _available.value = true
        }
    }

    override fun notice(title: String, body: String) {
        SwingUtilities.invokeLater { icon.get()?.displayMessage(title, body, TrayIcon.MessageType.INFO) }
    }
}
