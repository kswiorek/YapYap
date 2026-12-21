package org.yapyap.gui.capabilities

private val osName: String = System.getProperty("os.name").orEmpty().lowercase()
private val isMacOs: Boolean = "mac" in osName || "darwin" in osName

/** The desktop's defaults, minus desktop sound capture where the OS has no implementation (macOS). */
actual fun platformCapabilities(): Capabilities = Capabilities(
    desktopAudio = "linux" in osName || "windows" in osName,
    pushToTalkNeedsAccessibility = isMacOs,
    screenCaptureNeedsPermission = isMacOs,
)
