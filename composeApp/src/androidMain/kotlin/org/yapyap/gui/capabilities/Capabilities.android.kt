package org.yapyap.gui.capabilities

/** Voice calls without video or screen sharing, and no voice detector to listen for. */
actual fun platformCapabilities(): Capabilities = Capabilities(video = false, screenShare = false, voiceDetection = false)
