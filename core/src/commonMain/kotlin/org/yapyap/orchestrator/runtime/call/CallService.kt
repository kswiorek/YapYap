package org.yapyap.orchestrator.runtime.call

import kotlinx.coroutines.flow.StateFlow
import org.yapyap.media.AudioOptions
import org.yapyap.media.MediaDeviceId
import org.yapyap.media.VoiceGate
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.SourceKind
import org.yapyap.protocol.envelopes.VideoLimit

/**
 * Calls as the GUI sees them (docs/modules/av/design.md §12.2): every live call this device can see, the one it is
 * in, and the ones ringing here. A room has at most one call, which is just the set of its participants;
 * calling someone is joining the room's call. Joining sends this device's microphone to the other devices in the
 * call and plays theirs.
 */
public interface CallService {
    /** Every live call this device can see, from presence: sidebars, DM headers, "join" buttons. */
    public val calls: StateFlow<Map<RoomId, RoomCall>>

    /** The call this device is in; null when not in one. */
    public val current: StateFlow<CurrentCall?>

    /**
     * Audio levels of the current call, apart from [current] so their ~4 updates a second do not churn it;
     * [AudioLevels.NONE] when not in a call.
     */
    public val audioLevels: StateFlow<AudioLevels>

    /** Rooms ringing on this device now (§5); a declined room drops out until its call ends. */
    public val ringing: StateFlow<Set<RoomId>>

    /** Joins [roomId]'s call, leaving the current one first. Never refused for a missing direct connection. */
    public suspend fun join(roomId: RoomId): Outcome<JoinRefusal>

    /** Leaves the current call; a no-op when not in one. */
    public suspend fun leave()

    /**
     * Stops [roomId]'s call ringing here and on the account's other devices that are linked, or that link while it could
     * still ring. The caller is told nothing.
     */
    public suspend fun decline(roomId: RoomId)

    /** Self mute, kept across calls. */
    public suspend fun setMuted(muted: Boolean)

    /** Self deafen, kept across calls; deafened implies muted, and undeafening restores the self-mute. */
    public suspend fun setDeafened(deafened: Boolean)

    /**
     * Push-to-talk: while off, the microphone sends silence even when not muted, under [VoiceGate.PushToTalk] only;
     * under [VoiceGate.VoiceActivity] it does nothing. On by default; not a presence flag, so peers see no change.
     * Kept across calls.
     */
    public suspend fun setTransmitting(on: Boolean)

    /**
     * Hands [source], opened through `Media.open` (or `Media.openDesktopAudio` for SCREEN_AUDIO), to the call as its
     * [kind] (the microphone opens with [join]): presence shows it, and it goes to the devices of the accounts that
     * watch it, a screen's sound to those watching the screen (docs/modules/av/design.md §7.3). From then on the call owns
     * it and closes it on [unpublish], on leaving and on switching calls; a source published before as [kind] is
     * closed, and a new screen closes the old one's sound. Refused, the source staying the caller's, when not in a
     * call, when [source] is closed, or for SCREEN_AUDIO while no screen is published.
     */
    public suspend fun publish(kind: SourceKind, source: LocalSourceId): Outcome<PublishRefusal>

    /** Stops sending what was published as [kind] and closes it (a screen, its sound too); a no-op when nothing is. */
    public suspend fun unpublish(kind: SourceKind)

    /**
     * Watches [account]'s [kind] (CAMERA or SCREEN) in the current call, so its devices send it here; presence
     * carries the watch (§4.1). Ignored when not in a call; leaving forgets every watch.
     */
    public suspend fun watch(account: AccountId, kind: SourceKind)

    /** Stops watching [account]'s [kind]; its devices stop sending it here. */
    public suspend fun stopWatching(account: AccountId, kind: SourceKind)

    /**
     * Mutes [account]'s audio on this device only, or one of its devices when [device] is given; a device's
     * setting wins over its account's. Held while the node runs and applied whenever that audio arrives; the
     * GUI saves it and hands it over again after a restart (docs/modules/av/design.md §12.4.6).
     */
    public suspend fun setUserMuted(account: AccountId, muted: Boolean, device: PeerId? = null)

    /**
     * Plays [account]'s voice at [volume] on this device, 0 to 10 with 1 as received, or only one of its devices'
     * when [device] is given; a device's setting wins over its account's. Held and applied like [setUserMuted],
     * and apart from it: unmuting plays at the volume set here.
     */
    public suspend fun setUserVolume(account: AccountId, volume: Double, device: PeerId? = null)

    /** Plays [account]'s screen share sound at [volume], 0 to 10 with 1 as received; held like [setUserVolume]. */
    public suspend fun setStreamVolume(account: AccountId, volume: Double)

    /**
     * Holds the video this device receives in a call to [limit]: every camera and screen within its size and frame rate,
     * and all of them together within its bitrate, split evenly between them. The others are asked for it with our
     * presence and send the lower of it and their own (§9.4). Applies at once, also to what is watched now. Held while the
     * node runs; the GUI saves it (§12.4.6).
     */
    public suspend fun setReceiveLimit(limit: VideoLimit)

    /**
     * The microphone: [device] (a [org.yapyap.media.MediaDeviceKind.MIC] from `Media.devices`, null for the
     * system's default) switches at once, also mid-call; [audio]'s processing applies from the next join, and
     * reopens the microphone when in a call. [gate] says when it sends, besides mute: on voice activity at a
     * sensitivity, or on push-to-talk; it applies at once, also mid-call. Held while the node runs; the GUI saves
     * them (§12.4.6).
     */
    public suspend fun setInput(device: MediaDeviceId?, audio: AudioOptions, gate: VoiceGate)
}
