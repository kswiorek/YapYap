package org.yapyap.orchestrator.fold.room

import org.yapyap.orchestrator.store.PairRelation
import org.yapyap.orchestrator.store.RoomSettings
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoleId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.envelopes.AccountSetting
import org.yapyap.protocol.envelopes.MediaRef
import org.yapyap.protocol.envelopes.RoomEventPayload
import kotlin.time.Instant

/** One fold input node. Null [event] rows (content messages) ride the order as no-ops:
 * they are needed for ancestry closures and canonical positions but never exercise
 * authority, except pins, which are judged but change nothing. */
internal data class RoomFoldNode(
    val id: MessageId,
    val authorAccountId: AccountId,
    /** The author's signed time; a DM's relation records when a request was sent and declined (§4.4). */
    val createdAt: Instant,
    val event: RoomEventPayload?,
    /** The node is a `Pin`; the fold judges its validity by the author's `PIN` bit. Such nodes carry a null [event]. */
    val pin: Boolean,
)

/**
 * Genesis: the unique `VERIFIED` empty-`prevIds` `RoomCreated` node. Self-certifying
 * `roomId`s admit exactly one genesis per room, so no most-descendants resolution exists
 * here — the adapter resolves it defensively and the core recognizes it by [nodeId].
 */
internal data class RoomGenesisInfo(val nodeId: MessageId)

/**
 * Chain-derived member projection. Removal is a status, never a role.
 *
 * [removalNodeId] is the member's `READ` boundary: the node at which it last stopped holding
 * `READ` (its removal or ban). Null while `ACTIVE`; always set on `REMOVED`; on `BANNED` and
 * `INVITED` set only when the account held `READ` before (an account that never held it has no
 * boundary, so nothing of its renders).
 */
internal data class FoldRoomMember(
    val accountId: AccountId,
    val role: RoomMemberRole,
    val status: RoomMemberStatus,
    val removalNodeId: MessageId? = null,
    /** Bits an admin's `SetAccess` granted beyond the room's default bits; cleared when the member leaves `ACTIVE`. */
    val extraBits: Set<AccessBit> = emptySet(),
    /**
     * Effective bits: `READ` plus the default and extra bits (every bit for admins and the owner), without
     * `WRITE`/`REACT`/`PIN` while an ordinary room is archived. Empty unless `ACTIVE`.
     */
    val accessBits: Set<AccessBit> = emptySet(),
    /** The control-room node cited by the last applied event that changed this member; null when none cited one. */
    val cause: MessageId? = null,
    /** How the member entered `ACTIVE`; null unless `ACTIVE`. Kept through role changes, replaced on re-entry. */
    val admission: MemberAdmission? = null,
)

/**
 * The node that made a member `ACTIVE` and the accounts that authorised it: the author of the genesis, of the
 * `MemberAdd`, the inviters an own `MemberJoin` answered, or the room owner for an open join. The authorisers' devices
 * push the room's history to the new member.
 */
internal data class MemberAdmission(val nodeId: MessageId, val authorisers: Set<AccountId>)

/**
 * A control room's keyed state (docs/modules/spaces/spaces.md §C.3), per key last-writer-wins in canonical
 * order. Metadata is fold-opaque: the fold merges the diffs and never reads the values.
 */
internal data class SpaceState(
    val metadata: Map<String, String>,
    val media: Map<String, MediaRef>,
    /** The catalog: each linked room with the type the link declared. A link is permanent. */
    val links: Map<RoomId, RoomType>,
    /** The access map: the bits each role (the default role or a live custom role) holds on each room. */
    val access: Map<Pair<RoomId, RoleId>, Set<AccessBit>>,
    /** The rooms whose archive intent is set. */
    val roomArchived: Set<RoomId>,
    val roomMetadata: Map<RoomId, Map<String, String>>,
    val roomMedia: Map<RoomId, Map<String, MediaRef>>,
    /** Accounts that handed the space over (§C.6): a room one of them still owns stays linked until its own handover. */
    val formerOwners: Set<AccountId>,
    /** The live custom roles in creation order (canonical); the default role is implicit and never listed. A deleted role is gone for good. */
    val roles: List<RoleId>,
    /** The custom roles each `ACTIVE` member holds; an account with none has no entry. */
    val assignments: Map<AccountId, Set<RoleId>>,
    /** Per role, the merged metadata diffs (fold-opaque): the live custom roles and the default role; empty roles have no entry. */
    val roleMetadata: Map<RoleId, Map<String, String>>,
)

/**
 * Shadow state only (§4) — no verdict map is written (authenticity-only verdicts, §3).
 * The ever-validly-member set is `members.keys` (`REMOVED` and `BANNED` rows are retained
 * as boundary sources). [ownerAccountId] is null only pre-genesis.
 */
