package org.yapyap.media

import org.yapyap.protocol.LocalSourceId

/**
 * The media service's API for the orchestrator's `CallService` (docs/av/design.md §8.1, §12.4): it opens and
 * closes a call's sources and applies mute and deafen, all by id. The call never touches a track; the GUI never
 * toggles one.
 */
internal interface CallMedia {
    /** Opens the microphone for a call; null when there is none or it cannot be opened (the call goes on listen-only). */
    suspend fun openMic(options: AudioOptions): LocalSourceId?

    /** Turns [source] on or off without closing it: mute sends silence. Unknown or closed sources are ignored. */
    fun setSourceEnabled(source: LocalSourceId, enabled: Boolean)

    /** Closes [source]; senders still holding it go silent. */
    fun closeSource(source: LocalSourceId)

    /**
     * Whether received audio plays: off while deafened or in no call. Applies to every stream, including the
     * ones that arrive later.
     */
    fun setReceivingAudio(enabled: Boolean)
}
