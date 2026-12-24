package org.yapyap.gui.capabilities

/**
 * Voice calls without video or screen sharing, no voice detector to listen for, and the phone's call audio routes. It
 * registers for push wakes and runs no push gateway.
 */
actual fun platformCapabilities(): Capabilities = Capabilities(
    video = false,
    screenShare = false,
    desktopAudio = false,
    voiceDetection = false,
    callOutputRoutes = true,
    hostsServices = false,
    pushNotifications = true,
)
