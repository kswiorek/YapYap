package org.yapyap.gui.capabilities

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf

/**
 * Feature gate model per 08-feature-readiness.md §1/§4. Defaults reflect **today**:
 * screens read the flag and pick `Real()` vs `Stub()` once, at the top.
 */
@Immutable
data class Capabilities(
    // READY today
    val roomChat: Boolean = true,
    val typing: Boolean = true,
    val attachmentCards: Boolean = true,
    val mentions: Boolean = true,
    val attachments: Boolean = true,
    val embeds: Boolean = true,
    val inlinePreviews: Boolean = true,
    val replies: Boolean = true,
    val threads: Boolean = true,
    /** Full-history search, one room or all of them, in pages. */
    val search: Boolean = true,
    val reactions: Boolean = true,
    val pins: Boolean = true,
    // STUB today
    val gifs: Boolean = false,
    val stickers: Boolean = false,
    val customEmoji: Boolean = false,
    val messageEditing: Boolean = false,
    val messageDeletion: Boolean = false,
    val guilds: Boolean = false,
    val categories: Boolean = false,
    val voice: Boolean = true,
    val video: Boolean = true,
    val screenShare: Boolean = true,
    /** Desktop sound capture for a screen share (Linux, Windows, macOS from 14.4); elsewhere shares go out silent. */
    val desktopAudio: Boolean = true,
    /** Global push-to-talk needs a permission granted by hand (macOS Accessibility). */
    val pushToTalkNeedsAccessibility: Boolean = false,
    /** Screen sharing needs a system Screen Recording grant (macOS); the picker shows a pointer to it. */
    val screenCaptureNeedsPermission: Boolean = false,
    /** The native voice detector, which voice activity can listen for; the phones' libraries have none. */
    val voiceDetection: Boolean = true,
    /** Automatic gain has a stronger kind; the phones' libraries have one only. */
    val strongAutoGain: Boolean = true,
    /**
     * The call's audio output has platform routes (a phone's earpiece, loudspeaker, headset); the desktop picks its
     * speaker in settings.
     */
    val callOutputRoutes: Boolean = false,
    /** The system has a picker of photos beside the one of files, so attaching asks which: the phones. */
    val photoPicker: Boolean = false,
    /**
     * This device may host services for the network, such as a push gateway (docs/modules/mobile/push-notifications.md): the
     * desktop, whose node stays up. A phone's node runs only now and then.
     */
    val hostsServices: Boolean = true,
    /** This device registers for push: Android to be woken, in the push background mode, iOS to have its user told. */
    val pushNotifications: Boolean = false,
    val richPresence: Boolean = false,
    val statusMessage: Boolean = false,
    val multipleAccounts: Boolean = false,
    val lightTheme: Boolean = false,
    val customKeybinds: Boolean = false,
    val localisation: Boolean = false,
)

val LocalCapabilities = staticCompositionLocalOf { Capabilities() }

/**
 * What this platform's build offers: the defaults on the desktop. A phone goes without shared sound, the voice
 * detector and strong automatic gain, and registers for push instead of hosting services (docs/modules/mobile/plan.md).
 */
expect fun platformCapabilities(): Capabilities
