package org.yapyap.gui.capabilities

/** As Android's until iOS media is built (docs/mobile/plan.md, phases 10–13). */
actual fun platformCapabilities(): Capabilities =
    Capabilities(video = false, screenShare = false, desktopAudio = false, voiceDetection = false)
