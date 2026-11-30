package org.yapyap.gui.screens.shell

/** Opens [url] in the system browser; does nothing when the platform has no handler for it. */
expect fun openUrl(url: String)
