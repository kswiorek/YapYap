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
 * else the genesis one. The backend never invents one. A DM ([type] `DIRECT`) is always unnamed: the GUI shows
 * [directAccount]. So is the self room ([type] `SELF`), whose only member is the local account.
 *
 * The content flags are what the GUI places a room by (docs/modules/friends/friends.md §5): a `Text` or `Call` by the local
 * account ([ownContent]) or by another ([othersContent]), and for any room but a DM or the self room whether the local account created
 * it ([ownStart]). Reactions, pins and room events do not count.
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
    /** The other account of a DM; null for every other room. */
    val directAccount: AccountId?,
    val ownContent: Boolean,
    val othersContent: Boolean,
    val ownStart: Boolean,
) {
    /** Whether calls here ring: conversations (text rooms and DMs), not voice channels one drops into. */
    public val rings: Boolean
        get() = type in RINGING_ROOM_TYPES
}

/** The rooms whose calls ring: conversations, not voice channels one drops into. */
internal val RINGING_ROOM_TYPES: Set<RoomType> = setOf(RoomType.TEXT_CHANNEL, RoomType.DIRECT)

public data class RoomMemberView(
    val accountId: AccountId,
    val role: RoomMemberRole,
    val status: RoomMemberStatus,
)

public enum class CreateRoomRefusal {
    /** [RoomService.createRoom] called with an empty member set. */
    EMPTY_MEMBERS,

    /** A member has no row in the identity tables yet. */
    UNKNOWN_MEMBER,

    /** The global fold has not confirmed this device yet, so it cannot write. */
    NOT_READY,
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

    /** Room frontier unchainable, or this device not yet confirmed by the global chain — still syncing. */
    public data object NotReady : RoomEventRefusal

    /** The room is a DM: its two members are fixed and it cannot be left (docs/modules/friends/friends.md §3.4). */
    public data object DirectRoom : RoomEventRefusal

    /** The room is the account's own: it has no other member and cannot be left (docs/greenfield/self-room.md §2). */
    public data object SelfRoom : RoomEventRefusal
}
