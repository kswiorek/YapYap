package org.yapyap.orchestrator.runtime.call

import org.yapyap.protocol.AccountId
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

/** The call this device is in. */
public data class CurrentCall(val roomId: RoomId, val self: SelfCallState)

/** How this device shows in its call; [transmitting] is push-to-talk, seen only here. */
public data class SelfCallState(val muted: Boolean, val deafened: Boolean, val transmitting: Boolean)

/** A media source a participant can send. */
public enum class SourceKind {
    MIC,
    CAMERA,
    SCREEN,
}

public sealed interface JoinResult {
    public data object Joined : JoinResult

    public data class Refused(val reason: JoinRefusal) : JoinResult
}

public enum class JoinRefusal {
    /** The local account is not an active member of the room. */
    NOT_MEMBER,

    /** The room is not known here, or is not one that holds calls. */
    ROOM_GONE,
}
