package org.yapyap.gui.capabilities

import org.yapyap.gui.platform.DesktopOs

private val isMacOs: Boolean = DesktopOs.current == DesktopOs.MacOs

/** The desktop's defaults, minus desktop sound capture where the OS cannot do it (macOS before 14.4). */
actual fun platformCapabilities(): Capabilities = Capabilities(
    desktopAudio = DesktopOs.current == DesktopOs.Linux || DesktopOs.current == DesktopOs.Windows ||
            (isMacOs && macOsTapsSound(System.getProperty("os.version"))),
    pushToTalkNeedsAccessibility = isMacOs,
    screenCaptureNeedsPermission = isMacOs,
)

/** Whether macOS [version] lets an app capture the sound of others: from 14.4 (the core's CoreAudioDesktopAudio). */
internal fun macOsTapsSound(version: String?): Boolean {
    val parts = version.orEmpty().split('.').map { it.toIntOrNull() ?: 0 }
    val major = parts.first()
    return major > 14 || (major == 14 && parts.getOrElse(1) { 0 } >= 4)
}
