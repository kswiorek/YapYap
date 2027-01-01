package org.yapyap.gui.capabilities

/**
 * Calls with video and the whole phone's screen, silent, since iOS gives its sound to no other app; no voice detector to
 * listen for, and the phone's call audio routes. A phone runs no push gateway.
 */
actual fun platformCapabilities(): Capabilities = Capabilities(
    photoPicker = true,
    desktopAudio = false,
    voiceDetection = false,
    strongAutoGain = false,
    callOutputRoutes = true,
    hostsServices = false,
    pushNotifications = true,
)