internal data class RoomFoldOutput(
    val members: Map<AccountId, FoldRoomMember>,
    val ownerAccountId: AccountId?,
    /** The genesis room type; null only pre-genesis. */
    val roomType: RoomType?,
    val settings: RoomSettings,
    /** Per (account, bit) the node at which the account last stopped holding a non-`READ` bit. */
    val boundaries: Map<Pair<AccountId, AccessBit>, MessageId>,
    /** Non-null only for `SPACE_CONTROL` rooms. */
    val space: SpaceState?,
    /** Non-null only for `DIRECT` rooms: the pair's base relation (docs/modules/friends/friends.md §4.2). */
    val relation: PairRelation?,
    /** Non-null only for `SELF` rooms: the account's settings that are set (docs/greenfield/self-room.md §3). */
    val accountSettings: List<AccountSetting>?,
)

/**
 * One key of the concurrency rule (docs/modules/spaces/spaces.md §C.2, R3): a narrowing applied on a key
 * voids every widening on the same key concurrent with it. Each key holds one grant, true when it
 * gives access ([initialGrant] before anything wrote it).
 */
internal sealed interface AccessKey {
    val initialGrant: Boolean

    /** (account, `READ`): membership itself. Its events have a fixed direction, so it holds no grant history. */
    data class Membership(val accountId: AccountId) : AccessKey {
        override val initialGrant: Boolean get() = false
    }

    /** One bit of a member's extra bits. */
    data class ExtraBit(val accountId: AccountId, val bit: AccessBit) : AccessKey {
        override val initialGrant: Boolean get() = false
    }

    /** One bit of the room's default bits. */
    data class DefaultBit(val bit: AccessBit) : AccessKey {
        override val initialGrant: Boolean get() = bit in RoomSettings.STANDALONE.defaultBits
    }

    /** The join policy; open grants. */
    data object JoinPolicyOpen : AccessKey {
        override val initialGrant: Boolean get() = false
    }

    /** The archive setting; not archived grants. */
    data object NotArchived : AccessKey {
        override val initialGrant: Boolean get() = true
    }

    /** One bit of one role's access on one room, in a control room's access map. */
    data class SpaceAccess(val roomId: RoomId, val roleId: RoleId, val bit: AccessBit) : AccessKey {
        override val initialGrant: Boolean get() = false
    }

    /**
     * One custom role held by one account in a control room. Its events have a fixed direction (unassign narrows,
     * assign widens), so it holds no grant history; an unassign voids a concurrent assign.
     */
    data class RoleAssignment(val accountId: AccountId, val roleId: RoleId) : AccessKey {
        override val initialGrant: Boolean get() = false
    }

    /** A room's archive intent in a control room; not archived grants. */
    data class SpaceRoomNotArchived(val roomId: RoomId) : AccessKey {
        override val initialGrant: Boolean get() = true
    }

    /**
     * A `DIRECT` room's base relation (docs/modules/friends/friends.md §4.2). `FRIEND` is its only widening; every other
     * relation event that changes it narrows, so a request or accept concurrent with a withdraw, decline, removal or
     * block is void. Fixed direction, no grant history.
     */
    data object Relation : AccessKey {
        override val initialGrant: Boolean get() = false
    }

    /**
     * One account's block in a `DIRECT` room; not blocked grants. A block narrows, an unblock widens. Its history says
     * whether a none was written while its author's block was on, in the author's own view (its ancestry).
     */
    data class Block(val accountId: AccountId) : AccessKey {
        override val initialGrant: Boolean get() = true
    }
}

internal data class RoomReplayResult(
    val output: RoomFoldOutput,
    /** First-in-canonical-order defining seal node per sealed account. */
    val seals: Map<AccountId, MessageId>,
    /** The narrowings this walk applied, per key. */
    val narrowings: Map<AccessKey, Set<MessageId>>,
    /** The pin nodes valid at their position in this walk; the fixpoint's are the committed ones. */
    val validPins: Set<MessageId>,
)

/**
 * The revocation footprint of one walk — the restart loop's fixpoint key: the seals
 * (`MemberRemove`, `MemberBan` and `RemoveAdmin` mint the same interval-scoped seal) and the
 * applied narrowings, so a narrowing later in canonical order voids an earlier concurrent widening
 * on the restart.
 */
internal data class RoomRevocationState(
    val seals: Map<AccountId, MessageId>,
    val narrowings: Map<AccessKey, Set<MessageId>>,
)

/**
 * A `MemberJoin` the local account published: the room, the [parents] the joiner had seen (which this device may not
 * hold), and the [candidates] the join was pushed to, who are also asked for those parents.
 */
internal data class PublishedJoin(
    val roomId: RoomId,
    val parents: List<MessageId>,
    val candidates: Set<AccountId>,
)
