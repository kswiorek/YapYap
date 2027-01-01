package org.yapyap.orchestrator.fold.room

import org.yapyap.orchestrator.dag.DirectPair
import org.yapyap.orchestrator.store.PairRelation
import org.yapyap.orchestrator.store.RelationState
import org.yapyap.orchestrator.store.RoomSettings
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccessBits
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.JoinPolicy
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoleId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.envelopes.AccountSetting
import org.yapyap.protocol.envelopes.MediaEntry
import org.yapyap.protocol.envelopes.MediaRef
import org.yapyap.protocol.envelopes.MetadataEntry
import org.yapyap.protocol.envelopes.RelationValue
import org.yapyap.protocol.envelopes.RoomEventPayload
import org.yapyap.protocol.envelopes.SettingEntry
import org.yapyap.protocol.envelopes.SettingKeys
import org.yapyap.protocol.envelopes.hasEntryShapeProblems
import org.yapyap.protocol.envelopes.hasMediaShapeProblems

/*
 * Pure fold core of a room's DAG (docs/modules/room events.md, docs/modules/spaces/spaces.md §C.2–§C.3).
 * No crypto oracles, no verdict output; the engine precomputes authenticity and the
 * adapter feeds the filtered order only. Same stored set folds identically everywhere.
 */

/** Room types a catalog link may declare (an unknown type decodes to `UNSUPPORTED` and is kept, R19). */
private val LINKABLE_TYPES: Set<RoomType> = setOf(RoomType.TEXT_CHANNEL, RoomType.VOICE_CHANNEL, RoomType.UNSUPPORTED)

/**
 * Oscillation selection: most seals in effect wins (contested principal loses), then most
 * narrowings; ties break by canonical node order. Deterministic, hence universal.
 * Mirrors `revocationRank`.
 */
private val roomRevocationRank = compareBy<RoomReplayResult>(
    { it.seals.size },
    { it.narrowings.values.sumOf { nodes -> nodes.size } },
    { it.seals.values.flatten().map { node -> node.toString() }.sorted().joinToString() },
    { it.narrowings.values.flatten().map { node -> node.toString() }.sorted().joinToString() },
)

/**
 * Restart loop over carried seals and narrowings. A backdated event sorting before its
 * revocation, or a widening sorting before a concurrent narrowing, is caught on the restart,
 * where the revocation is known from the start; a repeated state means the walks cycle (mutual
 * destruction), so the maximal fixpoint is kept. Pure function of the inputs — and non-suspend:
 * the room tier has no crypto oracles.
 *
 * [defaultRoleId] is the space's default role, needed only for `SPACE_CONTROL` rooms: it always exists, and
 * no event may create, assign or delete it.
 */
internal fun roomFoldToFixpoint(
    order: List<MessageId>,
    nodes: Map<MessageId, RoomFoldNode>,
    ancestors: Map<MessageId, Set<MessageId>>,
    genesis: RoomGenesisInfo?,
    defaultRoleId: RoleId? = null,
    onOscillation: () -> Unit = {},
    onWalk: (walkIndex: Int, result: RoomReplayResult) -> Unit = { _, _ -> },
): RoomReplayResult {
    val history = LinkedHashMap<RoomRevocationState, RoomReplayResult>()
    var carried = RoomRevocationState(emptyMap(), emptyMap())
    var current = replayRoomFold(order, nodes, ancestors, genesis, defaultRoleId, carried)
    var walkIndex = 0
    onWalk(walkIndex, current)
    while (true) {
        val found = RoomRevocationState(current.seals, current.narrowings)
        if (found == carried) break
        if (found in history) {
            current = (history.values + current).maxWithOrNull(roomRevocationRank) ?: current
            onOscillation()
            break
        }
        history[found] = current
        carried = found
        current = replayRoomFold(order, nodes, ancestors, genesis, defaultRoleId, carried)
        walkIndex++
        onWalk(walkIndex, current)
    }
    return current
}

/**
 * One replay walk. Every id in [order] is replayed; null-`event` rows are no-ops and
 * bad shapes fail closed.
 *
 * Contract on [order]: the adapter-filtered fold set — `VERIFIED` ∧ stored-flag rows
 * (all payload types). The set is ancestor-closed because the flag requires every
 * ancestor `VERIFIED` (docs/modules/room events.md §4, §11) — so every id the walk queries
 * from [ancestors] is in [order].
 */
internal fun replayRoomFold(
    order: List<MessageId>,
    nodes: Map<MessageId, RoomFoldNode>,
    ancestors: Map<MessageId, Set<MessageId>>,
    genesis: RoomGenesisInfo?,
    defaultRoleId: RoleId?,
    carried: RoomRevocationState,
): RoomReplayResult = RoomFoldWalk(order, nodes, ancestors, genesis, defaultRoleId, carried).run()

/**
 * The state of one walk and its handlers, one per event kind. Every admin-gated handler uses
 * [authorized]: effective admin at position, not sealed by a demotion.
 *
 * The concurrency rule (R3): each event's effect is classified per [AccessKey]. Membership events
 * have a fixed direction (remove and ban narrow, add, invite, join and unban widen), as do role events
 * (unassign narrows, assign widens). A value-set
 * (`SetAccess`, `SettingSet`, `SpaceRoomAccessSet`, `SpaceRoomSettingSet`) is a diff against what
 * its author saw — the last write on the key in its ancestry — so a key the author left as it saw
 * it is not touched, and a stale author cannot undo a concurrent change by restating an old value.
 * A widening is void when an applied narrowing on the same key (this walk's or a carried one) is
 * concurrent with it.
 */
