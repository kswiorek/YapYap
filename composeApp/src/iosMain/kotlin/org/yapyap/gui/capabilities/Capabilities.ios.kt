package org.yapyap.gui.capabilities

/**
 * As Android's until iOS media is built (docs/modules/mobile/plan.md, phases 10–13); a phone runs no push gateway, and iOS
 * registers for no push yet.
 */
actual fun platformCapabilities(): Capabilities =
    Capabilities(video = false, screenShare = false, desktopAudio = false, voiceDetection = false, hostsServices = false)
