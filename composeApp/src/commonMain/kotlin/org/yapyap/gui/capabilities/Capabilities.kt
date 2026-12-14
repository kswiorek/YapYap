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
    // STUB today
    val realAvatars: Boolean = false,
    val avatarsUpload: Boolean = false,
    val reactions: Boolean = false,
    val gifs: Boolean = false,
    val stickers: Boolean = false,
    val customEmoji: Boolean = false,
    val messageEditing: Boolean = false,
    val messageDeletion: Boolean = false,
    val pins: Boolean = false,
    val friends: Boolean = false,
    val guilds: Boolean = false,
    val categories: Boolean = false,
    val voice: Boolean = true,
    val video: Boolean = true,
    val screenShare: Boolean = true,
    /** The native voice detector, which voice activity can listen for; Android's library has none. */
    val voiceDetection: Boolean = true,
    val richPresence: Boolean = false,
    val statusMessage: Boolean = false,
    val profileEditing: Boolean = false,
    val multipleAccounts: Boolean = false,
    val lightTheme: Boolean = false,
    val customKeybinds: Boolean = false,
    val pushNotifications: Boolean = false,
    val localisation: Boolean = false,
)

val LocalCapabilities = staticCompositionLocalOf { Capabilities() }

/** What this platform's build offers: the defaults on the desktop; voice only on a phone (docs/mobile/plan.md, phase 8). */
expect fun platformCapabilities(): Capabilities
