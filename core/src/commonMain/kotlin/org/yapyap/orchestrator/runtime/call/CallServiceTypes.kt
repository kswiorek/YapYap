package org.yapyap.orchestrator.runtime.call

import org.yapyap.protocol.AccountId
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RemoteStreamId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.SourceKind
import org.yapyap.routing.router.PeerConnectionState
import kotlin.time.Instant

/** A call as every member sees it: participants merged per account, the earliest join first. */
public data class RoomCall(
    val roomId: RoomId,
    val participants: List<CallParticipant>,
    /** When the earliest participant still in the call joined. */
    val since: Instant,
)

/**
 * One account in a call, merged over its devices: it joined when its first device did, is muted or
 * deafened only when every device is, and has a camera or stream when any device has one.
 */
public data class CallParticipant(
    val account: AccountId,
    val joinedAt: Instant,
    val muted: Boolean,
    val deafened: Boolean,
    val camera: Boolean,
    val streaming: Boolean,
    /** Who watches this participant's camera or screen. */
    val watchers: Map<SourceKind, Set<AccountId>>,
)

/**
 * The call this device is in: one peer per other device in it, since media is per device; the earliest join first.
 * [ringOut] is how calling the others goes while nobody has answered; null in a call that this device did not start,
 * that rings nobody (a voice channel), or that somebody answered.
 */
public data class CurrentCall(
    val roomId: RoomId,
    val self: SelfCallState,
    val peers: List<CallPeer>,
    val ringOut: RingOut?,
)

/** How far a call this device started has come towards the others (docs/modules/av/design.md §5). */
public enum class RingOut {
    /** No device of another member has confirmed the call yet. */
    CONNECTING,

    /** A device of another member knows of the call. Whether it makes a sound there is its own matter. */
    RINGING,

    /** Nobody answered while the call rang; it goes on, and others can still join. */
    UNANSWERED,
}

/**
 * Another device in the current call, our own account's included. [device] is its identity id, for display and
 * per-device settings (`setUserMuted`); [streams] holds what it sends us, by kind. A stream's id changes when it
 * is received anew (after a reconnect), so a renderer keyed by it re-attaches.
 */
public data class CallPeer(
    val account: AccountId,
    val device: PeerId,
    val connection: PeerConnectionState,
    val streams: Map<SourceKind, RemoteStreamId>,
)

/**
 * Audio levels in the current call, 0.0 (silence) to 1.0 (full scale), about 4× a second: [self] is our
 * microphone as captured, [peers] each peer device's received audio. What counts as speaking is the GUI's call.
 * A device with no reading yet is absent. [selfSpeaking] is true while our microphone is switched on to send, so
 * our ring follows the voice gate (or push-to-talk) rather than the level.
 */
public data class AudioLevels(val self: Float, val selfSpeaking: Boolean, val peers: Map<PeerId, Float>) {
    public companion object {
        public val NONE: AudioLevels = AudioLevels(0f, false, emptyMap())
    }
}

/**
 * How this device shows in its call; [transmitting] is push-to-talk, seen only here. [published] holds the sources
 * handed to the call by kind (the microphone is not one: joining opens it), [watching] whose camera or screen this
 * device watches. [microphone] is whether a microphone is open: without one this device only listens.
 */
public data class SelfCallState(
    val muted: Boolean,
    val deafened: Boolean,
    val transmitting: Boolean,
    val published: Map<SourceKind, LocalSourceId>,
    val watching: Map<AccountId, Set<SourceKind>>,
    val microphone: Boolean,
)

public enum class PublishRefusal {
    /** This device is in no call. */
    NOT_IN_CALL,

    /** The source is closed (or was never opened); it stays the caller's to forget. */
    SOURCE_CLOSED,

    /** [SourceKind.SCREEN_AUDIO] while no screen is published: a share's sound goes only with its screen. */
    NO_SCREEN,
}

public enum class JoinRefusal {
    /** The local account is not an active member of the room. */
    NOT_MEMBER,

    /** The room is not known here, or holds no calls: a space's text channels, and rooms of other types. */
    ROOM_GONE,

    /** This device is not confirmed by the global chain yet, so it cannot write the DM's first node. */
    NOT_READY,
}
