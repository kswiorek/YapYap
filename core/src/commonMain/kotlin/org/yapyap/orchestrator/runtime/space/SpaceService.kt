package org.yapyap.orchestrator.runtime.space

import kotlinx.coroutines.flow.StateFlow
import org.yapyap.orchestrator.runtime.CreateResult
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.account.ProfileImageChange
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.JoinPolicy
import org.yapyap.protocol.RoleId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId

/**
 * GUI-facing space management (docs/modules/spaces/spaces.md Module C). A space is policy over its rooms: every action
 * writes the control room first, then the room events that carry it out, each citing the control node as its
 * cause (R5). A crash in between leaves the rooms behind the control state; the reconciler finishes the action.
 *
 * The service pre-checks against the local projection and refuses with values; the folds judge every event
 * regardless, so a race with a revocation degrades to a no-op write. Infrastructure failures throw.
 */
public interface SpaceService {
    /** The spaces the local account is an `ACTIVE` member of, in full, refreshed on every space or room change. */
    public val spaces: StateFlow<List<SpaceDetails>>

    /**
     * The spaces whose handover is still in progress: the owner left with a successor and not every handover node
     * (the control room's and each room's) has been acknowledged by another account yet, so the device must stay
     * online. A space leaves the set once all are acknowledged. Not persisted: after a restart the outbox resends and
     * the set starts empty.
     */
    public val handovers: StateFlow<Set<SpaceId>>

    /** Invitations received and not yet answered, oldest first. */
    public val offers: StateFlow<List<SpaceOfferView>>

    /** Creates a space owned by the local account and invites [invites] to it; the invites follow the creation. */
    public suspend fun createSpace(
        name: String,
        invites: Set<AccountId> = emptySet(),
    ): CreateResult<SpaceId, SpaceEventRefusal>

    /**
     * Creates a room in the space (admin). [defaultRoleBits] are the bits the default role holds on it, `READ`
     * included when every member reads it; without `READ` only the admins are in the room. A room created by a
     * non-owner admin gets its room admins and invites from the owner's device.
     */
    public suspend fun createRoom(
        spaceId: SpaceId,
        name: String,
        type: RoomType,
        defaultRoleBits: Set<AccessBit>,
    ): CreateResult<RoomId, SpaceEventRefusal>

    /**
     * Sets the bits [roleId] holds on [roomId] (admin), the default role or a live custom role. A role reading the
     * room (`READ`) puts its holders in it; the bits beyond `READ` become the holders' extra bits. A role without
     * `READ` leaves the room to its other readers. Refuses with [SpaceEventRefusal.RoleNotFound] for an unknown role.
     */
    public suspend fun setRoleAccess(
        spaceId: SpaceId,
        roomId: RoomId,
        roleId: RoleId,
        bits: Set<AccessBit>,
    ): Outcome<SpaceEventRefusal>

    /** Creates a custom role (admin) with the text metadata [fields] (`name`, `colour`, `order`, `hoist`, ...); it holds no bits yet. */
    public suspend fun createRole(
        spaceId: SpaceId,
        fields: Map<String, String>,
    ): CreateResult<RoleId, SpaceEventRefusal>

    /** Sets or, with a null value, removes text metadata keys of [roleId] (admin), the default role included; other keys stay. */
    public suspend fun setRoleMetadata(
        spaceId: SpaceId,
        roleId: RoleId,
        fields: Map<String, String?>
    ): Outcome<SpaceEventRefusal>

    /**
     * Gives [target] the custom role [roleId] (admin). The target must be an `ACTIVE` member not holding it; the
     * default role is implicit and never assigned. The role's access to the rooms follows.
     */
    public suspend fun assignRole(spaceId: SpaceId, target: AccountId, roleId: RoleId): Outcome<SpaceEventRefusal>

    /** Takes the custom role [roleId] from [target] (admin), who must hold it. */
    public suspend fun unassignRole(spaceId: SpaceId, target: AccountId, roleId: RoleId): Outcome<SpaceEventRefusal>

    /** Deletes the custom role [roleId] for good (admin): its holders and its access to every room go with it. The default role cannot be deleted. */
    public suspend fun deleteRole(spaceId: SpaceId, roleId: RoleId): Outcome<SpaceEventRefusal>

    public suspend fun setRoomArchived(spaceId: SpaceId, roomId: RoomId, archived: Boolean): Outcome<SpaceEventRefusal>
    public suspend fun setJoinPolicy(spaceId: SpaceId, policy: JoinPolicy): Outcome<SpaceEventRefusal>

    /** Sets or, with a null value, removes text metadata keys of the space (`name`, ...); other keys stay. */
    public suspend fun setSpaceMetadata(spaceId: SpaceId, fields: Map<String, String?>): Outcome<SpaceEventRefusal>

    /**
     * Sets or removes the space's pictures (admin), keyed by media key ([SpaceMediaKeys]); a key left out or mapped to
     * [ProfileImageChange.Keep] stays as it is. A key must be well-formed (`a-z 0-9 . _ -`, at most 64 characters).
     * A replaced picture reaches the other members like an account's profile image.
     */
    public suspend fun setSpaceMedia(
        spaceId: SpaceId,
        changes: Map<String, ProfileImageChange>
    ): Outcome<SpaceEventRefusal>

    public suspend fun setRoomMetadata(
        spaceId: SpaceId,
        roomId: RoomId,
        fields: Map<String, String?>
    ): Outcome<SpaceEventRefusal>

    /** Owner only. Archiving makes every linked room read-only; structural management stays live. */
    public suspend fun archiveSpace(spaceId: SpaceId): Outcome<SpaceEventRefusal>
    public suspend fun unarchiveSpace(spaceId: SpaceId): Outcome<SpaceEventRefusal>

    /**
     * Invites [target] (admin): the control and room invites, then an offer carrying the frontiers to join on. An
     * account already invited is only sent the offer again, so resending writes nothing to the space.
     */
    public suspend fun invite(spaceId: SpaceId, target: AccountId): Outcome<SpaceEventRefusal>

    /** Sends [target] an offer for an open space (any member). */
    public suspend fun shareOffer(spaceId: SpaceId, target: AccountId): Outcome<SpaceEventRefusal>

    /** Joins the control room on the offer's parents; the room joins are the reconciler's. */
    public suspend fun acceptOffer(spaceId: SpaceId, inviter: AccountId): Outcome<SpaceEventRefusal>
    public suspend fun dismissOffer(spaceId: SpaceId, inviter: AccountId)

    /**
     * Leaves the space and its rooms. The owner's leave is the handover and needs a [successor]; others take none.
     * The handover writes the control room's, then every room the owner owns (the successor becomes that room's
     * owner even when not in it, unless banned there); see [handovers] for its progress.
     */
    public suspend fun leave(spaceId: SpaceId, successor: AccountId? = null): Outcome<SpaceEventRefusal>

    public suspend fun kick(spaceId: SpaceId, target: AccountId): Outcome<SpaceEventRefusal>
    public suspend fun ban(spaceId: SpaceId, target: AccountId): Outcome<SpaceEventRefusal>
    public suspend fun unban(spaceId: SpaceId, target: AccountId): Outcome<SpaceEventRefusal>

    /** Withdraws the invitation of an `INVITED` account. */
    public suspend fun withdrawInvite(spaceId: SpaceId, target: AccountId): Outcome<SpaceEventRefusal>
    public suspend fun grantAdmin(spaceId: SpaceId, target: AccountId): Outcome<SpaceEventRefusal>
    public suspend fun revokeAdmin(spaceId: SpaceId, target: AccountId): Outcome<SpaceEventRefusal>
}
