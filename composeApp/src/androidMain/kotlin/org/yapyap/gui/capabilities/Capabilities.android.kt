package org.yapyap.gui.capabilities

/** Voice calls without video or screen sharing, no voice detector to listen for, and the phone's call audio routes. */
actual fun platformCapabilities(): Capabilities =
    Capabilities(video = false, screenShare = false, desktopAudio = false, voiceDetection = false, callOutputRoutes = true)
