package org.yapyap.gui.screens.shell

import org.yapyap.gui.session.runGuarded
import java.awt.Desktop
import java.net.URI

actual fun openUrl(url: String) {
    // No browser on a headless or minimal desktop: nothing to open, and nothing the user could act on.
    if (Desktop.isDesktopSupported()) runGuarded { Desktop.getDesktop().browse(URI(url)) }
}
