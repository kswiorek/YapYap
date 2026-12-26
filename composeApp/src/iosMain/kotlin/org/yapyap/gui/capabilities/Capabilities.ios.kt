package org.yapyap.gui.capabilities

/**
 * Messages and files: calls are not built on iOS yet (docs/greenfield/ios.md), and a phone runs no push gateway.
 */
actual fun platformCapabilities(): Capabilities = Capabilities(
    voice = false,
    video = false,
    screenShare = false,
    desktopAudio = false,
    voiceDetection = false,
    hostsServices = false,
    pushNotifications = true,
)
