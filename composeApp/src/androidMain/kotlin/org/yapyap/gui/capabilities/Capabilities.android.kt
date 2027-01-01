package org.yapyap.gui.capabilities

/**
 * Calls with video and screen sharing, though without the shared sound, no voice detector to listen for, and the
 * phone's call audio routes. It registers for push wakes and runs no push gateway.
 */
actual fun platformCapabilities(): Capabilities = Capabilities(
    photoPicker = true,
    video = true,
    screenShare = true,
    desktopAudio = false,
    voiceDetection = false,
    strongAutoGain = false,
    callOutputRoutes = true,
    hostsServices = false,
    pushNotifications = true,
)