private class RoomFoldWalk(
    private val order: List<MessageId>,
    private val nodes: Map<MessageId, RoomFoldNode>,
    private val ancestors: Map<MessageId, Set<MessageId>>,
    private val genesis: RoomGenesisInfo?,
    private val defaultRoleId: RoleId?,
    private val carried: RoomRevocationState,
) {
    private val members = LinkedHashMap<AccountId, FoldRoomMember>()
    private var owner: AccountId? = null
    private var roomType: RoomType? = null
    private var defaultBits: Set<AccessBit> = RoomSettings.STANDALONE.defaultBits
    private var joinPolicy: JoinPolicy = RoomSettings.STANDALONE.joinPolicy
    private var archived: Boolean = RoomSettings.STANDALONE.archived
    private var settingsCause: MessageId? = null
    private val boundaries = LinkedHashMap<Pair<AccountId, AccessBit>, MessageId>()

    /** The accounts whose valid invites an `INVITED` member holds; gone as soon as it leaves `INVITED`. */
    private val inviters = LinkedHashMap<AccountId, LinkedHashSet<AccountId>>()
    private var space: SpaceBuilder? = null

    private val walkSeals = LinkedHashMap<AccountId, MutableSet<MessageId>>()

    /** Accounts that handed the room over: their own leave seals them, and no removal of the gone account adds to it. */
    private val formerOwners = HashSet<AccountId>()
    private val walkNarrowings = LinkedHashMap<AccessKey, MutableSet<MessageId>>()

    /** Applied writes per value key, in canonical order: what an author saw is the last one in its ancestry. */
    private val writes = HashMap<AccessKey, MutableList<Pair<MessageId, Boolean>>>()
    private val validPins = LinkedHashSet<MessageId>()
    private val positionOf: Map<MessageId, Int> = order.withIndex().associate { (index, id) -> id to index }

    /** A `DIRECT` room's pair, its base relation, and each account's active block node (§4.2, §4.6). */
    private var pair: DirectPair? = null
    private var relation: PairRelation = PairRelation.NONE
    private val blocks = LinkedHashMap<AccountId, MessageId>()

    /** A `SELF` room's settings by key, also those taken back: an initial write counts only for a key not in here. */
    private val accountSettings = LinkedHashMap<String, AccountSetting>()

    private val isControlRoom: Boolean get() = roomType == RoomType.SPACE_CONTROL
    private val isDirect: Boolean get() = roomType == RoomType.DIRECT
    private val isSelf: Boolean get() = roomType == RoomType.SELF

    fun run(): RoomReplayResult {
        // The defining genesis applies first: a DM may hold several roots, and a node on another root can sort before
        // it, yet must already see the room's type and members.
        genesis?.let { info ->
            val node = nodes.getValue(info.nodeId)
            when (val event = node.event) {
                is RoomEventPayload.RoomCreated -> onGenesis(node, event)
                is RoomEventPayload.SelfRoomCreated -> onSelfGenesis(node)
                else -> Unit
            }
        }
        for (id in order) {
            val node = nodes.getValue(id)
            if (node.pin) {
                judgePin(node)
                continue
            }
            val event = node.event ?: continue
            // A DM is frozen (docs/modules/friends/friends.md §3.4): only its relation events change it.
            if (isDirect && event !is RoomEventPayload.RelationSet) continue
            // So is a self room: only the account's settings change it.
            if (isSelf && event !is RoomEventPayload.AccountSettingsSet) continue
            when (event) {
                is RoomEventPayload.RoomCreated, is RoomEventPayload.SelfRoomCreated -> Unit
                is RoomEventPayload.MemberAdd -> onMemberAdd(node, event)
                is RoomEventPayload.MemberRemove -> onMemberRemove(node, event)
                is RoomEventPayload.AddAdmin -> onAddAdmin(node, event)
                is RoomEventPayload.RemoveAdmin -> onRemoveAdmin(node, event)
                is RoomEventPayload.MemberInvite -> onMemberInvite(node, event)
                is RoomEventPayload.MemberJoin -> onMemberJoin(node)
                is RoomEventPayload.MemberBan -> onMemberBan(node, event)
                is RoomEventPayload.MemberUnban -> onMemberUnban(node, event)
                is RoomEventPayload.SetAccess -> onSetAccess(node, event)
                is RoomEventPayload.SettingSet -> onSettingSet(node, event)
                is RoomEventPayload.SpaceMetadataSet -> onSpaceMetadataSet(node, event)
                is RoomEventPayload.SpaceRoomLink -> onSpaceRoomLink(node, event)
                is RoomEventPayload.SpaceRoomAccessSet -> onSpaceRoomAccessSet(node, event)
                is RoomEventPayload.SpaceRoomSettingSet -> onSpaceRoomSettingSet(node, event)
                is RoomEventPayload.SpaceRoomMetadataSet -> onSpaceRoomMetadataSet(node, event)
                is RoomEventPayload.RoleCreated -> onRoleCreated(node, event)
                is RoomEventPayload.RoleMetadataSet -> onRoleMetadataSet(node, event)
                is RoomEventPayload.RoleAssign -> onRoleAssign(node, event)
                is RoomEventPayload.RoleUnassign -> onRoleUnassign(node, event)
                is RoomEventPayload.RoleDeleted -> onRoleDeleted(node, event)
                is RoomEventPayload.RelationSet -> onRelationSet(node, event)
                is RoomEventPayload.AccountSettingsSet -> onAccountSettingsSet(node, event)
                is RoomEventPayload.Unknown ->
                    error("fold invariant violated: an unknown event is UNSUPPORTED, never in the fold set")
            }
        }
        return RoomReplayResult(
            output = RoomFoldOutput(
                members = members,
                ownerAccountId = owner,
                roomType = roomType,
                settings = RoomSettings(defaultBits, joinPolicy, archived, settingsCause),
                boundaries = boundaries,
                space = space?.build(),
                relation = relation.takeIf { isDirect },
                accountSettings = accountSettings.values.filter { it.isSet }.takeIf { isSelf },
            ),
            seals = walkSeals,
            narrowings = walkNarrowings,
            validPins = validPins,
        )
    }

    // ------------------------------------------------------------------
    // Genesis and membership
    // ------------------------------------------------------------------

    private fun onGenesis(node: RoomFoldNode, event: RoomEventPayload.RoomCreated) {
        val id = node.id
        if (id != genesis?.nodeId) return
        if (event.roomType == RoomType.DIRECT) {
            onDirectGenesis(node, event)
            return
        }
        val author = node.authorAccountId
        roomType = event.roomType
        // A control room starts with its author alone, who owns it; joining a space is voluntary. A foreign owner
        // is honoured only for a space room (R7) and only among the initial members: nobody has a standalone room,
        // and its handover duty, imposed on them.
        val claimedOwner = event.owner?.takeIf { event.spaceId != null && it in event.initialMemberIds }
        val ownerId = if (isControlRoom) author else claimedOwner ?: author
        owner = ownerId
        val admission = MemberAdmission(id, setOf(author))
        put(ownerId, RoomMemberRole.OWNER, RoomMemberStatus.ACTIVE, admission = admission)
        // An author creating a room for another owner (a space admin creating a space room) administers it.
        if (author != ownerId) put(author, RoomMemberRole.ADMIN, RoomMemberStatus.ACTIVE, admission = admission)
        if (!isControlRoom) {
            for (memberId in event.initialMemberIds) {
                if (memberId !in members) {
                    put(memberId, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE, admission = admission)
                }
            }
        }
        // Genesis bans (R8): never held READ here, so no boundary. The owner is unbannable.
        for (banned in event.bans) {
            if (banned != ownerId) put(banned, RoomMemberRole.MEMBER, RoomMemberStatus.BANNED)
        }
        applyGenesisSettings(id, event.settings)
        if (isControlRoom) space = SpaceBuilder()
        refreshAll(id)
    }

    /**
     * A DM's genesis (§3.3–§3.4): both accounts `ACTIVE` members holding every bit. The owner slot is shadow state
     * only — nothing in a frozen room reads it — so which of several geneses defines the room changes nothing.
     */
    private fun onDirectGenesis(node: RoomFoldNode, event: RoomEventPayload.RoomCreated) {
        val accounts = event.initialMemberIds.distinct()
        if (accounts.size != 2) return // the engine rejects this shape; fail closed
        roomType = RoomType.DIRECT
        pair = DirectPair(accounts[0], accounts[1])
        owner = node.authorAccountId
        defaultBits = AccessBit.GRANTABLE
        val admission = MemberAdmission(node.id, setOf(node.authorAccountId))
        for (account in accounts) put(account, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE, admission = admission)
        refreshAll(node.id)
    }

    /** A self room's genesis: its account is the one member, holding every bit. Another genesis of it says the same. */
    private fun onSelfGenesis(node: RoomFoldNode) {
        roomType = RoomType.SELF
        owner = node.authorAccountId
        defaultBits = AccessBit.GRANTABLE
        val admission = MemberAdmission(node.id, setOf(node.authorAccountId))
        put(node.authorAccountId, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE, admission = admission)
        refreshAll(node.id)
    }

    private fun onAccountSettingsSet(node: RoomFoldNode, event: RoomEventPayload.AccountSettingsSet) {
        if (!isSelf || node.authorAccountId != owner) return
        // Read before the event's own settings go in: they are written at once.
        val before = accountSettings.keys.toSet()
        for (setting in event.settings) {
            val key = setting.key ?: continue
            if (event.initial && key in before) continue
            accountSettings[key] = setting
        }
    }

    private fun applyGenesisSettings(id: MessageId, settings: List<SettingEntry>) {
        for (entry in settings) {
            when (entry.key) {
                SettingKeys.DEFAULT_BITS -> defaultBits = parseDefaultBits(entry.value)
                SettingKeys.JOIN_POLICY -> joinPolicy = parseJoinPolicy(entry.value)
                SettingKeys.ARCHIVED -> archived = parseArchived(entry.value)
            }
        }
        for (bit in AccessBit.GRANTABLE) recordWrite(AccessKey.DefaultBit(bit), id, bit in defaultBits)
        recordWrite(AccessKey.JoinPolicyOpen, id, joinPolicy == JoinPolicy.OPEN)
        recordWrite(AccessKey.NotArchived, id, !archived)
    }

    private fun onMemberAdd(node: RoomFoldNode, event: RoomEventPayload.MemberAdd) {
        // Joining a space is voluntary: a control room ignores adds.
        if (isControlRoom || !authorized(node, event)) return
        val target = event.targetAccountId
        val current = members[target]
        // Fresh add, re-add or an invitee added outright; never an ACTIVE duplicate or a banned account.
        if (current != null && current.status != RoomMemberStatus.REMOVED && current.status != RoomMemberStatus.INVITED) {
            return
        }
        if (voidedWidening(AccessKey.Membership(target), node.id)) return
        val admission = MemberAdmission(node.id, setOf(node.authorAccountId))
        put(target, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE, cause = event.cause, admission = admission)
        refresh(target, node.id)
    }

    private fun onMemberRemove(node: RoomFoldNode, event: RoomEventPayload.MemberRemove) {
        val id = node.id
        val author = node.authorAccountId
        val target = event.targetAccountId
        if (author == target && author == owner) {
            onHandover(node, event)
            return
        }
        // The successor field is owner-only: any other `MemberRemove` carrying one is ignored whole (no smuggling).
        if (event.successorAccountId != null) return
        if (author != target) {
            // Admin-gated removal of another account; the owner is irrevocable, but the attempt still narrows the
            // target's membership, so a handover to it that is concurrent with the attempt is void.
            if (!authorized(node, event)) return
            if (target == owner) {
                recordNarrowing(AccessKey.Membership(target), id)
                return
            }
        }
        recordNarrowing(AccessKey.Membership(target), id)
        val current = members[target] ?: return
        when (current.status) {
            RoomMemberStatus.ACTIVE -> {
                // Removal resets the role: admin-ness is meaningless while removed.
                put(target, RoomMemberRole.MEMBER, RoomMemberStatus.REMOVED, removalNodeId = id, cause = event.cause)
                mintSeal(target, id)
                refresh(target, id)
            }
            // Withdrawing an invite (or declining one): back to the account's earlier state.
            RoomMemberStatus.INVITED -> restoreFormer(current, event.cause)
            RoomMemberStatus.REMOVED, RoomMemberStatus.BANNED -> mintSealOnFormerMember(target, id)
        }
    }

    /**
     * Owner handover: the owner's own leave carrying a successor. Honored only in that shape —
     * one atomic transition, no zero-owner window. A control room needs the successor `ACTIVE` in it; an ordinary
     * room only needs it not banned, and the handover makes it the `ACTIVE` owner. That activation widens the
     * successor's membership, so a concurrent narrowing voids it and the whole handover is ignored.
     */
    private fun onHandover(node: RoomFoldNode, event: RoomEventPayload.MemberRemove) {
        val id = node.id
        val author = node.authorAccountId
        val successor = event.successorAccountId ?: return
        if (successor == author) return
        val successorMember = members[successor]
        val successorStatus = successorMember?.status
        if (successorStatus == RoomMemberStatus.BANNED) return
        if (isControlRoom && successorStatus != RoomMemberStatus.ACTIVE) return
        if (voidedWidening(AccessKey.Membership(successor), id)) return
        recordNarrowing(AccessKey.Membership(author), id)
        put(author, RoomMemberRole.MEMBER, RoomMemberStatus.REMOVED, removalNodeId = id, cause = event.cause)
        mintSeal(author, id)
        if (successorMember != null && successorStatus == RoomMemberStatus.ACTIVE) {
            members[successor] = successorMember.copy(role = RoomMemberRole.OWNER)
        } else {
            put(
                successor,
                RoomMemberRole.OWNER,
                RoomMemberStatus.ACTIVE,
                admission = MemberAdmission(id, setOf(author)),
            )
        }
        owner = successor
        formerOwners += author
        space?.run { formerOwners += author }
        refresh(listOf(author, successor), id)
    }

    private fun onAddAdmin(node: RoomFoldNode, event: RoomEventPayload.AddAdmin) {
        if (!authorized(node, event)) return
        val target = event.targetAccountId
        val current = members[target] ?: return
        // Granting an ADMIN/OWNER: no-op.
        if (current.status != RoomMemberStatus.ACTIVE || current.role != RoomMemberRole.MEMBER) return
        members[target] = current.copy(role = RoomMemberRole.ADMIN, cause = event.cause)
        refresh(target, node.id)
    }

    private fun onRemoveAdmin(node: RoomFoldNode, event: RoomEventPayload.RemoveAdmin) {
        if (!authorized(node, event)) return
        val target = event.targetAccountId
        val current = members[target] ?: return
        // The owner is irrevocable: no forgery can strip the room's repair path.
        if (target == owner) return
        if (current.status != RoomMemberStatus.ACTIVE) {
            mintSealOnFormerMember(target, node.id)
            return
        }
        members[target] = current.copy(role = RoomMemberRole.MEMBER, cause = event.cause)
        mintSeal(target, node.id)
        refresh(target, node.id)
    }

    private fun onMemberInvite(node: RoomFoldNode, event: RoomEventPayload.MemberInvite) {
        if (!authorized(node, event)) return
        val target = event.targetAccountId
        val current = members[target]
        if (current != null && current.status != RoomMemberStatus.REMOVED && current.status != RoomMemberStatus.INVITED) {
            return
        }
        if (voidedWidening(AccessKey.Membership(target), node.id)) return
        // A further invite of an invitee changes nothing but who authorised the join.
        if (current?.status == RoomMemberStatus.INVITED) {
            inviters.getValue(target).add(node.authorAccountId)
            return
        }
        // A former member keeps its READ boundary while invited: its earlier messages still render.
        put(
            target,
            RoomMemberRole.MEMBER,
            RoomMemberStatus.INVITED,
            removalNodeId = current?.removalNodeId,
            cause = event.cause
        )
        inviters[target] = linkedSetOf(node.authorAccountId)
    }

    /**
     * The author's own join: allowed while it is invited, or while the join policy is open; never
     * while banned. Void when concurrent with a removal or ban of the joiner or a withdrawal of its
     * invite (all narrowings of its membership), or — for a join that relied on the open policy —
     * with a close of the policy.
     */
    private fun onMemberJoin(node: RoomFoldNode) {
        val id = node.id
        val author = node.authorAccountId
        val current = members[author]
        if (current?.status == RoomMemberStatus.ACTIVE || current?.status == RoomMemberStatus.BANNED) return
        val invited = current?.status == RoomMemberStatus.INVITED
        if (!invited && joinPolicy != JoinPolicy.OPEN) return
        if (voidedWidening(AccessKey.Membership(author), id)) return
        if (!invited && voidedWidening(AccessKey.JoinPolicyOpen, id)) return
        val authorisers = if (invited) inviters.getValue(author).toSet() else setOfNotNull(owner)
        put(author, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE, admission = MemberAdmission(id, authorisers))
        refresh(author, id)
    }

    private fun onMemberBan(node: RoomFoldNode, event: RoomEventPayload.MemberBan) {
        val id = node.id
        val target = event.targetAccountId
        if (!authorized(node, event)) return
        recordNarrowing(AccessKey.Membership(target), id)
        // The owner is irrevocable; the attempt still voids a concurrent handover to the target.
        if (target == owner) return
        val current = members[target]
        when (current?.status) {
            RoomMemberStatus.ACTIVE -> {
                put(target, RoomMemberRole.MEMBER, RoomMemberStatus.BANNED, removalNodeId = id, cause = event.cause)
                mintSeal(target, id)
                refresh(target, id)
            }
            // Not holding READ: the ban is no boundary; an earlier one stays.
            RoomMemberStatus.REMOVED, RoomMemberStatus.INVITED, null -> {
                put(
                    target,
                    RoomMemberRole.MEMBER,
                    RoomMemberStatus.BANNED,
                    removalNodeId = current?.removalNodeId,
                    cause = event.cause
                )
                if (current?.status == RoomMemberStatus.REMOVED) mintSealOnFormerMember(target, id)
            }

            RoomMemberStatus.BANNED -> mintSealOnFormerMember(target, id)
        }
    }

    private fun onMemberUnban(node: RoomFoldNode, event: RoomEventPayload.MemberUnban) {
        if (!authorized(node, event)) return
        val current = members[event.targetAccountId] ?: return
        if (current.status != RoomMemberStatus.BANNED) return
        if (voidedWidening(AccessKey.Membership(event.targetAccountId), node.id)) return
        restoreFormer(current, event.cause)
    }

    /**
     * Leaves [current] (`INVITED` or `BANNED`) for its earlier state: `REMOVED` with its boundary
     * when it held READ before, otherwise no row (it never held READ, so there is nothing to bound).
     */
    private fun restoreFormer(current: FoldRoomMember, cause: MessageId?) {
        val boundary = current.removalNodeId
        if (boundary == null) {
            members.remove(current.accountId)
            inviters.remove(current.accountId)
        } else {
            put(
                current.accountId,
                RoomMemberRole.MEMBER,
                RoomMemberStatus.REMOVED,
                removalNodeId = boundary,
                cause = cause
            )
        }
    }

    // ------------------------------------------------------------------
    // Access and settings
    // ------------------------------------------------------------------

    private fun onSetAccess(node: RoomFoldNode, event: RoomEventPayload.SetAccess) {
        if (!authorized(node, event)) return
        val target = event.target
        val current = members[target] ?: return
        if (current.status != RoomMemberStatus.ACTIVE) return
        val wanted = event.extraBits.known
        var extra = current.extraBits
        var touched = false
        for (bit in AccessBit.GRANTABLE) {
            val grant = applyValue(AccessKey.ExtraBit(target, bit), node.id, bit in wanted) ?: continue
            extra = if (grant) extra + bit else extra - bit
            touched = true
        }
        if (!touched) return
        members[target] = current.copy(extraBits = extra, cause = event.cause)
        refresh(target, node.id)
    }

    private fun onSettingSet(node: RoomFoldNode, event: RoomEventPayload.SettingSet) {
        if (!authorized(node, event)) return
        val id = node.id
        when (event.key) {
            SettingKeys.DEFAULT_BITS -> {
                val wanted = parseDefaultBits(event.value)
                var bits = defaultBits
                var touched = false
                for (bit in AccessBit.GRANTABLE) {
                    val grant = applyValue(AccessKey.DefaultBit(bit), id, bit in wanted) ?: continue
                    bits = if (grant) bits + bit else bits - bit
                    touched = true
                }
                if (!touched) return
                defaultBits = bits
            }

            SettingKeys.JOIN_POLICY -> {
                val open = applyValue(AccessKey.JoinPolicyOpen, id, parseJoinPolicy(event.value) == JoinPolicy.OPEN)
                    ?: return
                joinPolicy = if (open) JoinPolicy.OPEN else JoinPolicy.CLOSED
            }

            SettingKeys.ARCHIVED -> {
                // The space archive is the owner's alone (§C.6).
                if (isControlRoom && node.authorAccountId != owner) return
                val notArchived = applyValue(AccessKey.NotArchived, id, !parseArchived(event.value)) ?: return
                archived = !notArchived
            }
            // An unregistered key: stored, no effect.
            else -> return
        }
        settingsCause = event.cause
        refreshAll(id)
    }

    // ------------------------------------------------------------------
    // Control-room vocabulary (stored and ignored in any other room)
    // ------------------------------------------------------------------

    private fun onSpaceMetadataSet(node: RoomFoldNode, event: RoomEventPayload.SpaceMetadataSet) {
        val builder = space ?: return
        if (!authorized(node, event) || hasShapeProblems(event.entries, event.media)) return
        applyMetadataDiff(builder.metadata, builder.media, event.entries, event.media)
    }

    private fun onSpaceRoomLink(node: RoomFoldNode, event: RoomEventPayload.SpaceRoomLink) {
        val builder = space ?: return
        if (!authorized(node, event) || event.roomType !in LINKABLE_TYPES) return
        // A link is permanent: a second link of the same room is a duplicate.
        builder.links.getOrPut(event.roomId) { event.roomType }
    }

    private fun onSpaceRoomAccessSet(node: RoomFoldNode, event: RoomEventPayload.SpaceRoomAccessSet) {
        val builder = space ?: return
        if (!authorized(node, event) || !roleExists(builder, event.roleId)) return
        val entry = event.roomId to event.roleId
        val wanted = event.bits.known
        var bits = builder.access[entry].orEmpty()
        for (bit in AccessBit.entries) {
            val grant = applyValue(AccessKey.SpaceAccess(event.roomId, event.roleId, bit), node.id, bit in wanted)
                ?: continue
            bits = if (grant) bits + bit else bits - bit
        }
        if (bits.isEmpty()) builder.access.remove(entry) else builder.access[entry] = bits
    }

    private fun onSpaceRoomSettingSet(node: RoomFoldNode, event: RoomEventPayload.SpaceRoomSettingSet) {
        val builder = space ?: return
        if (!authorized(node, event) || event.key != SettingKeys.ARCHIVED) return
        val notArchived = applyValue(AccessKey.SpaceRoomNotArchived(event.roomId), node.id, !parseArchived(event.value))
            ?: return
        if (notArchived) builder.roomArchived.remove(event.roomId) else builder.roomArchived.add(event.roomId)
    }

    private fun onSpaceRoomMetadataSet(node: RoomFoldNode, event: RoomEventPayload.SpaceRoomMetadataSet) {
        val builder = space ?: return
        if (!authorized(node, event) || hasShapeProblems(event.entries, event.media)) return
        applyMetadataDiff(
            builder.roomMetadata.getOrPut(event.roomId) { LinkedHashMap() },
            builder.roomMedia.getOrPut(event.roomId) { LinkedHashMap() },
            event.entries,
            event.media,
        )
    }

    // ------------------------------------------------------------------
    // Roles (control room only)
    // ------------------------------------------------------------------

    /** The default role, or a custom role created and not deleted. */
    private fun roleExists(builder: SpaceBuilder, roleId: RoleId): Boolean =
        roleId == defaultRoleId || roleId in builder.roles

    private fun onRoleCreated(node: RoomFoldNode, event: RoomEventPayload.RoleCreated) {
        val builder = space ?: return
        val roleId = event.roleId
        if (!authorized(node, event) || entriesHaveShapeProblems(event.entries)) return
        if (roleId == defaultRoleId || roleId in builder.roles || roleId in builder.deletedRoles) return
        builder.roles += roleId
        applyEntryDiff(builder.roleMetadata.getOrPut(roleId) { LinkedHashMap() }, event.entries)
    }

    private fun onRoleMetadataSet(node: RoomFoldNode, event: RoomEventPayload.RoleMetadataSet) {
        val builder = space ?: return
        if (!authorized(node, event) || entriesHaveShapeProblems(event.entries) || !roleExists(
                builder,
                event.roleId
            )
        ) return
        applyEntryDiff(builder.roleMetadata.getOrPut(event.roleId) { LinkedHashMap() }, event.entries)
    }

    private fun onRoleAssign(node: RoomFoldNode, event: RoomEventPayload.RoleAssign) {
        val builder = space ?: return
        if (!authorized(node, event) || event.roleId !in builder.roles) return
        if (members[event.account]?.status != RoomMemberStatus.ACTIVE) return
        if (voidedWidening(AccessKey.RoleAssignment(event.account, event.roleId), node.id)) return
        builder.assignments.getOrPut(event.account) { LinkedHashSet() } += event.roleId
    }

    /** Narrows unconditionally, even when nothing is assigned yet, so a concurrent assign is void whatever the order. */
    private fun onRoleUnassign(node: RoomFoldNode, event: RoomEventPayload.RoleUnassign) {
        val builder = space ?: return
        if (!authorized(node, event) || event.roleId !in builder.roles) return
        recordNarrowing(AccessKey.RoleAssignment(event.account, event.roleId), node.id)
        builder.assignments[event.account]?.remove(event.roleId)
    }

    private fun onRoleDeleted(node: RoomFoldNode, event: RoomEventPayload.RoleDeleted) {
        val builder = space ?: return
        val roleId = event.roleId
        if (!authorized(node, event) || roleId !in builder.roles) return
        builder.roles -= roleId
        builder.deletedRoles += roleId
        builder.roleMetadata.remove(roleId)
        builder.assignments.values.forEach { it -= roleId }
        builder.access.keys.removeAll { (_, accessRole) -> accessRole == roleId }
    }

    /**
     * An account leaving `ACTIVE` in the control room (removal, ban, handover) loses its custom roles. The
     * departure narrows every live role's assignment key, so an assign concurrent with it cannot land on the
     * account once it rejoins: a rejoined member starts with none.
     */
    private fun dropAssignments(account: AccountId, id: MessageId) {
        val builder = space ?: return
        builder.assignments.remove(account)
        for (roleId in builder.roles) recordNarrowing(AccessKey.RoleAssignment(account, roleId), id)
    }

    // ------------------------------------------------------------------
    // DM relations (docs/modules/friends/friends.md §4.2, §4.6)
    // ------------------------------------------------------------------

    /**
     * One `RelationSet` of a DM, read against the pair's state at its position. A none is an unblock when its author's
     * block was on in its own ancestry, so two devices unblocking at once both unblock. A block and an unblock always
     * apply to their author's own block; every other value is ignored while its author is blocked (`REMOVED`). A none
     * or a decline narrows the relation even where it changes nothing, so a request or accept concurrent with it is
     * void whichever sorts first.
     */
    private fun onRelationSet(node: RoomFoldNode, event: RoomEventPayload.RelationSet) {
        if (!isDirect) return
        val pair = pair ?: return
        val author = node.authorAccountId
        if (author !in pair) return
        val other = pair.other(author)
        val blocked = members[author]?.status != RoomMemberStatus.ACTIVE
        when (event.value) {
            RelationValue.BLOCKED -> block(node, other)
            RelationValue.NONE -> when {
                !seenGrant(AccessKey.Block(author), node.id) -> unblock(node, other)
                !blocked -> dropRelation(node)
            }

            RelationValue.FRIEND -> if (!blocked && author !in blocks) befriend(node, other)
            RelationValue.DECLINED -> if (!blocked) decline(node, other)
            // The engine judges a value this version does not know UNSUPPORTED, so it never reaches the fold.
            RelationValue.UNSUPPORTED -> Unit
        }
    }

    /**
     * The author's block: the friendship ends and [other] leaves `ACTIVE`, the block its removal node. A block while
     * one is on changes nothing, but still narrows both keys, so an unblock or a request concurrent with it is void in
     * either order.
     */
    private fun block(node: RoomFoldNode, other: AccountId) {
        val author = node.authorAccountId
        val id = node.id
        recordNarrowing(AccessKey.Block(author), id)
        recordNarrowing(AccessKey.Relation, id)
        recordWrite(AccessKey.Block(author), id, grant = false)
        if (author in blocks) return
        blocks[author] = id
        relation = PairRelation.NONE.copy(cause = id)
        if (members[other]?.status == RoomMemberStatus.ACTIVE) {
            put(other, RoomMemberRole.MEMBER, RoomMemberStatus.REMOVED, removalNodeId = id)
            refresh(other, id)
        }
    }

    /** Lifts the author's block, unless a block by the author is concurrent with it; [other] is admitted again. */
    private fun unblock(node: RoomFoldNode, other: AccountId) {
        val author = node.authorAccountId
        val id = node.id
        if (voidedWidening(AccessKey.Block(author), id)) return
        recordWrite(AccessKey.Block(author), id, grant = true)
        if (blocks.remove(author) == null) return
        // The author's own row stays REMOVED while [other] blocks it too.
        if (members[other]?.status == RoomMemberStatus.REMOVED) {
            put(other, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE, admission = MemberAdmission(id, setOf(author)))
            refresh(other, id)
        }
    }

    /** None by a non-blocking author: withdraws its request or removes the friendship. */
    private fun dropRelation(node: RoomFoldNode) {
        val author = node.authorAccountId
        recordNarrowing(AccessKey.Relation, node.id)
        val applies = when (relation.state) {
            RelationState.FRIENDS -> true
            RelationState.REQUESTED -> relation.requester == author
            RelationState.NONE -> false
        }
        if (!applies) return
        relation = PairRelation.NONE.copy(cause = node.id)
    }

    /** A request, or the acceptance of [other]'s; void when a narrowing of the relation is concurrent with it. */
    private fun befriend(node: RoomFoldNode, other: AccountId) {
        val author = node.authorAccountId
        if (voidedWidening(AccessKey.Relation, node.id)) return
        val request = PairRelation(RelationState.REQUESTED, author, node.createdAt, node.id)
        relation = when (relation.state) {
            RelationState.NONE -> request
            RelationState.REQUESTED -> if (relation.requester == other) {
                PairRelation(RelationState.FRIENDS, null, null, node.id)
            } else {
                return
            }

            RelationState.FRIENDS -> return
        }
    }

    /**
     * Declines [other]'s pending request, or ends the friendship: either way the pair is back at none. Nothing of the
     * decline is kept here; the friend service reads its time from the event itself.
     */
    private fun decline(node: RoomFoldNode, other: AccountId) {
        recordNarrowing(AccessKey.Relation, node.id)
        val applies = when (relation.state) {
            RelationState.REQUESTED -> relation.requester == other
            RelationState.FRIENDS -> true
            RelationState.NONE -> false
        }
        if (!applies) return
        relation = PairRelation.NONE.copy(cause = node.id)
    }

    // ------------------------------------------------------------------
    // Pins
    // ------------------------------------------------------------------

    /** A pin holds iff its author holds `PIN` at its position and is not sealed (R12). */
    private fun judgePin(node: RoomFoldNode) {
        val author = node.authorAccountId
        val bits = members[author]?.accessBits.orEmpty()
        if (AccessBit.PIN in bits && !sealed(author, node.id, null)) validPins += node.id
    }

    // ------------------------------------------------------------------
    // Members, effective bits and boundaries
    // ------------------------------------------------------------------

    /**
     * Writes [account]'s row, keeping its effective bits until [refresh] recomputes them (so the
     * transition is seen). Leaving `ACTIVE` clears the extra bits, recorded as writes so a later
     * `SetAccess` diffs against them.
     */
    private fun put(
        account: AccountId,
        role: RoomMemberRole,
        status: RoomMemberStatus,
        removalNodeId: MessageId? = null,
        cause: MessageId? = null,
        admission: MemberAdmission? = null,
    ) {
        val previous = members[account]
        if (status != RoomMemberStatus.INVITED) inviters.remove(account)
        if (previous?.status == RoomMemberStatus.ACTIVE && status != RoomMemberStatus.ACTIVE && removalNodeId != null) {
            dropAssignments(account, removalNodeId)
        }
        val keepsExtra = status == RoomMemberStatus.ACTIVE && previous?.status == RoomMemberStatus.ACTIVE
        val extra = if (keepsExtra) previous.extraBits else emptySet()
        // Only a removal or ban of an ACTIVE member drops extra bits, and both carry their node as the boundary.
        if (previous != null && extra.isEmpty() && removalNodeId != null) {
            for (bit in previous.extraBits) recordWrite(AccessKey.ExtraBit(account, bit), removalNodeId, false)
        }
        members[account] = FoldRoomMember(
            accountId = account,
            role = role,
            status = status,
            removalNodeId = removalNodeId,
            extraBits = extra,
            accessBits = previous?.accessBits.orEmpty(),
            cause = cause,
            admission = admission,
        )
    }

    private fun refreshAll(id: MessageId) = refresh(members.keys.toList(), id)

    private fun refresh(account: AccountId, id: MessageId) = refresh(listOf(account), id)

    /**
     * Recomputes the effective bits of [accounts] after the event [id]: a bit lost records [id] as
     * that bit's boundary, a bit regained clears it. `READ`'s boundary is the row's removal node.
     */
    private fun refresh(accounts: Collection<AccountId>, id: MessageId) {
        for (account in accounts) {
            val member = members[account] ?: continue
            val bits = effectiveBits(member)
            if (bits == member.accessBits) continue
            for (bit in AccessBit.GRANTABLE) {
                val had = bit in member.accessBits
                val has = bit in bits
                if (had && !has) boundaries[account to bit] = id
                if (!had && has) boundaries.remove(account to bit)
            }
            members[account] = member.copy(accessBits = bits)
        }
    }

    private fun effectiveBits(member: FoldRoomMember): Set<AccessBit> {
        if (member.status != RoomMemberStatus.ACTIVE) return emptySet()
        // A control room carries no content (§C.3): everyone, admins and the owner included, only reads it; its
        // structure is governed by effectiveAdmin and the owner, not by bits. Its archive masks nothing (§C.6).
        if (isControlRoom) return setOf(AccessBit.READ)
        val granted = if (member.role == RoomMemberRole.MEMBER) defaultBits + member.extraBits else AccessBit.GRANTABLE
        // An archived ordinary room is read-only for everyone.
        val masked = if (archived) emptySet() else granted
        return setOf(AccessBit.READ) + masked
    }

    // ------------------------------------------------------------------
    // Authority: seals (demotions) and the concurrency rule
    // ------------------------------------------------------------------

    // Plain target match (accounts only). A self-leave revokes its author, so it seals the
    // leaver's backdated admin-gated acts like any removal.
    private fun revokesPrincipal(event: RoomEventPayload?, target: AccountId): Boolean = when (event) {
        is RoomEventPayload.MemberRemove -> event.targetAccountId == target
        is RoomEventPayload.MemberBan -> event.targetAccountId == target
        is RoomEventPayload.RemoveAdmin -> event.targetAccountId == target
        else -> false
    }

    private fun mutuallyRevoked(seal: MessageId, id: MessageId, event: RoomEventPayload?, author: AccountId): Boolean {
        if (!concurrent(seal, id)) return false
        val sealNode = nodes[seal] ?: return false
        val sealEvent = sealNode.event ?: return false
        return revokesPrincipal(event, sealNode.authorAccountId) && revokesPrincipal(sealEvent, author)
    }

    private fun effectiveAdmin(account: AccountId, id: MessageId, event: RoomEventPayload?): Boolean {
        val member = members[account] ?: return false
        if (member.status != RoomMemberStatus.ACTIVE) return false
        if (member.role == RoomMemberRole.ADMIN || member.role == RoomMemberRole.OWNER) return true
        // Demoted only by a concurrent mutual revoker → still admin here; settled demotions count.
        return walkSeals[account].orEmpty().any { mutuallyRevoked(it, id, event, account) } ||
                carried.seals[account].orEmpty().any { mutuallyRevoked(it, id, event, account) }
    }

    // Seal: voids admin-gated events before any seal that sit outside its ancestry. Post-seal
    // events are positional (re-grants reopen). Only carried seals can sort after this node.
    private fun sealed(account: AccountId, id: MessageId, event: RoomEventPayload?): Boolean =
        carried.seals[account].orEmpty().any { seal ->
            positionOf.getValue(id) < positionOf.getValue(seal) &&
                    id !in ancestors.getValue(seal) && !mutuallyRevoked(seal, id, event, account)
        }

    private fun authorized(node: RoomFoldNode, event: RoomEventPayload): Boolean =
        effectiveAdmin(node.authorAccountId, node.id, event) && !sealed(node.authorAccountId, node.id, event)

    /** Mint an interval-scoped seal on [target]. Every revocation mints its own. */
    private fun mintSeal(target: AccountId, id: MessageId) {
        walkSeals.getOrPut(target) { LinkedHashSet() }.add(id)
    }

    /**
     * Seals [target], who is out already: without it, an account could vouch for its own backdated acts by
     * leaving on top of them, dated before the removal others signed.
     */
    private fun mintSealOnFormerMember(target: AccountId, id: MessageId) {
        if (target !in formerOwners) mintSeal(target, id)
    }

    private fun concurrent(a: MessageId, b: MessageId): Boolean =
        a != b && a !in ancestors.getValue(b) && b !in ancestors.getValue(a)

    private fun recordNarrowing(key: AccessKey, id: MessageId) {
        walkNarrowings.getOrPut(key) { LinkedHashSet() }.add(id)
    }

    /** True when an applied narrowing on [key] — this walk's or a carried one — is concurrent with [id]. */
    private fun voidedWidening(key: AccessKey, id: MessageId): Boolean =
        walkNarrowings[key].orEmpty().any { concurrent(it, id) } ||
                carried.narrowings[key].orEmpty().any { concurrent(it, id) }

    private fun recordWrite(key: AccessKey, id: MessageId, grant: Boolean) {
        writes.getOrPut(key) { ArrayList() }.add(id to grant)
    }

    /** The grant on [key] the author of [id] saw: the last write in its ancestry. */
    private fun seenGrant(key: AccessKey, id: MessageId): Boolean {
        val history = writes[key] ?: return key.initialGrant
        val seen = ancestors.getValue(id)
        for (index in history.indices.reversed()) {
            val (writer, grant) = history[index]
            if (writer in seen) return grant
        }
        return key.initialGrant
    }

    /**
     * Applies one value [wanted] on [key] by the event [id]: null when the event leaves the key
     * alone (its author saw this value already) or the widening is void; otherwise the grant now
     * in force. A narrowing is recorded for the concurrency rule.
     */
    private fun applyValue(key: AccessKey, id: MessageId, wanted: Boolean): Boolean? {
        if (wanted == seenGrant(key, id)) return null
        if (wanted) {
            if (voidedWidening(key, id)) return null
        } else {
            recordNarrowing(key, id)
        }
        recordWrite(key, id, wanted)
        return wanted
    }

    private fun hasShapeProblems(entries: List<MetadataEntry>, media: List<MediaEntry>): Boolean =
        entriesHaveShapeProblems(entries) || media.hasMediaShapeProblems(allowNullRefs = true)

    private fun entriesHaveShapeProblems(entries: List<MetadataEntry>): Boolean =
        entries.hasEntryShapeProblems(allowNullValues = true)

    private fun applyEntryDiff(metadata: MutableMap<String, String>, entries: List<MetadataEntry>) {
        for (entry in entries) {
            val value = entry.value
            if (value == null) metadata.remove(entry.key) else metadata[entry.key] = value
        }
    }

    private fun applyMetadataDiff(
        metadata: MutableMap<String, String>,
        mediaRefs: MutableMap<String, MediaRef>,
        entries: List<MetadataEntry>,
        media: List<MediaEntry>,
    ) {
        applyEntryDiff(metadata, entries)
        for (entry in media) {
            val ref = entry.ref
            if (ref == null) mediaRefs.remove(entry.key) else mediaRefs[entry.key] = ref
        }
    }
}

