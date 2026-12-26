package org.yapyap.gui.capabilities

import org.yapyap.gui.platform.DesktopOs

private val isMacOs: Boolean = DesktopOs.current == DesktopOs.MacOs

/** The desktop's defaults, minus desktop sound capture where the OS has no implementation (macOS). */
actual fun platformCapabilities(): Capabilities = Capabilities(
    desktopAudio = DesktopOs.current == DesktopOs.Linux || DesktopOs.current == DesktopOs.Windows,
    pushToTalkNeedsAccessibility = isMacOs,
    screenCaptureNeedsPermission = isMacOs,
)
