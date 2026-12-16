package org.yapyap.orchestrator.runtime.space

import org.yapyap.orchestrator.runtime.identity.ProfileImage
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.JoinPolicy
import org.yapyap.protocol.RoleId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.envelopes.MetadataBounds
import kotlin.time.Instant

/** A space the local account is an `ACTIVE` member of, with its members and the linked rooms the local account is `ACTIVE` in. */
public data class SpaceDetails(
    val spaceId: SpaceId,
    val name: String,
    val archived: Boolean,
    val joinPolicy: JoinPolicy,
    val localRole: RoomMemberRole,
    /** The role every `ACTIVE` member holds implicitly. */
    val defaultRoleId: RoleId,
    /**
     * The default role first, then the live custom roles in creation order. Ordering by the `order` metadata key is
     * the GUI's concern.
     */
    val roles: List<SpaceRoleView>,
    /** The space's text metadata; `name` is among the keys. */
    val metadata: Map<String, String>,
    /** The space's pictures by media key ([SpaceMediaKeys]); a key without a picture is absent. */
    val media: Map<String, ProfileImage>,
    val members: List<SpaceMemberView>,
    /** The linked rooms in space order; a broken link is not listed. */
    val rooms: List<SpaceRoomView>,
)

/** The media keys of a space's pictures; the core accepts any well-formed key, these are the two it pushes to members ahead of use. */
public object SpaceMediaKeys {
    public const val ICON: String = MetadataBounds.SPACE_ICON_KEY
    public const val BANNER: String = MetadataBounds.SPACE_BANNER_KEY
}

public data class SpaceMemberView(
    val accountId: AccountId,
    val role: RoomMemberRole,
    /** `ACTIVE`, `INVITED`, `BANNED` or `REMOVED`. */
    val status: RoomMemberStatus,
    /** The custom roles the member holds; the default role is implicit and not listed. */
    val roles: Set<RoleId>,
)

/** A role of a space: the default role or a live custom role, with its text metadata and its bits on the linked rooms. */
public data class SpaceRoleView(
    val roleId: RoleId,
    /** The role's text metadata (`name`, `colour`, `order`, `hoist`, ...). */
    val metadata: Map<String, String>,
    /** The bits the role holds on every linked room; a room the role has no entry for maps to no bits. */
    val roomBits: Map<RoomId, Set<AccessBit>>,
)

/**
 * A linked room the local account is `ACTIVE` in, as the space orders it. The room itself (name, type, access,
 * archive) is a `RoomDetails` row of `RoomService.rooms`; this is only what the control room says about its place.
 */
public data class SpaceRoomView(
    val roomId: RoomId,
    /** The room's text metadata (category, ordering, ...) as the control room set it. */
    val metadata: Map<String, String>,
)

/** An invitation received and not yet answered; the core drops it after its lifetime. */
public data class SpaceOfferView(
    val spaceId: SpaceId,
    val inviter: AccountId,
    /** The space's name as the inviter showed it: unverified until the control room is fetched. */
    val nameHint: String?,
    val receivedAt: Instant,
    /** Accepted: the local account's join is on its way (or done) while the space's history arrives. */
    val joining: Boolean,
)

/** Outcome of a space mutation. Domain refusals are values; infrastructure failures throw. */
public sealed interface SpaceEventOutcome {
    /** The control event is written and folded, and the room events the action owns follow it. */
    public data object Published : SpaceEventOutcome

    /** Refused before any write. */
    public data class Refused(val reason: SpaceEventRefusal) : SpaceEventOutcome
}

/** Outcome of a call that creates something: the new thing's id, or the refusal before any write. */
public sealed interface CreateResult<out T> {
    public data class Created<out T>(val value: T) : CreateResult<T>

    public data class Refused(val reason: SpaceEventRefusal) : CreateResult<Nothing>
}

public sealed interface SpaceEventRefusal {
    /** No committed control room of that space here. */
    public data object SpaceNotFound : SpaceEventRefusal

    /** The room is not linked to the space (or not known here). */
    public data object RoomNotFound : SpaceEventRefusal

    /** The local account is not an `ACTIVE` member of the space. */
    public data object NotMember : SpaceEventRefusal

    /** The local account is banned from the space. */
    public data object Banned : SpaceEventRefusal

    public data object NotAdmin : SpaceEventRefusal

    public data object NotOwner : SpaceEventRefusal

    /** No such role: not the default role or a live custom role, or, for the calls that need a custom role, the default role. */
    public data object RoleNotFound : SpaceEventRefusal

    /** The target has no row in the identity tables yet. */
    public data object UnknownAccount : SpaceEventRefusal

    /** The target's state makes the action meaningless: inviting a member, banning a banned account, ... */
    public data object TargetNotEligible : SpaceEventRefusal

    /** The action targets the space's owner, whose place is irrevocable. */
    public data object OwnerIrrevocable : SpaceEventRefusal

    /** The owner's leave needs an `ACTIVE` successor other than the owner; anyone else's takes none. */
    public data object InvalidSuccessor : SpaceEventRefusal

    public data object InvalidName : SpaceEventRefusal

    /** A metadata key is malformed or the entries exceed the network's text budget. */
    public data object InvalidMetadata : SpaceEventRefusal

    /** Spaces hold text and voice rooms only. */
    public data object InvalidRoomType : SpaceEventRefusal

    /** An offer can be shared for an open space only. */
    public data object SpaceClosed : SpaceEventRefusal

    /** No stored offer of that inviter for that space. */
    public data object OfferNotFound : SpaceEventRefusal

    /** A picture is over the small-file limit; the GUI resizes it first. */
    public data object ImageTooLarge : SpaceEventRefusal

    /** A picture cannot be read, or is not an image file. */
    public data object ImageUnreadable : SpaceEventRefusal

    /** There is not enough space to import a picture. */
    public data object NoSpace : SpaceEventRefusal

    /** A room frontier is unchainable: the history is still syncing. */
    public data object HistoryIncomplete : SpaceEventRefusal
}
