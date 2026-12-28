package org.yapyap.orchestrator.runtime.room

import kotlinx.coroutines.flow.StateFlow
import org.yapyap.orchestrator.runtime.CreateResult
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId

/**
 * GUI-facing chat management: room list, room headers, room creation, and room
 * membership ops. Creation and membership changes publish real room-DAG events
 * (genesis + MemberAdd/MemberRemove/AddAdmin/RemoveAdmin) via the room-event
 * projector's publish path; the fold (not the service) decides what lands.
 */
public interface RoomService {
    /**
     * Every room the local account sees: the standalone rooms and the rooms of spaces it is `ACTIVE` in, each row
     * carrying its `spaceId`, its effective `archived` and its display name. Never GLOBAL, a control room, a room
     * claiming a space without a valid link, or a provisional UNKNOWN room (until its genesis folds). The account's self
     * room is always among them once this device is confirmed, also before anything is written in it. A space's
     * members, roles and room order come from `SpaceService`. Projection order —
     * message-derived ordering (e.g. by last activity) is composed by the GUI
     * from `MessagingService.roomPreview`, which owns all message reads.
     */
    public val rooms: StateFlow<List<RoomDetails>>

    /**
     * Chat-header detail of any room, space rooms included; null for unknown rooms and control rooms. The DM of the
     * local account with another account is known before anything of it is stored: both `ACTIVE`, every bit, nothing
     * written yet, so the GUI can open it and the first write creates it. So is the account's self room.
     */
    public suspend fun room(roomId: RoomId): RoomDetails?

    /** The local account's DM with [account], whether or not anything of it exists yet; null for the local account. */
    public suspend fun directRoom(account: AccountId): RoomId?

    /**
     * Create a direct or group chat with [members]. Publishes the `RoomCreated`
     * genesis (the creator authors it and becomes OWNER by definition; the
     * member list seeds the room) and broadcasts it to the folded member set —
     * discovery is push, then frontier sync takes over. The creator is always
     * included in the genesis list. A null or blank [name] creates an unnamed
     * room (empty name — the GUI renders participant names). Refusals are values;
     * infra failures throw.
     */
    public suspend fun createRoom(name: String?, members: Set<AccountId>): CreateResult<RoomId, CreateRoomRefusal>

    /**
     * Membership ops (admin-gated unless noted). The service pre-checks against
     * our own projection for UX (refusals are values); the fold ignores invalid
     * events regardless, so a revocation race degrades to a no-op publish, never
     * a fork. Infra failures throw.
     */
    public suspend fun addMember(roomId: RoomId, target: AccountId): Outcome<RoomEventRefusal>
    public suspend fun removeMember(roomId: RoomId, target: AccountId): Outcome<RoomEventRefusal>
    public suspend fun grantAdmin(roomId: RoomId, target: AccountId): Outcome<RoomEventRefusal>
    public suspend fun revokeAdmin(roomId: RoomId, target: AccountId): Outcome<RoomEventRefusal>

    /**
     * Own-account leave (always allowed for non-owners). The owner's own leave
     * is the handover: it requires [successorAccountId] (an ACTIVE member that
     * is not the leaver) and atomically transfers OWNER + admin to them. A room of a space is left
     * only by leaving the space (`SpaceService.leave`): this refuses with `RoomEventRefusal.SpaceRoom`, as do
     * [addMember], [removeMember], [grantAdmin] and [revokeAdmin] on a room of a space. On a DM they all refuse with
     * `RoomEventRefusal.DirectRoom`, on the self room with `RoomEventRefusal.SelfRoom`.
     */
    public suspend fun leaveRoom(roomId: RoomId, successorAccountId: AccountId? = null): Outcome<RoomEventRefusal>
}
