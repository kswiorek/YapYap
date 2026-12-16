package org.yapyap.orchestrator.runtime.call

import org.yapyap.protocol.AccountId
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RemoteStreamId
import org.yapyap.protocol.RoomId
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

/** The call this device is in: one peer per other device in it, since media is per device; the earliest join first. */
public data class CurrentCall(val roomId: RoomId, val self: SelfCallState, val peers: List<CallPeer>)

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

/** The direct connection that carries a peer's media. Never a reason the call itself fails (§12.4.8). */
public enum class PeerConnectionState {
    /** Not connected yet; the core keeps trying. */
    CONNECTING,
    CONNECTED,

    /** Connecting timed out; the core keeps trying, and the GUI may show its network warning. */
    FAILED,
}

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
 * device watches.
 */
public data class SelfCallState(
    val muted: Boolean,
    val deafened: Boolean,
    val transmitting: Boolean,
    val published: Map<SourceKind, LocalSourceId>,
    val watching: Map<AccountId, Set<SourceKind>>,
)

/** A media source a participant can send. */
public enum class SourceKind {
    MIC,
    CAMERA,
    SCREEN,

    /** A screen share's sound: published after its [SCREEN] and gone with it, sent to whoever watches the screen. */
    SCREEN_AUDIO,
}

public sealed interface PublishResult {
    public data object Published : PublishResult

    public data class Refused(val reason: PublishRefusal) : PublishResult
}

public enum class PublishRefusal {
    /** This device is in no call. */
    NOT_IN_CALL,

    /** The source is closed (or was never opened); it stays the caller's to forget. */
    SOURCE_CLOSED,

    /** [SourceKind.SCREEN_AUDIO] while no screen is published: a share's sound goes only with its screen. */
    NO_SCREEN,
}

public sealed interface JoinResult {
    public data object Joined : JoinResult

    public data class Refused(val reason: JoinRefusal) : JoinResult
}

public enum class JoinRefusal {
    /** The local account is not an active member of the room. */
    NOT_MEMBER,

    /** The room is not known here, or holds no calls: a space's text channels, and rooms of other types. */
    ROOM_GONE,
}
