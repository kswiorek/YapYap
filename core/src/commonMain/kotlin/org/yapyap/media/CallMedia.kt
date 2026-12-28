package org.yapyap.media

import kotlinx.coroutines.flow.Flow
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.RemoteStreamId

/**
 * The media service's API for the orchestrator's `CallService` (docs/modules/av/design.md §8.1, §12.4): it opens and
 * closes a call's sources and switches them and the received streams on and off, all by id. The call never touches a track; the GUI never
 * toggles one.
 */
internal interface CallMedia {
    /** Opens the microphone for a call; null when there is none or it cannot be opened (the call goes on listen-only). */
    suspend fun openMic(options: AudioOptions): LocalSourceId?

    /** Turns [source] on or off without closing it: mute sends silence. Unknown or closed sources are ignored. */
    fun setSourceEnabled(source: LocalSourceId, enabled: Boolean)

    /**
     * The sources whose capture ended without us, already closed: a screen share stopped from the system's own
     * controls. Only what ends while it is collected.
     */
    val endedSources: Flow<LocalSourceId>

    /** Whether [source] is open: opened here and not closed since. */
    fun isOpen(source: LocalSourceId): Boolean

    /** Closes [source]; senders still holding it go silent. */
    fun closeSource(source: LocalSourceId)

    /**
     * Whether received [stream] plays (audio) or is shown (video). A received stream starts off, so nothing plays
     * before the call decides it should. Unknown or ended streams are ignored.
     */
    fun setStreamEnabled(stream: RemoteStreamId, enabled: Boolean)

    /** Plays received audio [stream] at [volume] (0 to 2, 1 as received). Unknown, ended or video streams are ignored. */
    fun setStreamVolume(stream: RemoteStreamId, volume: Double)

    /**
     * Whether [gate] lets the microphone send now, changes only, starting with the first answer: the voice check from
     * libwebrtc's voice detector (`MediaNative.voiceActivity`; passing where the platform has none), the loudness check
     * from [levels], the microphone's level read at a steady pace. [levels] is collected only for a loudness check
     * above 0.
     */
    fun speech(gate: VoiceGate.VoiceActivity, levels: Flow<Double>): Flow<Boolean>

    /**
     * Captures every microphone from [device] (null: the system's default), switching an open one over at once.
     * A device that is gone leaves the input as it was.
     */
    fun setCaptureDevice(device: MediaDeviceId?)
}
