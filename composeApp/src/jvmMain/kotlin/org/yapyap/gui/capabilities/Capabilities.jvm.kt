package org.yapyap.gui.capabilities

private val osName: String = System.getProperty("os.name").orEmpty().lowercase()
private val isMacOs: Boolean = "mac" in osName || "darwin" in osName

/** The desktop's defaults, minus desktop sound capture where the OS cannot do it (macOS before 14.4). */
actual fun platformCapabilities(): Capabilities = Capabilities(
    desktopAudio = "linux" in osName || "windows" in osName || (isMacOs && macOsTapsSound(System.getProperty("os.version"))),
    pushToTalkNeedsAccessibility = isMacOs,
    screenCaptureNeedsPermission = isMacOs,
)

/** Whether macOS [version] lets an app capture the sound of others: from 14.4 (the core's CoreAudioDesktopAudio). */
internal fun macOsTapsSound(version: String?): Boolean {
    val parts = version.orEmpty().split('.').map { it.toIntOrNull() ?: 0 }
    val major = parts.first()
    return major > 14 || (major == 14 && parts.getOrElse(1) { 0 } >= 4)
}