/** A control room's keyed state while the walk builds it. */
private class SpaceBuilder {
    val metadata = LinkedHashMap<String, String>()
    val media = LinkedHashMap<String, MediaRef>()
    val links = LinkedHashMap<RoomId, RoomType>()
    val access = LinkedHashMap<Pair<RoomId, RoleId>, Set<AccessBit>>()
    val roomArchived = LinkedHashSet<RoomId>()
    val roomMetadata = LinkedHashMap<RoomId, MutableMap<String, String>>()
    val roomMedia = LinkedHashMap<RoomId, MutableMap<String, MediaRef>>()
    val formerOwners = LinkedHashSet<AccountId>()
    val roles = LinkedHashSet<RoleId>()

    /** Deleted roles are final: their ids are never created or referenced again. Not part of the output. */
    val deletedRoles = HashSet<RoleId>()
    val assignments = LinkedHashMap<AccountId, MutableSet<RoleId>>()
    val roleMetadata = LinkedHashMap<RoleId, MutableMap<String, String>>()

    fun build(): SpaceState = SpaceState(
        metadata = metadata,
        media = media,
        links = links,
        access = access,
        roomArchived = roomArchived,
        roomMetadata = roomMetadata.filterValues { it.isNotEmpty() },
        roomMedia = roomMedia.filterValues { it.isNotEmpty() },
        formerOwners = formerOwners,
        roles = roles.toList(),
        assignments = assignments.filterValues { it.isNotEmpty() },
        roleMetadata = roleMetadata.filterValues { it.isNotEmpty() },
    )
}

/** `defaultBits`: the hex bit string; a missing or unparseable value grants nothing (R19). `READ` is membership, never a default bit. */
private fun parseDefaultBits(value: String?): Set<AccessBit> =
    value?.let(AccessBits::fromHex)?.known.orEmpty() intersect AccessBit.GRANTABLE

/** `joinPolicy`: only `"open"` opens; anything else is closed (R19). */
private fun parseJoinPolicy(value: String?): JoinPolicy =
    if (value == SettingKeys.JOIN_POLICY_OPEN) JoinPolicy.OPEN else JoinPolicy.CLOSED

/** `archived`: absent is not archived; any value, known or not, archives (R19). */
private fun parseArchived(value: String?): Boolean = value != null
