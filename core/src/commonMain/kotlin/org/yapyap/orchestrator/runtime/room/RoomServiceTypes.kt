package org.yapyap.orchestrator.runtime.room

import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId

/**
 * A room as the GUI sees it (control rooms excluded): room-list rows and chat headers share this one type, for
 * standalone rooms and for the rooms of spaces alike. Projection data only: message-derived content
 * (previews, last activity) comes from `MessagingService.roomPreview` — the room
 * list composes ordering from there.
 *
 * Empty [name] means the room is unnamed — the GUI renders participant names
 * instead. A standalone room's name is its genesis declaration; a space room's is the name its control room set,
 * else the genesis one. The backend never invents one.
 */
public data class RoomDetails(
    val roomId: RoomId,
    val name: String,
    val type: RoomType,
    /** The space that links the room (the link rule holds), null for a standalone room. */
    val spaceId: SpaceId?,
    /** True while the room is read-only for everyone: its own archive or its space's. */
    val archived: Boolean,
    val members: List<RoomMemberView>,
    /** The local account's effective bits in the room, empty unless it is an `ACTIVE` member; the composer, reactions and pins follow them. */
    val accessBits: Set<AccessBit>,
    /** True while the room holds a node this version cannot read; the GUI shows an "update" notice. */
    val hasNewerContent: Boolean,
)

public data class RoomMemberView(
    val accountId: AccountId,
    val role: RoomMemberRole,
    val status: RoomMemberStatus,
)

/** Outcome of the GUI-facing room-creation flow. */
public sealed interface CreateRoomResult {
    public data class Created(val roomId: RoomId) : CreateRoomResult

    /** Refused before any write — nothing created. */
    public data class Refused(val reason: CreateRoomRefusal) : CreateRoomResult
}

public enum class CreateRoomRefusal {
    /** [RoomService.createRoom] called with an empty member set. */
    EMPTY_MEMBERS,

    /** A member has no row in the identity tables yet. */
    UNKNOWN_MEMBER,
}

/** Outcome of the GUI-facing room membership publishes.
 * Mirrors `org.yapyap.orchestrator.runtime.globalevent.GlobalEventOutcome`. */
public sealed interface RoomEventOutcome {
    /** Appended to the room DAG + folded + broadcast; local fold already committed. */
    public data object Published : RoomEventOutcome

    /** Refused before any write — nothing appended, nothing broadcast. */
    public data class Refused(val reason: RoomEventRefusal) : RoomEventOutcome
}

public sealed interface RoomEventRefusal {
    /** No folded room row locally. */
    public data object RoomNotFound : RoomEventRefusal

    /** Local account lacks admin authority per our own projection (incl. the revocation race). */
    public data object NotAdmin : RoomEventRefusal

    /** The local or target account is not an ACTIVE member of the room. */
    public data object NotMember : RoomEventRefusal

    /** Target has no row in the identity tables yet. */
    public data object UnknownMember : RoomEventRefusal

    /** Malformed owner-handover shapes (§2 fail-closed): successor missing, not a
     * member, or the leaver; or a successor on a non-owner leave. */
    public data object InvalidSuccessor : RoomEventRefusal

    /** Admin op targeting the owner (irrevocable — the room's repair path). */
    public data object OwnerIrrevocable : RoomEventRefusal

    /** The room belongs to a space: its membership and admins follow the space's rules, so none is changed singly (R9). */
    public data object SpaceRoom : RoomEventRefusal

    /** Room frontier unchainable — still syncing. */
    public data object NotReady : RoomEventRefusal
}
