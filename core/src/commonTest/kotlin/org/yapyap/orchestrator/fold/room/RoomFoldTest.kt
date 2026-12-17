package org.yapyap.orchestrator.fold.room

import org.yapyap.orchestrator.store.RoomSettings
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccessBits
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.JoinPolicy
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoleId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.envelopes.MediaEntry
import org.yapyap.protocol.envelopes.MediaRef
import org.yapyap.protocol.envelopes.MetadataEntry
import org.yapyap.protocol.envelopes.RoomEventPayload
import org.yapyap.protocol.envelopes.SettingEntry
import org.yapyap.protocol.envelopes.SettingKeys
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * Deterministic core tests (§9): hand-built worlds with true transitive closures pin the
 * exact seal semantics the dynamics fuzzer only stresses — the handover matrix, the
 * sealed-add collateral, mutual destruction, re-add, and positional reopening.
 */
private val TOwner = AccountId("t-owner")
private val TSpace = SpaceId(RoomId(Uuid.parse("00000000-0000-4000-8000-0000000000aa")))
private val TAdmin = AccountId("t-admin")
private val TAdminB = AccountId("t-admin-b")
private val TMember = AccountId("t-member")
private val TOutsider = AccountId("t-outsider")

private val ALL_BITS = setOf(AccessBit.READ, AccessBit.WRITE, AccessBit.REACT, AccessBit.PIN)
private val MEMBER_BITS = setOf(AccessBit.READ, AccessBit.WRITE, AccessBit.REACT)

/** A fold row with the effective bits a standalone, unarchived room gives that role and status. */
private fun row(
    account: AccountId,
    role: RoomMemberRole,
    status: RoomMemberStatus,
    removalNodeId: MessageId? = null,
    extraBits: Set<AccessBit> = emptySet(),
    accessBits: Set<AccessBit>? = null,
    cause: MessageId? = null,
): FoldRoomMember {
    val bits = accessBits ?: when {
        status != RoomMemberStatus.ACTIVE -> emptySet()
        role == RoomMemberRole.MEMBER -> MEMBER_BITS + extraBits
        else -> ALL_BITS
    }
    return FoldRoomMember(account, role, status, removalNodeId, extraBits, bits, cause)
}

private fun created(members: List<AccountId> = emptyList()) = RoomEventPayload.RoomCreated(
    initialMemberIds = members,
    roomName = "t-room",
    roomType = RoomType.TEXT_CHANNEL,
    spaceId = null,
)

/** Hand-built world: emission order is the canonical order; closures are transitive. */
private class WorldBuilder {
    val order = ArrayList<MessageId>()
    val nodes = HashMap<MessageId, RoomFoldNode>()
    private val prev = HashMap<MessageId, List<MessageId>>()

    fun emit(
        author: AccountId,
        event: RoomEventPayload?,
        prevIds: List<MessageId> = order.toList(),
        pin: Boolean = false,
    ): MessageId {
        val id = MessageId(Uuid.random())
        order.add(id)
        nodes[id] = RoomFoldNode(
            id = id,
            authorAccountId = author,
            createdAt = Instant.fromEpochMilliseconds(0),
            event = event,
            pin = pin
        )
        prev[id] = prevIds
        return id
    }

    /** Test-only accessor for ancestry-shape sanity checks. */
    fun prevOf(id: MessageId): List<MessageId> = prev.getValue(id)

    private fun closures(): Map<MessageId, Set<MessageId>> {
        val memo = HashMap<MessageId, Set<MessageId>>()
        fun anc(id: MessageId): Set<MessageId> = memo.getOrPut(id) {
            val seen = HashSet<MessageId>()
            val stack = ArrayDeque(prev.getValue(id))
            while (stack.isNotEmpty()) {
                val parent = stack.removeLast()
                if (seen.add(parent)) stack.addAll(prev[parent].orEmpty())
            }
            seen
        }
        return order.associateWith { anc(it) }
    }

    fun fold(
        genesis: RoomGenesisInfo,
        defaultRoleId: RoleId? = null,
        onWalk: (walkIndex: Int, result: RoomReplayResult) -> Unit = { _, _ -> },
    ): RoomReplayResult = roomFoldToFixpoint(
        order = order,
        nodes = nodes,
        ancestors = closures(),
        genesis = genesis,
        defaultRoleId = defaultRoleId,
        onWalk = onWalk,
    )

    fun genesis(
        author: AccountId = TOwner,
        members: List<AccountId> = emptyList(),
        owner: AccountId? = null,
        roomType: RoomType = RoomType.TEXT_CHANNEL,
        settings: List<SettingEntry> = emptyList(),
        bans: List<AccountId> = emptyList(),
        spaceId: SpaceId? = null,
    ): RoomGenesisInfo {
        val payload = RoomEventPayload.RoomCreated(
            initialMemberIds = members,
            roomName = "t-room",
            roomType = roomType,
            spaceId = spaceId,
            owner = owner,
            settings = settings,
            bans = bans,
        )
        return RoomGenesisInfo(emit(author, payload, emptyList()))
    }

    fun last(): MessageId = order.last()
}

/** The members without the node ids that differ between two worlds by construction (random ids). */
private fun shapeOf(result: RoomReplayResult): Map<AccountId, FoldRoomMember> =
    result.output.members.mapValues { (_, m) -> m.copy(removalNodeId = null, admission = null) }

/** The member without its admission, which the admission tests pin on their own through [admissionOf]. */
private fun memberOf(result: RoomReplayResult, account: AccountId): FoldRoomMember? =
    result.output.members[account]?.copy(admission = null)

private fun admissionOf(result: RoomReplayResult, account: AccountId): MemberAdmission? =
    result.output.members[account]?.admission

class RoomFoldTest {

    @Test
    fun genesis_seeds_owner_and_members() {
        val w = WorldBuilder()
        val genesis = w.genesis(members = listOf(TAdmin, TMember))
        val result = w.fold(genesis)

        assertEquals(
            row(TOwner, RoomMemberRole.OWNER, RoomMemberStatus.ACTIVE),
            memberOf(result, TOwner),
        )
        assertEquals(
            row(TAdmin, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
            memberOf(result, TAdmin),
        )
        assertEquals(TOwner, result.output.ownerAccountId)
    }

    @Test
    fun non_genesis_room_created_is_ignored() {
        val w = WorldBuilder()
        val genesis = w.genesis()
        w.emit(TOwner, created(listOf(TOutsider)))
        val result = w.fold(genesis)

        assertNull(memberOf(result, TOutsider))
        assertEquals(TOwner, result.output.ownerAccountId)
    }

    @Test
    fun non_admin_member_add_is_ignored() {
        val w = WorldBuilder()
        val genesis = w.genesis(members = listOf(TMember))
        w.emit(TMember, RoomEventPayload.MemberAdd(TOutsider))
        val result = w.fold(genesis)

        // Stored VERIFIED, no shadow effect, no projection row (asserted at 8.4).
        assertNull(memberOf(result, TOutsider))
    }

    @Test
    fun admin_member_add_lands() {
        val w = WorldBuilder()
        val genesis = w.genesis(members = listOf(TAdmin))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        w.emit(TAdmin, RoomEventPayload.MemberAdd(TOutsider))
        val result = w.fold(genesis)

        assertEquals(
            row(TOutsider, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
            memberOf(result, TOutsider),
        )
    }

    @Test
    fun sealed_backdated_add_is_accepted_collateral() {
        // §4 collateral: an innocent account added by a backdating demoted admin — the add
        // is sealed out, the account never becomes a member. The removal's ancestry
        // deliberately excludes the add (outside-ancestry + at-or-before = sealed).
        val w = WorldBuilder()
        val g = w.genesis(members = listOf(TAdmin, TAdminB))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TAdminB))
        val add = w.emit(TAdmin, RoomEventPayload.MemberAdd(TOutsider), prevIds = listOf(g.nodeId))
        val removal = w.emit(TAdminB, RoomEventPayload.MemberRemove(TAdmin, null), prevIds = listOf(g.nodeId))
        assertEquals(listOf(g.nodeId), w.prevOf(add))
        assertEquals(listOf(g.nodeId), w.prevOf(removal))

        val result = w.fold(g)

        assertNull(memberOf(result, TOutsider), "sealed add must grant no membership")
        assertEquals(
            row(TAdmin, RoomMemberRole.MEMBER, RoomMemberStatus.REMOVED, removal),
            memberOf(result, TAdmin),
        )
    }

    @Test
    fun vouched_backdated_add_survives() {
        // Same shape, but the add sits inside the removal's ancestry (vouched) — it lands
        // permanently even though it sorts before the removal.
        val w = WorldBuilder()
        val g = w.genesis(members = listOf(TAdmin, TAdminB))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TAdminB))
        w.emit(TAdmin, RoomEventPayload.MemberAdd(TOutsider), prevIds = listOf(g.nodeId))
        val result = w.fold(g)
        // The removal references the full frontier, vouching the add.
        val removal = w.emit(TAdminB, RoomEventPayload.MemberRemove(TAdmin, null))

        val vouched = w.fold(g)
        assertEquals(
            row(TOutsider, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
            memberOf(vouched, TOutsider),
        )
        assertEquals(
            row(TAdmin, RoomMemberRole.MEMBER, RoomMemberStatus.REMOVED, removal),
            memberOf(vouched, TAdmin),
        )
        // The removal affects only its target: every other row is identical.
        assertEquals(result.output.members - TAdmin, vouched.output.members - TAdmin)
    }

    @Test
    fun backdated_counter_removal_mutually_destructs_and_repairs_via_owner() {
        // Honest admin R removes ex-admin F; F's backdated counter-demotion is concurrent
        // with the removal → mutual destruction: neither seals the other, both land.
        // F stays removed, R loses admin too (repairable via the owner); the owner is intact.
        val w = WorldBuilder()
        val g = w.genesis(members = listOf(TAdmin, TMember))
        val grant = w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        // Forged counter-demotion, positionally before the honest removal and concurrent
        // with it (neither in the other's ancestry).
        w.emit(TMember, RoomEventPayload.RemoveAdmin(TAdmin), prevIds = listOf(g.nodeId))
        val removal = w.emit(
            TAdmin,
            RoomEventPayload.MemberRemove(TMember, null),
            prevIds = listOf(g.nodeId, grant),
        )
        var walks = 0
        val result = w.fold(g, onWalk = { _, _ -> walks++ })

        assertEquals(
            row(TMember, RoomMemberRole.MEMBER, RoomMemberStatus.REMOVED, removal),
            memberOf(result, TMember),
            "forger stays removed",
        )
        assertEquals(
            row(TAdmin, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
            memberOf(result, TAdmin),
            "honest admin loses admin too (repairable via the owner)",
        )
        assertEquals(
            row(TOwner, RoomMemberRole.OWNER, RoomMemberStatus.ACTIVE),
            memberOf(result, TOwner),
        )
        assertEquals(3, walks, "backdated seal caught on the restart loop")
    }

    @Test
    fun forgery_targeting_owner_is_ignored_without_collateral() {
        // An ex-admin's backdated demotion of the owner passes the author gate at position
        // (still admin there) but hits the irrevocable-owner rule — ignored, no collateral:
        // the honest admin keeps admin.
        val w = WorldBuilder()
        val g = w.genesis(members = listOf(TAdmin, TMember))
        val grantA = w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TMember))
        w.emit(TMember, RoomEventPayload.RemoveAdmin(TOwner), prevIds = listOf(g.nodeId, grantA))
        val removal = w.emit(
            TAdmin,
            RoomEventPayload.MemberRemove(TMember, null),
            prevIds = listOf(g.nodeId, grantA),
        )
        val result = w.fold(g)

        assertEquals(
            row(TOwner, RoomMemberRole.OWNER, RoomMemberStatus.ACTIVE),
            memberOf(result, TOwner),
        )
        assertEquals(
            row(TAdmin, RoomMemberRole.ADMIN, RoomMemberStatus.ACTIVE),
            memberOf(result, TAdmin),
            "owner-targeted forgery causes no collateral",
        )
        assertEquals(
            row(TMember, RoomMemberRole.MEMBER, RoomMemberStatus.REMOVED, removal),
            memberOf(result, TMember),
        )
    }

    @Test
    fun valid_handover_transfers_owner_atomically() {
        val w = WorldBuilder()
        val g = w.genesis(members = listOf(TAdmin, TMember))
        val handover = w.emit(TOwner, RoomEventPayload.MemberRemove(TOwner, TAdmin))
        val result = w.fold(g)

        assertEquals(TAdmin, result.output.ownerAccountId)
        assertEquals(
            row(TAdmin, RoomMemberRole.OWNER, RoomMemberStatus.ACTIVE),
            memberOf(result, TAdmin),
        )
        assertEquals(
            row(TOwner, RoomMemberRole.MEMBER, RoomMemberStatus.REMOVED, handover),
            memberOf(result, TOwner),
            "leaver removed; never OWNER on a removed row",
        )
    }

    @Test
    fun handover_seals_leaver_backdated_acts() {
        // The owner's backdated grant, concurrent with the handover, is sealed out.
        val w = WorldBuilder()
        val g = w.genesis(members = listOf(TAdmin, TMember))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TMember), prevIds = listOf(g.nodeId))
        w.emit(TOwner, RoomEventPayload.MemberRemove(TOwner, TAdmin), prevIds = listOf(g.nodeId))
        val result = w.fold(g)

        assertEquals(
            row(TMember, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
            memberOf(result, TMember),
            "backdated grant sealed by the handover self-leave",
        )
        assertEquals(TAdmin, result.output.ownerAccountId)
    }

    @Test
    fun handover_without_successor_is_ignored() {
        val w = WorldBuilder()
        val g = w.genesis(members = listOf(TAdmin))
        w.emit(TOwner, RoomEventPayload.MemberRemove(TOwner, null))
        val result = w.fold(g)

        assertEquals(
            row(TOwner, RoomMemberRole.OWNER, RoomMemberStatus.ACTIVE),
            memberOf(result, TOwner),
            "owner stays without a valid successor",
        )
    }

    @Test
    fun handover_to_non_member_makes_successor_active_owner() {
        val w = WorldBuilder()
        val g = w.genesis(members = listOf(TAdmin))
        val handover = w.emit(TOwner, RoomEventPayload.MemberRemove(TOwner, TOutsider))
        val result = w.fold(g)

        assertEquals(TOutsider, result.output.ownerAccountId)
        val successor = memberOf(result, TOutsider)
        assertEquals(RoomMemberRole.OWNER, successor?.role)
        assertEquals(RoomMemberStatus.ACTIVE, successor?.status)
        assertEquals(
            MemberAdmission(handover, setOf(TOwner)),
            admissionOf(result, TOutsider),
            "admitted at the handover node, authorised by the old owner",
        )
        assertEquals(RoomMemberStatus.REMOVED, memberOf(result, TOwner)?.status)
    }

    @Test
    fun handover_to_removed_member_makes_successor_active_owner() {
        val w = WorldBuilder()
        val g = w.genesis(members = listOf(TAdmin))
        w.emit(TOwner, RoomEventPayload.MemberRemove(TAdmin, null))
        w.emit(TOwner, RoomEventPayload.MemberRemove(TOwner, TAdmin))
        val result = w.fold(g)

        assertEquals(TAdmin, result.output.ownerAccountId)
        assertEquals(RoomMemberStatus.ACTIVE, memberOf(result, TAdmin)?.status)
    }

    @Test
    fun handover_to_banned_successor_is_ignored() {
        val w = WorldBuilder()
        val g = w.genesis(members = listOf(TAdmin), bans = listOf(TOutsider))
        w.emit(TOwner, RoomEventPayload.MemberRemove(TOwner, TOutsider))
        val result = w.fold(g)

        assertEquals(TOwner, result.output.ownerAccountId)
        assertEquals(RoomMemberStatus.BANNED, memberOf(result, TOutsider)?.status)
    }

    @Test
    fun handover_concurrentBanOfSuccessor_banSortingFirst_leavesOldOwner() {
        val w = WorldBuilder()
        val g = w.genesis(members = listOf(TAdmin))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin), prevIds = listOf(g.nodeId))
        val base = w.order.toList()
        w.emit(TAdmin, RoomEventPayload.MemberBan(TOutsider), prevIds = base)
        w.emit(TOwner, RoomEventPayload.MemberRemove(TOwner, TOutsider), prevIds = base)
        val result = w.fold(g)

        assertEquals(TOwner, result.output.ownerAccountId)
        assertEquals(RoomMemberStatus.BANNED, memberOf(result, TOutsider)?.status)
    }

    @Test
    fun handover_concurrentBanOfSuccessor_handoverSortingFirst_leavesOldOwner() {
        val w = WorldBuilder()
        val g = w.genesis(members = listOf(TAdmin))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin), prevIds = listOf(g.nodeId))
        val base = w.order.toList()
        w.emit(TOwner, RoomEventPayload.MemberRemove(TOwner, TOutsider), prevIds = base)
        w.emit(TAdmin, RoomEventPayload.MemberBan(TOutsider), prevIds = base)
        val result = w.fold(g)

        assertEquals(TOwner, result.output.ownerAccountId)
        assertEquals(RoomMemberStatus.BANNED, memberOf(result, TOutsider)?.status)
    }

    @Test
    fun handover_concurrentRemovalOfSuccessor_leavesOldOwner() {
        val w = WorldBuilder()
        val g = w.genesis(members = listOf(TAdmin, TMember))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin), prevIds = listOf(g.nodeId))
        val base = w.order.toList()
        w.emit(TOwner, RoomEventPayload.MemberRemove(TOwner, TMember), prevIds = base)
        w.emit(TAdmin, RoomEventPayload.MemberRemove(TMember, null), prevIds = base)
        val result = w.fold(g)

        assertEquals(TOwner, result.output.ownerAccountId)
        assertEquals(RoomMemberStatus.REMOVED, memberOf(result, TMember)?.status)
    }

    @Test
    fun handover_toSelf_isIgnored() {
        val w = WorldBuilder()
        val g = w.genesis(members = listOf(TAdmin))
        w.emit(TOwner, RoomEventPayload.MemberRemove(TOwner, TOwner))
        val result = w.fold(g)

        assertEquals(
            row(TOwner, RoomMemberRole.OWNER, RoomMemberStatus.ACTIVE),
            memberOf(result, TOwner),
        )
    }

    @Test
    fun non_owner_remove_carrying_successor_is_ignored_whole() {
        // The successor field is owner-only: smuggling it into any other MemberRemove
        // voids the whole event — the target stays ACTIVE.
        val w = WorldBuilder()
        val g = w.genesis(members = listOf(TAdmin, TMember))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        w.emit(TAdmin, RoomEventPayload.MemberRemove(TMember, TAdmin))
        val result = w.fold(g)

        assertEquals(
            row(TMember, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
            memberOf(result, TMember),
        )

        val w2 = WorldBuilder()
        val g2 = w2.genesis(members = listOf(TMember))
        w2.emit(TMember, RoomEventPayload.MemberRemove(TMember, TOutsider))
        val selfLeave = w2.fold(g2)
        assertEquals(
            row(TMember, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
            memberOf(selfLeave, TMember),
            "non-owner self-leave carrying a successor is ignored whole",
        )
    }

    @Test
    fun competing_handovers_first_in_canonical_order_wins() {
        val w = WorldBuilder()
        val g = w.genesis(members = listOf(TAdmin, TMember))
        w.emit(TOwner, RoomEventPayload.MemberRemove(TOwner, TAdmin))
        // Second handover sorts later; its author is no longer a member at position.
        w.emit(TOwner, RoomEventPayload.MemberRemove(TOwner, TMember))
        val result = w.fold(g)

        assertEquals(TAdmin, result.output.ownerAccountId)
        assertEquals(
            row(TAdmin, RoomMemberRole.OWNER, RoomMemberStatus.ACTIVE),
            memberOf(result, TAdmin),
        )
        assertEquals(
            row(TMember, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
            memberOf(result, TMember),
        )
    }

    @Test
    fun genesis_admitsTheOwnerAndTheInitialMembersAtTheGenesisNode() {
        val w = WorldBuilder()
        val genesis = w.genesis(members = listOf(TMember))
        val result = w.fold(genesis)

        val expected = MemberAdmission(genesis.nodeId, setOf(TOwner))
        assertEquals(expected, admissionOf(result, TOwner))
        assertEquals(expected, admissionOf(result, TMember))
    }

    @Test
    fun memberAdd_activeResult_isAdmittedByTheAddAuthor() {
        val w = WorldBuilder()
        val genesis = w.genesis(members = listOf(TAdmin))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        val add = w.emit(TAdmin, RoomEventPayload.MemberAdd(TOutsider))
        val result = w.fold(genesis)

        assertEquals(MemberAdmission(add, setOf(TAdmin)), admissionOf(result, TOutsider))
    }

    @Test
    fun memberJoin_invitedByTwoAdmins_isAuthorisedByBothInviters() {
        val w = WorldBuilder()
        val genesis = w.genesis(members = listOf(TAdmin))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        w.emit(TOwner, RoomEventPayload.MemberInvite(TOutsider))
        w.emit(TAdmin, RoomEventPayload.MemberInvite(TOutsider))
        val join = w.emit(TOutsider, RoomEventPayload.MemberJoin())
        val result = w.fold(genesis)

        assertEquals(MemberAdmission(join, setOf(TOwner, TAdmin)), admissionOf(result, TOutsider))
    }

    @Test
    fun memberJoin_invitedByANonAdmin_ignoresThatInviter() {
        val w = WorldBuilder()
        val genesis = w.genesis(members = listOf(TMember))
        w.emit(TOwner, RoomEventPayload.MemberInvite(TOutsider))
        w.emit(TMember, RoomEventPayload.MemberInvite(TOutsider))
        val join = w.emit(TOutsider, RoomEventPayload.MemberJoin())
        val result = w.fold(genesis)

        assertEquals(MemberAdmission(join, setOf(TOwner)), admissionOf(result, TOutsider))
    }

    @Test
    fun memberJoin_openPolicy_isAuthorisedByTheOwner() {
        val w = WorldBuilder()
        val genesis = w.genesis(
            settings = listOf(SettingEntry(SettingKeys.JOIN_POLICY, SettingKeys.JOIN_POLICY_OPEN)),
        )
        val join = w.emit(TOutsider, RoomEventPayload.MemberJoin())
        val result = w.fold(genesis)

        assertEquals(MemberAdmission(join, setOf(TOwner)), admissionOf(result, TOutsider))
    }

    @Test
    fun memberAdd_afterARemoval_replacesTheAdmission() {
        val w = WorldBuilder()
        val genesis = w.genesis(members = listOf(TMember))
        w.emit(TOwner, RoomEventPayload.MemberRemove(TMember, null))
        val add = w.emit(TOwner, RoomEventPayload.MemberAdd(TMember))
        val result = w.fold(genesis)

        assertEquals(MemberAdmission(add, setOf(TOwner)), admissionOf(result, TMember))
    }

    @Test
    fun memberRemove_activeMember_clearsTheAdmission() {
        val w = WorldBuilder()
        val genesis = w.genesis(members = listOf(TMember))
        w.emit(TOwner, RoomEventPayload.MemberRemove(TMember, null))
        val result = w.fold(genesis)

        assertNull(admissionOf(result, TMember))
    }

    @Test
    fun memberInvite_targetAlreadyActive_keepsTheAdmission() {
        val w = WorldBuilder()
        val genesis = w.genesis(members = listOf(TMember))
        w.emit(TOwner, RoomEventPayload.MemberInvite(TMember))
        val result = w.fold(genesis)

        assertEquals(MemberAdmission(genesis.nodeId, setOf(TOwner)), admissionOf(result, TMember))
    }

    @Test
    fun memberJoin_afterAnInviteWasWithdrawnAndRenewed_isAuthorisedByTheRenewingInviterOnly() {
        val w = WorldBuilder()
        val genesis = w.genesis(members = listOf(TAdmin))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        w.emit(TOwner, RoomEventPayload.MemberInvite(TOutsider))
        w.emit(TOwner, RoomEventPayload.MemberRemove(TOutsider, null))
        w.emit(TAdmin, RoomEventPayload.MemberInvite(TOutsider))
        val join = w.emit(TOutsider, RoomEventPayload.MemberJoin())
        val result = w.fold(genesis)

        assertEquals(MemberAdmission(join, setOf(TAdmin)), admissionOf(result, TOutsider))
    }

    @Test
    fun readded_member_starts_plain() {
        val w = WorldBuilder()
        val g = w.genesis(members = listOf(TAdmin, TMember))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TMember))
        w.emit(TAdmin, RoomEventPayload.MemberRemove(TMember, null))
        w.emit(TAdmin, RoomEventPayload.MemberAdd(TMember))
        val result = w.fold(g)

        assertEquals(
            row(TMember, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
            memberOf(result, TMember),
            "admin never resurrects on MemberAdd",
        )
    }

    @Test
    fun demote_regrant_reopens_post_grant_acts() {
        val w = WorldBuilder()
        val g = w.genesis(members = listOf(TAdmin, TMember))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        w.emit(TOwner, RoomEventPayload.RemoveAdmin(TAdmin))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        w.emit(TAdmin, RoomEventPayload.MemberAdd(TOutsider))
        val result = w.fold(g)

        assertEquals(
            row(TAdmin, RoomMemberRole.ADMIN, RoomMemberStatus.ACTIVE),
            memberOf(result, TAdmin),
        )
        assertEquals(
            row(TOutsider, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
            memberOf(result, TOutsider),
        )
    }

    @Test
    fun concurrent_grant_revoke_siblings_resolve_positionally() {
        // Concurrent siblings (neither in the other's ancestry): canonical position decides.
        val w = WorldBuilder()
        val g = w.genesis(members = listOf(TMember))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TMember), prevIds = listOf(g.nodeId))
        w.emit(TOwner, RoomEventPayload.RemoveAdmin(TMember), prevIds = listOf(g.nodeId))
        val revokeWins = w.fold(g)
        assertEquals(
            row(TMember, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
            memberOf(revokeWins, TMember),
        )

        val w2 = WorldBuilder()
        val g2 = w2.genesis(members = listOf(TMember))
        w2.emit(TOwner, RoomEventPayload.RemoveAdmin(TMember), prevIds = listOf(g2.nodeId))
        w2.emit(TOwner, RoomEventPayload.AddAdmin(TMember), prevIds = listOf(g2.nodeId))
        val grantWins = w2.fold(g2)
        assertEquals(
            row(TMember, RoomMemberRole.ADMIN, RoomMemberStatus.ACTIVE),
            memberOf(grantWins, TMember),
        )
    }

    @Test
    fun replay_pinByAdmin_isValid() {
        val w = WorldBuilder()
        val g = w.genesis(members = listOf(TAdmin))
        val ownerPin = w.emit(TOwner, null, pin = true)
        w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        val adminPin = w.emit(TAdmin, null, pin = true)
        val result = w.fold(g)

        assertEquals(setOf(ownerPin, adminPin), result.validPins)
    }

    @Test
    fun replay_pinByMember_isInvalid() {
        val w = WorldBuilder()
        val g = w.genesis(members = listOf(TMember))
        w.emit(TMember, null, pin = true)
        w.emit(TOutsider, null, pin = true)
        val result = w.fold(g)

        assertEquals(emptySet(), result.validPins)
    }

    @Test
    fun replay_pinByRemovedMember_isInvalid() {
        val w = WorldBuilder()
        val g = w.genesis(members = listOf(TAdmin))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        w.emit(TOwner, RoomEventPayload.MemberRemove(TAdmin, null))
        w.emit(TAdmin, null, pin = true)
        val result = w.fold(g)

        assertEquals(emptySet(), result.validPins)
    }

    @Test
    fun replay_pinByConcurrentlyDemotedAdmin_isInvalidOutsideDemotionAncestry() {
        val w = WorldBuilder()
        val g = w.genesis(members = listOf(TAdmin))
        val grant = w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        w.emit(TOwner, RoomEventPayload.RemoveAdmin(TAdmin), prevIds = listOf(g.nodeId, grant))
        w.emit(TAdmin, null, prevIds = listOf(g.nodeId, grant), pin = true)
        val result = w.fold(g)

        assertEquals(emptySet(), result.validPins)
    }

    @Test
    fun replay_pinInsideDemotionAncestry_isValid() {
        val w = WorldBuilder()
        val g = w.genesis(members = listOf(TAdmin))
        val grant = w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        val pin = w.emit(TAdmin, null, prevIds = listOf(g.nodeId, grant), pin = true)
        w.emit(TOwner, RoomEventPayload.RemoveAdmin(TAdmin), prevIds = listOf(g.nodeId, grant, pin))
        val result = w.fold(g)

        assertEquals(setOf(pin), result.validPins)
    }

    @Test
    fun replay_pinAfterRegrant_isValid() {
        val w = WorldBuilder()
        val g = w.genesis(members = listOf(TAdmin))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        w.emit(TOwner, RoomEventPayload.RemoveAdmin(TAdmin))
        val regrant = w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        val pin = w.emit(TAdmin, null, prevIds = listOf(regrant), pin = true)
        val result = w.fold(g)

        assertEquals(setOf(pin), result.validPins)
    }

    @Test
    fun replay_pins_neverChangeMembersOwnerOrSeals() {
        val w = WorldBuilder()
        val g = w.genesis(members = listOf(TAdmin, TMember))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        w.emit(TOwner, null, pin = true)
        w.emit(TMember, null, pin = true)
        w.emit(TAdmin, RoomEventPayload.MemberRemove(TMember, null))
        w.emit(TAdmin, null, pin = true)
        w.emit(TMember, null, pin = true)
        val withPins = w.fold(g)

        val v = WorldBuilder()
        val g2 = v.genesis(members = listOf(TAdmin, TMember))
        v.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        v.emit(TAdmin, RoomEventPayload.MemberRemove(TMember, null))
        val withoutPins = v.fold(g2)

        assertEquals(shapeOf(withoutPins), shapeOf(withPins))
        assertEquals(withoutPins.output.ownerAccountId, withPins.output.ownerAccountId)
        assertEquals(withoutPins.seals.keys, withPins.seals.keys)
        assertEquals(2, withPins.validPins.size)
    }

    @Test
    fun text_rows_ride_the_order_as_noops() {
        // Content rows (null event) sit in closures and positions — the grant below is
        // chained over them, as frontier tips are in production — but exercise no
        // authority: the fold output must equal the content-free world's exactly.
        val w = WorldBuilder()
        val g = w.genesis(members = listOf(TAdmin, TMember))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        w.emit(TMember, null)
        w.emit(TOutsider, null, prevIds = listOf(g.nodeId))
        w.emit(TAdmin, RoomEventPayload.MemberAdd(TOutsider))
        val withText = w.fold(g)

        val v = WorldBuilder()
        val g2 = v.genesis(members = listOf(TAdmin, TMember))
        v.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        v.emit(TAdmin, RoomEventPayload.MemberAdd(TOutsider))
        val withoutText = v.fold(g2)

        assertEquals(
            withoutText.output.copy(members = shapeOf(withoutText)),
            withText.output.copy(members = shapeOf(withText))
        )
        assertEquals(withoutText.seals.keys, withText.seals.keys)
        assertEquals(
            row(TOutsider, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
            memberOf(withText, TOutsider),
        )
    }

    // ------------------------------------------------------------------
    // Genesis
    // ------------------------------------------------------------------

    @Test
    fun genesis_authorDiffersFromOwner_authorIsActiveAdmin() {
        val w = WorldBuilder()
        val g = w.genesis(author = TAdmin, members = listOf(TOwner, TMember), owner = TOwner, spaceId = TSpace)
        val result = w.fold(g)

        assertEquals(TOwner, result.output.ownerAccountId)
        assertEquals(row(TOwner, RoomMemberRole.OWNER, RoomMemberStatus.ACTIVE), memberOf(result, TOwner))
        assertEquals(row(TAdmin, RoomMemberRole.ADMIN, RoomMemberStatus.ACTIVE), memberOf(result, TAdmin))
        assertEquals(row(TMember, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE), memberOf(result, TMember))
    }

    @Test
    fun genesis_standaloneForeignOwner_authorOwns() {
        val w = WorldBuilder()
        val g = w.genesis(author = TAdmin, members = listOf(TOwner, TMember), owner = TOwner)
        val result = w.fold(g)

        assertEquals(TAdmin, result.output.ownerAccountId)
        assertEquals(row(TOwner, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE), memberOf(result, TOwner))
    }

    @Test
    fun genesis_ownerOutsideInitialMembers_authorOwns() {
        val w = WorldBuilder()
        val g = w.genesis(author = TAdmin, members = listOf(TMember), owner = TOwner, spaceId = TSpace)
        val result = w.fold(g)

        assertEquals(TAdmin, result.output.ownerAccountId)
        assertEquals(null, memberOf(result, TOwner))
    }

    @Test
    fun genesis_spaceControl_onlyAuthorIsMemberAndOwner() {
        val w = WorldBuilder()
        val g = w.genesis(
            author = TAdmin,
            members = listOf(TOwner, TMember),
            owner = TOwner,
            roomType = RoomType.SPACE_CONTROL,
        )
        val result = w.fold(g)

        assertEquals(setOf(TAdmin), result.output.members.keys)
        assertEquals(TAdmin, result.output.ownerAccountId)
        assertEquals(RoomType.SPACE_CONTROL, result.output.roomType)
        assertEquals(
            row(TAdmin, RoomMemberRole.OWNER, RoomMemberStatus.ACTIVE, accessBits = setOf(AccessBit.READ)),
            memberOf(result, TAdmin),
        )
    }

    @Test
    fun genesis_bans_giveBannedRowsWithoutBoundaryAndNeverBanOwner() {
        val w = WorldBuilder()
        val g = w.genesis(members = listOf(TMember), bans = listOf(TOutsider, TOwner))
        val result = w.fold(g)

        assertEquals(row(TOutsider, RoomMemberRole.MEMBER, RoomMemberStatus.BANNED), memberOf(result, TOutsider))
        assertEquals(row(TOwner, RoomMemberRole.OWNER, RoomMemberStatus.ACTIVE), memberOf(result, TOwner))
    }

    @Test
    fun genesis_settings_seedDefaultBitsJoinPolicyAndArchived() {
        val w = WorldBuilder()
        val g = w.genesis(
            members = listOf(TMember),
            settings = listOf(
                defaultBitsSetting(AccessBit.WRITE, AccessBit.PIN),
                SettingEntry(SettingKeys.JOIN_POLICY, SettingKeys.JOIN_POLICY_OPEN),
                SettingEntry(SettingKeys.ARCHIVED, SettingKeys.ARCHIVED_TRUE),
            ),
        )
        val result = w.fold(g)

        assertEquals(
            RoomSettings(setOf(AccessBit.WRITE, AccessBit.PIN), JoinPolicy.OPEN, true, null),
            result.output.settings,
        )
        assertEquals(setOf(AccessBit.READ), memberOf(result, TMember)?.accessBits)
        assertEquals(setOf(AccessBit.READ), memberOf(result, TOwner)?.accessBits)
    }

    @Test
    fun genesis_noSettings_standaloneDefaults() {
        val w = WorldBuilder()
        val g = w.genesis(members = listOf(TMember))
        val result = w.fold(g)

        assertEquals(RoomSettings.STANDALONE, result.output.settings)
        assertEquals(RoomType.TEXT_CHANNEL, result.output.roomType)
        assertNull(result.output.space)
        assertEquals(emptyMap(), result.output.boundaries)
    }

    // ------------------------------------------------------------------
    // Invite, join, ban, unban, withdrawal, add
    // ------------------------------------------------------------------

    @Test
    fun memberInvite_byAdmin_targetBecomesInvited() {
        val f = adminFixture()
        f.w.emit(TAdmin, RoomEventPayload.MemberInvite(TOutsider))
        val result = f.w.fold(f.g)

        assertEquals(row(TOutsider, RoomMemberRole.MEMBER, RoomMemberStatus.INVITED), memberOf(result, TOutsider))
    }

    @Test
    fun memberInvite_byNonAdmin_isIgnored() {
        val f = adminFixture()
        f.w.emit(TMember, RoomEventPayload.MemberInvite(TOutsider))

        assertNull(memberOf(f.w.fold(f.g), TOutsider))
    }

    @Test
    fun memberInvite_ofFormerMember_keepsRemovalNode() {
        val f = adminFixture()
        val removal = f.w.emit(TAdmin, RoomEventPayload.MemberRemove(TMember, null))
        f.w.emit(TAdmin, RoomEventPayload.MemberInvite(TMember))

        assertEquals(
            row(TMember, RoomMemberRole.MEMBER, RoomMemberStatus.INVITED, removal),
            memberOf(f.w.fold(f.g), TMember),
        )
    }

    @Test
    fun memberInvite_ofActiveOrBannedAccount_isIgnored() {
        val f = adminFixture(bans = listOf(TOutsider))
        f.w.emit(TAdmin, RoomEventPayload.MemberInvite(TMember))
        f.w.emit(TAdmin, RoomEventPayload.MemberInvite(TOutsider))
        val result = f.w.fold(f.g)

        assertEquals(RoomMemberStatus.ACTIVE, memberOf(result, TMember)?.status)
        assertEquals(RoomMemberStatus.BANNED, memberOf(result, TOutsider)?.status)
    }

    @Test
    fun memberJoin_invited_becomesActive() {
        val f = adminFixture()
        f.w.emit(TAdmin, RoomEventPayload.MemberInvite(TOutsider))
        f.w.emit(TOutsider, RoomEventPayload.MemberJoin())

        assertEquals(
            row(TOutsider, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
            memberOf(f.w.fold(f.g), TOutsider),
        )
    }

    @Test
    fun memberJoin_openPolicyUninvited_becomesActive() {
        val f = adminFixture(settings = listOf(SettingEntry(SettingKeys.JOIN_POLICY, SettingKeys.JOIN_POLICY_OPEN)))
        f.w.emit(TOutsider, RoomEventPayload.MemberJoin())

        assertEquals(
            row(TOutsider, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
            memberOf(f.w.fold(f.g), TOutsider),
        )
    }

    @Test
    fun memberJoin_closedAndUninvited_isIgnored() {
        val f = adminFixture()
        f.w.emit(TOutsider, RoomEventPayload.MemberJoin())

        assertNull(memberOf(f.w.fold(f.g), TOutsider))
    }

    @Test
    fun memberJoin_banned_isIgnoredEvenWhenOpen() {
        val f = adminFixture(
            settings = listOf(SettingEntry(SettingKeys.JOIN_POLICY, SettingKeys.JOIN_POLICY_OPEN)),
            bans = listOf(TOutsider),
        )
        f.w.emit(TOutsider, RoomEventPayload.MemberJoin())

        assertEquals(RoomMemberStatus.BANNED, memberOf(f.w.fold(f.g), TOutsider)?.status)
    }

    @Test
    fun memberBan_activeAdmin_becomesBannedWithBoundaryRoleResetAndSeal() {
        val f = adminFixture()
        val ban = f.w.emit(TOwner, RoomEventPayload.MemberBan(TAdmin))
        val result = f.w.fold(f.g)

        assertEquals(row(TAdmin, RoomMemberRole.MEMBER, RoomMemberStatus.BANNED, ban), memberOf(result, TAdmin))
        assertEquals(ban, result.seals[TAdmin])
    }

    @Test
    fun memberBan_bannedAdminBackdatedActSortedBeforeBan_isVoid() {
        val f = adminFixture()
        f.w.emit(TAdmin, RoomEventPayload.MemberAdd(TOutsider), listOf(f.base))
        f.w.emit(TOwner, RoomEventPayload.MemberBan(TAdmin), listOf(f.base))
        val result = f.w.fold(f.g)

        assertNull(memberOf(result, TOutsider))
    }

    @Test
    fun memberBan_bannedAdminConcurrentActSortedAfterBan_isVoid() {
        val f = adminFixture()
        f.w.emit(TOwner, RoomEventPayload.MemberBan(TAdmin), listOf(f.base))
        f.w.emit(TAdmin, RoomEventPayload.MemberAdd(TOutsider), listOf(f.base))

        assertNull(memberOf(f.w.fold(f.g), TOutsider))
    }

    @Test
    fun memberBan_owner_isIgnored() {
        val f = adminFixture()
        f.w.emit(TAdmin, RoomEventPayload.MemberBan(TOwner))

        assertEquals(
            row(TOwner, RoomMemberRole.OWNER, RoomMemberStatus.ACTIVE),
            memberOf(f.w.fold(f.g), TOwner),
        )
    }

    @Test
    fun memberBan_byNonAdmin_isIgnored() {
        val f = adminFixture()
        f.w.emit(TMember, RoomEventPayload.MemberBan(TAdminB))

        assertEquals(RoomMemberStatus.ACTIVE, memberOf(f.w.fold(f.g), TAdminB)?.status)
    }

    @Test
    fun memberBan_removedAccount_keepsOldRemovalNodeId() {
        val f = adminFixture()
        val removal = f.w.emit(TAdmin, RoomEventPayload.MemberRemove(TMember, null))
        f.w.emit(TAdmin, RoomEventPayload.MemberBan(TMember))

        assertEquals(
            row(TMember, RoomMemberRole.MEMBER, RoomMemberStatus.BANNED, removal),
            memberOf(f.w.fold(f.g), TMember),
        )
    }

    @Test
    fun memberBan_neverMember_isBannedWithNullRemovalNode() {
        val f = adminFixture()
        f.w.emit(TAdmin, RoomEventPayload.MemberBan(TOutsider))

        assertEquals(
            row(TOutsider, RoomMemberRole.MEMBER, RoomMemberStatus.BANNED),
            memberOf(f.w.fold(f.g), TOutsider),
        )
    }

    @Test
    fun memberUnban_bannedWithBoundary_becomesRemovedKeepingBoundary() {
        val f = adminFixture()
        val ban = f.w.emit(TAdmin, RoomEventPayload.MemberBan(TMember))
        f.w.emit(TAdminB, RoomEventPayload.MemberUnban(TMember))

        assertEquals(
            row(TMember, RoomMemberRole.MEMBER, RoomMemberStatus.REMOVED, ban),
            memberOf(f.w.fold(f.g), TMember),
        )
    }

    @Test
    fun memberUnban_bannedWithoutBoundary_dropsRow() {
        val f = adminFixture(bans = listOf(TOutsider))
        f.w.emit(TAdmin, RoomEventPayload.MemberUnban(TOutsider))

        assertNull(memberOf(f.w.fold(f.g), TOutsider))
    }

    @Test
    fun memberUnban_notBannedOrByNonAdmin_isIgnored() {
        val f = adminFixture(bans = listOf(TOutsider))
        f.w.emit(TAdmin, RoomEventPayload.MemberUnban(TMember))
        f.w.emit(TMember, RoomEventPayload.MemberUnban(TOutsider))
        val result = f.w.fold(f.g)

        assertEquals(RoomMemberStatus.ACTIVE, memberOf(result, TMember)?.status)
        assertEquals(RoomMemberStatus.BANNED, memberOf(result, TOutsider)?.status)
    }

    @Test
    fun memberAdd_afterUnban_reactivates() {
        val f = adminFixture()
        f.w.emit(TAdmin, RoomEventPayload.MemberBan(TMember))
        f.w.emit(TAdmin, RoomEventPayload.MemberUnban(TMember))
        f.w.emit(TAdmin, RoomEventPayload.MemberAdd(TMember))

        assertEquals(
            row(TMember, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
            memberOf(f.w.fold(f.g), TMember),
        )
    }

    @Test
    fun memberRemove_invitedByAdminWithoutBoundary_dropsRow() {
        val f = adminFixture()
        f.w.emit(TAdmin, RoomEventPayload.MemberInvite(TOutsider))
        f.w.emit(TAdmin, RoomEventPayload.MemberRemove(TOutsider, null))

        assertNull(memberOf(f.w.fold(f.g), TOutsider))
    }

    @Test
    fun memberRemove_invitedByInviteeItself_dropsRow() {
        val f = adminFixture()
        f.w.emit(TAdmin, RoomEventPayload.MemberInvite(TOutsider))
        f.w.emit(TOutsider, RoomEventPayload.MemberRemove(TOutsider, null))

        assertNull(memberOf(f.w.fold(f.g), TOutsider))
    }

    @Test
    fun memberRemove_invitedFormerMember_restoresRemovedWithPriorBoundary() {
        val f = adminFixture()
        val removal = f.w.emit(TAdmin, RoomEventPayload.MemberRemove(TMember, null))
        f.w.emit(TAdmin, RoomEventPayload.MemberInvite(TMember))
        f.w.emit(TAdmin, RoomEventPayload.MemberRemove(TMember, null))

        assertEquals(
            row(TMember, RoomMemberRole.MEMBER, RoomMemberStatus.REMOVED, removal),
            memberOf(f.w.fold(f.g), TMember),
        )
    }

    @Test
    fun memberAdd_inSpaceControlRoom_isIgnored() {
        val c = controlFixture()
        c.w.emit(TOwner, RoomEventPayload.MemberAdd(TOutsider))

        assertNull(memberOf(c.fold(), TOutsider))
    }

    @Test
    fun memberAdd_bannedAccount_isIgnored() {
        val f = adminFixture(bans = listOf(TOutsider))
        f.w.emit(TAdmin, RoomEventPayload.MemberAdd(TOutsider))

        assertEquals(RoomMemberStatus.BANNED, memberOf(f.w.fold(f.g), TOutsider)?.status)
    }

    @Test
    fun memberAdd_invitedAccount_becomesActive() {
        val f = adminFixture()
        f.w.emit(TAdmin, RoomEventPayload.MemberInvite(TOutsider))
        f.w.emit(TAdmin, RoomEventPayload.MemberAdd(TOutsider))

        assertEquals(
            row(TOutsider, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
            memberOf(f.w.fold(f.g), TOutsider),
        )
    }

    // ------------------------------------------------------------------
    // Access bits and settings
    // ------------------------------------------------------------------

    @Test
    fun setAccess_adminOnActiveMember_setsExtraBitsAndEffectiveBits() {
        val f = adminFixture()
        f.w.emit(TAdmin, RoomEventPayload.SetAccess(TMember, bitsOf(AccessBit.PIN)))

        assertEquals(
            row(TMember, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE, extraBits = setOf(AccessBit.PIN)),
            memberOf(f.w.fold(f.g), TMember),
        )
    }

    @Test
    fun setAccess_byNonAdmin_isIgnored() {
        val f = adminFixture()
        f.w.emit(TMember, RoomEventPayload.SetAccess(TMember, bitsOf(AccessBit.PIN)))

        assertEquals(emptySet(), memberOf(f.w.fold(f.g), TMember)?.extraBits)
    }

    @Test
    fun setAccess_targetNotActive_isIgnored() {
        val f = adminFixture()
        f.w.emit(TAdmin, RoomEventPayload.MemberInvite(TOutsider))
        f.w.emit(TAdmin, RoomEventPayload.SetAccess(TOutsider, bitsOf(AccessBit.PIN)))
        f.w.emit(TAdmin, RoomEventPayload.SetAccess(TMember, bitsOf(AccessBit.PIN)))
        f.w.emit(TAdmin, RoomEventPayload.MemberRemove(TMember, null))
        f.w.emit(TAdmin, RoomEventPayload.SetAccess(TMember, bitsOf(AccessBit.PIN)))
        val result = f.w.fold(f.g)

        assertEquals(emptySet(), memberOf(result, TOutsider)?.extraBits)
        assertEquals(emptySet(), memberOf(result, TMember)?.extraBits)
    }

    @Test
    fun setAccess_memberBitsAreReadUnionDefaultUnionExtra() {
        val f = adminFixture(settings = listOf(defaultBitsSetting(AccessBit.PIN)))
        f.w.emit(TAdmin, RoomEventPayload.SetAccess(TMember, bitsOf(AccessBit.WRITE)))
        val member = memberOf(f.w.fold(f.g), TMember)

        assertEquals(setOf(AccessBit.READ, AccessBit.PIN, AccessBit.WRITE), member?.accessBits)
        assertEquals(setOf(AccessBit.WRITE), member?.extraBits)
    }

    @Test
    fun setAccess_adminsAndOwnerHoldAllGrantableBitsRegardlessOfDefaultBits() {
        val f = adminFixture(settings = listOf(defaultBitsSetting()))
        val result = f.w.fold(f.g)

        assertEquals(ALL_BITS, memberOf(result, TOwner)?.accessBits)
        assertEquals(ALL_BITS, memberOf(result, TAdmin)?.accessBits)
        assertEquals(setOf(AccessBit.READ), memberOf(result, TMember)?.accessBits)
    }

    @Test
    fun setAccess_removingExtraBit_clearsItAndRecordsBoundary() {
        val f = adminFixture()
        f.w.emit(TAdmin, RoomEventPayload.SetAccess(TMember, bitsOf(AccessBit.PIN)))
        val revoke = f.w.emit(TAdmin, RoomEventPayload.SetAccess(TMember, bitsOf()))
        val result = f.w.fold(f.g)

        assertEquals(row(TMember, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE), memberOf(result, TMember))
        assertEquals(mapOf((TMember to AccessBit.PIN) to revoke), result.output.boundaries)
    }

    @Test
    fun settingSet_defaultBits_appliesHexOfAccessBits() {
        val f = adminFixture()
        f.w.emit(TAdmin, setDefaultBits(AccessBit.WRITE, AccessBit.REACT, AccessBit.PIN))
        val result = f.w.fold(f.g)

        assertEquals(
            RoomSettings(setOf(AccessBit.WRITE, AccessBit.REACT, AccessBit.PIN), JoinPolicy.CLOSED, false, null),
            result.output.settings,
        )
        assertEquals(ALL_BITS, memberOf(result, TMember)?.accessBits)
    }

    @Test
    fun settingSet_defaultBitsWithReadBit_readIsNeverADefaultBit() {
        val f = adminFixture()
        f.w.emit(TAdmin, setDefaultBits(AccessBit.READ, AccessBit.WRITE))

        assertEquals(setOf(AccessBit.WRITE), f.w.fold(f.g).output.settings.defaultBits)
    }

    @Test
    fun settingSet_unparseableDefaultBits_grantsNoDefaultBits() {
        for (junk in listOf("zz", "abc", null)) {
            val f = adminFixture()
            f.w.emit(TAdmin, RoomEventPayload.SettingSet(SettingKeys.DEFAULT_BITS, junk))
            val result = f.w.fold(f.g)

            assertEquals(emptySet(), result.output.settings.defaultBits, "value $junk")
            assertEquals(setOf(AccessBit.READ), memberOf(result, TMember)?.accessBits, "value $junk")
        }
    }

    @Test
    fun settingSet_joinPolicy_openOpensAnythingElseCloses() {
        val f = adminFixture()
        f.w.emit(TAdmin, RoomEventPayload.SettingSet(SettingKeys.JOIN_POLICY, SettingKeys.JOIN_POLICY_OPEN))
        assertEquals(JoinPolicy.OPEN, f.w.fold(f.g).output.settings.joinPolicy)

        f.w.emit(TAdmin, RoomEventPayload.SettingSet(SettingKeys.JOIN_POLICY, "nonsense"))
        assertEquals(JoinPolicy.CLOSED, f.w.fold(f.g).output.settings.joinPolicy)
    }

    @Test
    fun settingSet_archived_nullIsNotArchivedAnyValueArchives() {
        val f = adminFixture()
        f.w.emit(TAdmin, RoomEventPayload.SettingSet(SettingKeys.ARCHIVED, "whatever"))
        assertTrue(f.w.fold(f.g).output.settings.archived)

        f.w.emit(TAdmin, RoomEventPayload.SettingSet(SettingKeys.ARCHIVED, null))
        assertEquals(false, f.w.fold(f.g).output.settings.archived)
    }

    @Test
    fun settingSet_unknownKey_hasNoEffect() {
        val f = adminFixture()
        f.w.emit(TAdmin, RoomEventPayload.SettingSet("color", "red", cause = newMessageId()))
        val result = f.w.fold(f.g)

        assertEquals(RoomSettings.STANDALONE, result.output.settings)
    }

    @Test
    fun settingSet_byNonAdmin_isIgnored() {
        val f = adminFixture()
        f.w.emit(TMember, setDefaultBits())
        f.w.emit(TMember, RoomEventPayload.SettingSet(SettingKeys.ARCHIVED, "true"))

        assertEquals(RoomSettings.STANDALONE, f.w.fold(f.g).output.settings)
    }

    @Test
    fun settingSet_archiveInOrdinaryRoom_removesGrantableBitsFromEveryoneAndRecordsBoundaries() {
        val f = adminFixture()
        val archive = f.w.emit(TAdmin, RoomEventPayload.SettingSet(SettingKeys.ARCHIVED, "true"))
        val result = f.w.fold(f.g)

        for (account in listOf(TOwner, TAdmin, TAdminB, TMember)) {
            assertEquals(setOf(AccessBit.READ), memberOf(result, account)?.accessBits, "$account")
        }
        assertEquals(archive, result.output.boundaries[TOwner to AccessBit.PIN])
        assertEquals(archive, result.output.boundaries[TAdmin to AccessBit.REACT])
        assertEquals(archive, result.output.boundaries[TMember to AccessBit.WRITE])
        assertNull(result.output.boundaries[TMember to AccessBit.READ])
    }

    @Test
    fun settingSet_unarchive_restoresBitsAndClearsBoundaries() {
        val f = adminFixture()
        f.w.emit(TAdmin, RoomEventPayload.SettingSet(SettingKeys.ARCHIVED, "true"))
        f.w.emit(TAdmin, RoomEventPayload.SettingSet(SettingKeys.ARCHIVED, null))
        val result = f.w.fold(f.g)

        assertEquals(ALL_BITS, memberOf(result, TOwner)?.accessBits)
        assertEquals(MEMBER_BITS, memberOf(result, TMember)?.accessBits)
        assertEquals(emptyMap(), result.output.boundaries)
    }

    @Test
    fun settingSet_archiveInSpaceControlRoom_isOwnerOnlyAndMasksNothing() {
        val c = controlFixture()
        c.w.emit(TAdmin, RoomEventPayload.SettingSet(SettingKeys.ARCHIVED, "true"))
        assertEquals(false, c.fold().output.settings.archived)

        c.w.emit(TOwner, RoomEventPayload.SettingSet(SettingKeys.ARCHIVED, "true"))
        val result = c.fold()
        assertTrue(result.output.settings.archived)
        // The archive masks nothing: everyone keeps the control room's only bit, so no boundary is recorded.
        assertEquals(setOf(AccessBit.READ), memberOf(result, TOwner)?.accessBits)
        assertEquals(setOf(AccessBit.READ), memberOf(result, TAdmin)?.accessBits)
        assertEquals(setOf(AccessBit.READ), memberOf(result, TMember)?.accessBits)
        assertEquals(emptyMap(), result.output.boundaries)
    }

    // ------------------------------------------------------------------
    // Boundaries
    // ------------------------------------------------------------------

    @Test
    fun boundaries_defaultBitsNarrowing_recordsNodeForPlainMembersOnly() {
        val f = adminFixture()
        val narrow = f.w.emit(TAdmin, setDefaultBits(AccessBit.WRITE))
        val result = f.w.fold(f.g)

        assertEquals(mapOf((TMember to AccessBit.REACT) to narrow), result.output.boundaries)
    }

    @Test
    fun boundaries_regrant_clearsTheBoundary() {
        val f = adminFixture()
        f.w.emit(TAdmin, setDefaultBits(AccessBit.WRITE))
        f.w.emit(TAdmin, setDefaultBits(AccessBit.WRITE, AccessBit.REACT))

        assertEquals(emptyMap(), f.w.fold(f.g).output.boundaries)
    }

    @Test
    fun boundaries_removalAndBan_recordNodeForNonReadBitsOnly() {
        val f = adminFixture()
        val removal = f.w.emit(TAdmin, RoomEventPayload.MemberRemove(TMember, null))
        val ban = f.w.emit(TAdmin, RoomEventPayload.MemberBan(TAdminB))
        val result = f.w.fold(f.g)

        assertEquals(removal, result.output.boundaries[TMember to AccessBit.WRITE])
        assertEquals(removal, result.output.boundaries[TMember to AccessBit.REACT])
        assertEquals(ban, result.output.boundaries[TAdminB to AccessBit.PIN])
        assertTrue(result.output.boundaries.keys.none { it.second == AccessBit.READ })
    }

    @Test
    fun boundaries_reAddAfterRemoval_clearsBoundaries() {
        val f = adminFixture()
        f.w.emit(TAdmin, RoomEventPayload.MemberRemove(TMember, null))
        f.w.emit(TAdmin, RoomEventPayload.MemberAdd(TMember))

        assertEquals(emptyMap(), f.w.fold(f.g).output.boundaries)
    }

    // ------------------------------------------------------------------
    // Pins
    // ------------------------------------------------------------------

    @Test
    fun pin_memberWithPinViaSetAccess_isValid() {
        val f = adminFixture()
        f.w.emit(TAdmin, RoomEventPayload.SetAccess(TMember, bitsOf(AccessBit.PIN)))
        val pin = f.w.emit(TMember, null, pin = true)

        assertEquals(setOf(pin), f.w.fold(f.g).validPins)
    }

    @Test
    fun pin_memberWithPinViaDefaultBits_isValid() {
        val f = adminFixture(settings = listOf(defaultBitsSetting(AccessBit.WRITE, AccessBit.PIN)))
        val pin = f.w.emit(TMember, null, pin = true)

        assertEquals(setOf(pin), f.w.fold(f.g).validPins)
    }

    @Test
    fun pin_afterPinBitRevoked_isInvalid() {
        val f = adminFixture()
        f.w.emit(TAdmin, RoomEventPayload.SetAccess(TMember, bitsOf(AccessBit.PIN)))
        f.w.emit(TAdmin, RoomEventPayload.SetAccess(TMember, bitsOf()))
        f.w.emit(TMember, null, pin = true)

        assertEquals(emptySet(), f.w.fold(f.g).validPins)
    }

    @Test
    fun pin_adminInArchivedRoom_isInvalidButEarlierPinStands() {
        val f = adminFixture()
        val before = f.w.emit(TAdmin, null, pin = true)
        f.w.emit(TAdmin, RoomEventPayload.SettingSet(SettingKeys.ARCHIVED, "true"))
        f.w.emit(TAdmin, null, pin = true)
        f.w.emit(TOwner, null, pin = true)

        assertEquals(setOf(before), f.w.fold(f.g).validPins)
    }

    // ------------------------------------------------------------------
    // Causes
    // ------------------------------------------------------------------

    @Test
    fun cause_memberEventsAndSettingSet_carryTheEventsCause() {
        val f = adminFixture()
        val inviteCause = newMessageId()
        val accessCause = newMessageId()
        val settingCause = newMessageId()
        f.w.emit(TAdmin, RoomEventPayload.MemberInvite(TOutsider, cause = inviteCause))
        f.w.emit(TAdmin, RoomEventPayload.SetAccess(TMember, bitsOf(AccessBit.PIN), cause = accessCause))
        f.w.emit(TAdmin, setDefaultBits(AccessBit.WRITE, cause = settingCause))
        val result = f.w.fold(f.g)

        assertEquals(inviteCause, memberOf(result, TOutsider)?.cause)
        assertEquals(accessCause, memberOf(result, TMember)?.cause)
        assertEquals(settingCause, result.output.settings.cause)
    }

    @Test
    fun cause_settingSetThatChangesNothing_keepsEarlierCause() {
        val f = adminFixture()
        val first = newMessageId()
        f.w.emit(TAdmin, setDefaultBits(AccessBit.WRITE, cause = first))
        f.w.emit(TAdmin, setDefaultBits(AccessBit.WRITE, cause = newMessageId()))

        assertEquals(first, f.w.fold(f.g).output.settings.cause)
    }

    // ------------------------------------------------------------------
    // Concurrency rule: narrowing beats widening
    // ------------------------------------------------------------------

    @Test
    fun concurrency_removalVersusReAdd_targetStaysRemovedInEveryOrder() {
        for (alreadyRemoved in listOf(false, true)) {
            for (removalFirst in listOf(true, false)) {
                val member = removalVsReAdd(removalFirst, alreadyRemoved)
                assertEquals(
                    RoomMemberStatus.REMOVED,
                    member?.status,
                    "alreadyRemoved=$alreadyRemoved removalFirst=$removalFirst",
                )
            }
        }
    }

    @Test
    fun concurrency_banVersusInvite_targetIsNotInvited() {
        for (banFirst in listOf(true, false)) {
            val f = adminFixture()
            val ban = { f.w.emit(TAdmin, RoomEventPayload.MemberBan(TOutsider), listOf(f.base)) }
            val invite = { f.w.emit(TAdminB, RoomEventPayload.MemberInvite(TOutsider), listOf(f.base)) }
            if (banFirst) {
                ban(); invite()
            } else {
                invite(); ban()
            }

            assertEquals(RoomMemberStatus.BANNED, memberOf(f.w.fold(f.g), TOutsider)?.status, "banFirst=$banFirst")
        }
    }

    @Test
    fun concurrency_banVersusUnban_staysBanned() {
        for (unbanFirst in listOf(true, false)) {
            val f = adminFixture()
            f.w.emit(TOwner, RoomEventPayload.MemberBan(TMember))
            val base = f.w.last()
            val ban = { f.w.emit(TAdmin, RoomEventPayload.MemberBan(TMember), listOf(base)) }
            val unban = { f.w.emit(TAdminB, RoomEventPayload.MemberUnban(TMember), listOf(base)) }
            if (unbanFirst) {
                unban(); ban()
            } else {
                ban(); unban()
            }

            assertEquals(RoomMemberStatus.BANNED, memberOf(f.w.fold(f.g), TMember)?.status, "unbanFirst=$unbanFirst")
        }
    }

    @Test
    fun concurrency_joinVersusWithdrawalOfItsInvite_joinIsVoid() {
        for (joinFirst in listOf(true, false)) {
            val f = adminFixture()
            f.w.emit(TAdmin, RoomEventPayload.MemberInvite(TOutsider))
            val base = f.w.last()
            val join = { f.w.emit(TOutsider, RoomEventPayload.MemberJoin(), listOf(base)) }
            val withdraw = { f.w.emit(TAdmin, RoomEventPayload.MemberRemove(TOutsider, null), listOf(base)) }
            if (joinFirst) {
                join(); withdraw()
            } else {
                withdraw(); join()
            }

            assertNull(memberOf(f.w.fold(f.g), TOutsider), "joinFirst=$joinFirst")
        }
    }

    @Test
    fun concurrency_openPolicyJoinVersusClose_joinIsVoid() {
        for (joinFirst in listOf(true, false)) {
            val f = adminFixture(settings = listOf(SettingEntry(SettingKeys.JOIN_POLICY, SettingKeys.JOIN_POLICY_OPEN)))
            val join = { f.w.emit(TOutsider, RoomEventPayload.MemberJoin(), listOf(f.base)) }
            val close = {
                f.w.emit(
                    TAdmin,
                    RoomEventPayload.SettingSet(SettingKeys.JOIN_POLICY, SettingKeys.JOIN_POLICY_CLOSED),
                    listOf(f.base)
                )
            }
            if (joinFirst) {
                join(); close()
            } else {
                close(); join()
            }
            val result = f.w.fold(f.g)

            assertNull(memberOf(result, TOutsider), "joinFirst=$joinFirst")
            assertEquals(JoinPolicy.CLOSED, result.output.settings.joinPolicy)
        }
    }

    @Test
    fun concurrency_inviteBackedJoinVersusPolicyClose_joinStands() {
        for (joinFirst in listOf(true, false)) {
            val f = adminFixture(settings = listOf(SettingEntry(SettingKeys.JOIN_POLICY, SettingKeys.JOIN_POLICY_OPEN)))
            f.w.emit(TAdmin, RoomEventPayload.MemberInvite(TOutsider))
            val base = f.w.last()
            val join = { f.w.emit(TOutsider, RoomEventPayload.MemberJoin(), listOf(base)) }
            val close = {
                f.w.emit(
                    TAdmin,
                    RoomEventPayload.SettingSet(SettingKeys.JOIN_POLICY, SettingKeys.JOIN_POLICY_CLOSED),
                    listOf(base)
                )
            }
            if (joinFirst) {
                join(); close()
            } else {
                close(); join()
            }

            assertEquals(
                RoomMemberStatus.ACTIVE,
                memberOf(f.w.fold(f.g), TOutsider)?.status,
                "joinFirst=$joinFirst",
            )
        }
    }

    @Test
    fun concurrency_defaultBitsDiffs_eachAdminOnlyTouchesItsOwnBit() {
        for (widenFirst in listOf(true, false)) {
            val f = adminFixture()
            val widen =
                { f.w.emit(TAdmin, setDefaultBits(AccessBit.WRITE, AccessBit.REACT, AccessBit.PIN), listOf(f.base)) }
            val narrow = { f.w.emit(TAdminB, setDefaultBits(AccessBit.WRITE), listOf(f.base)) }
            if (widenFirst) {
                widen(); narrow()
            } else {
                narrow(); widen()
            }

            assertEquals(
                setOf(AccessBit.WRITE, AccessBit.PIN),
                f.w.fold(f.g).output.settings.defaultBits,
                "widenFirst=$widenFirst",
            )
        }
    }

    @Test
    fun concurrency_extraBitDiffs_eachAdminOnlyTouchesItsOwnBit() {
        for (widenFirst in listOf(true, false)) {
            val f = adminFixture()
            f.w.emit(TAdmin, RoomEventPayload.SetAccess(TMember, bitsOf(AccessBit.WRITE, AccessBit.REACT)))
            val base = f.w.last()
            val widen = {
                f.w.emit(
                    TAdmin,
                    RoomEventPayload.SetAccess(TMember, bitsOf(AccessBit.WRITE, AccessBit.REACT, AccessBit.PIN)),
                    listOf(base)
                )
            }
            val narrow =
                { f.w.emit(TAdminB, RoomEventPayload.SetAccess(TMember, bitsOf(AccessBit.WRITE)), listOf(base)) }
            if (widenFirst) {
                widen(); narrow()
            } else {
                narrow(); widen()
            }
            val member = memberOf(f.w.fold(f.g), TMember)

            assertEquals(setOf(AccessBit.WRITE, AccessBit.PIN), member?.extraBits, "widenFirst=$widenFirst")
            assertEquals(ALL_BITS, member?.accessBits, "widenFirst=$widenFirst")
        }
    }

    @Test
    fun concurrency_defaultBitWideningVersusNarrowing_narrowingWinsInEveryOrder() {
        for (widenFirst in listOf(true, false)) {
            val f = adminFixture()
            val narrowed = f.w.emit(TAdmin, setDefaultBits(AccessBit.WRITE))
            val widen = { f.w.emit(TAdmin, setDefaultBits(AccessBit.WRITE, AccessBit.REACT), listOf(narrowed)) }
            val narrow = { f.w.emit(TAdminB, setDefaultBits(AccessBit.WRITE), listOf(f.base)) }
            if (widenFirst) {
                widen(); narrow()
            } else {
                narrow(); widen()
            }

            assertEquals(
                setOf(AccessBit.WRITE),
                f.w.fold(f.g).output.settings.defaultBits,
                "widenFirst=$widenFirst",
            )
        }
    }

    @Test
    fun concurrency_staleAdminRestatingOldValue_doesNotUndoNewerChange() {
        for (staleFirst in listOf(true, false)) {
            val f = adminFixture()
            val change = { f.w.emit(TAdmin, setDefaultBits(AccessBit.WRITE), listOf(f.base)) }
            val stale = { f.w.emit(TAdminB, setDefaultBits(AccessBit.WRITE, AccessBit.REACT), listOf(f.base)) }
            if (staleFirst) {
                stale(); change()
            } else {
                change(); stale()
            }

            assertEquals(
                setOf(AccessBit.WRITE),
                f.w.fold(f.g).output.settings.defaultBits,
                "staleFirst=$staleFirst",
            )
        }
    }

    @Test
    fun concurrency_narrowingBySealedAuthor_voidsNothing() {
        // TAdmin's concurrent removal of TMember is sorted before the demotion that seals TAdmin; once the
        // seal is carried the removal is void, so TAdminB's concurrent re-add must stand.
        val f = adminFixture()
        f.w.emit(TOwner, RoomEventPayload.MemberRemove(TMember, null))
        val base = f.w.last()
        f.w.emit(TAdmin, RoomEventPayload.MemberRemove(TMember, null), listOf(base))
        f.w.emit(TOwner, RoomEventPayload.RemoveAdmin(TAdmin), listOf(base))
        f.w.emit(TAdminB, RoomEventPayload.MemberAdd(TMember), listOf(base))

        assertEquals(
            row(TMember, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
            memberOf(f.w.fold(f.g), TMember),
        )
    }

    // ------------------------------------------------------------------
    // Control vocabulary (SPACE_CONTROL rooms)
    // ------------------------------------------------------------------

    @Test
    fun space_isNullForOrdinaryRoomsAndEmptyForControlRooms() {
        assertNull(adminFixture().let { it.w.fold(it.g) }.output.space)

        val space = controlFixture().fold().output.space
        assertNotNull(space)
        assertEquals(emptyMap(), space.metadata)
        assertEquals(emptyMap(), space.links)
        assertEquals(emptyMap(), space.access)
        assertEquals(emptySet(), space.roomArchived)
        assertEquals(emptySet(), space.formerOwners)
    }

    @Test
    fun effectiveBits_controlRoom_giveOwnerAdminAndMemberOnlyRead() {
        val result = controlFixture().fold()

        assertEquals(setOf(AccessBit.READ), memberOf(result, TOwner)?.accessBits)
        assertEquals(setOf(AccessBit.READ), memberOf(result, TAdmin)?.accessBits)
        assertEquals(setOf(AccessBit.READ), memberOf(result, TMember)?.accessBits)
    }

    @Test
    fun spaceMetadataSet_perKeyLastWriterWins() {
        val c = controlFixture()
        c.w.emit(
            TAdmin,
            RoomEventPayload.SpaceMetadataSet(listOf(meta("name", "One"), meta("topic", "t")), emptyList())
        )
        c.w.emit(TOwner, RoomEventPayload.SpaceMetadataSet(listOf(meta("name", "Two")), emptyList()))

        assertEquals(mapOf("name" to "Two", "topic" to "t"), c.fold().output.space?.metadata)
    }

    @Test
    fun spaceMetadataSet_nullValue_deletesKey() {
        val c = controlFixture()
        c.w.emit(
            TAdmin,
            RoomEventPayload.SpaceMetadataSet(listOf(meta("name", "One"), meta("topic", "t")), emptyList())
        )
        c.w.emit(TAdmin, RoomEventPayload.SpaceMetadataSet(listOf(meta("topic", null)), emptyList()))

        assertEquals(mapOf("name" to "One"), c.fold().output.space?.metadata)
    }

    @Test
    fun spaceMetadataSet_shapeInvalid_isIgnoredWhole() {
        val c = controlFixture()
        c.w.emit(TAdmin, RoomEventPayload.SpaceMetadataSet(listOf(meta("name", "One")), emptyList()))
        c.w.emit(
            TAdmin,
            RoomEventPayload.SpaceMetadataSet(
                listOf(meta("name", "Two"), meta("topic", "a"), meta("topic", "b")),
                emptyList()
            )
        )
        c.w.emit(
            TAdmin,
            RoomEventPayload.SpaceMetadataSet(listOf(meta("name", "Three"), meta("Bad Key", "x")), emptyList())
        )

        assertEquals(mapOf("name" to "One"), c.fold().output.space?.metadata)
    }

    @Test
    fun spaceMetadataSet_media_setsAndNullRemoves() {
        val c = controlFixture()
        c.w.emit(TAdmin, RoomEventPayload.SpaceMetadataSet(emptyList(), listOf(MediaEntry("avatar", mediaRef()))))
        assertEquals(mapOf("avatar" to mediaRef()), c.fold().output.space?.media)

        c.w.emit(TAdmin, RoomEventPayload.SpaceMetadataSet(emptyList(), listOf(MediaEntry("avatar", null))))
        assertEquals(emptyMap(), c.fold().output.space?.media)
    }

    @Test
    fun spaceMetadataSet_byNonAdmin_isIgnored() {
        val c = controlFixture()
        c.w.emit(TMember, RoomEventPayload.SpaceMetadataSet(listOf(meta("name", "Mine")), emptyList()))

        assertEquals(emptyMap(), c.fold().output.space?.metadata)
    }

    @Test
    fun spaceRoomMetadataSet_perKeyLastWriterWinsAndEmptyRoomDisappears() {
        val c = controlFixture()
        val room = RoomId(Uuid.random())
        c.w.emit(
            TAdmin,
            RoomEventPayload.SpaceRoomMetadataSet(room, listOf(meta("name", "One"), meta("topic", "t")), emptyList())
        )
        c.w.emit(TAdmin, RoomEventPayload.SpaceRoomMetadataSet(room, listOf(meta("name", "Two")), emptyList()))
        assertEquals(mapOf(room to mapOf("name" to "Two", "topic" to "t")), c.fold().output.space?.roomMetadata)

        c.w.emit(
            TAdmin,
            RoomEventPayload.SpaceRoomMetadataSet(room, listOf(meta("name", null), meta("topic", null)), emptyList())
        )
        assertEquals(emptyMap(), c.fold().output.space?.roomMetadata)
    }

    @Test
    fun spaceRoomMetadataSet_duplicateKeysOrNonAdmin_isIgnored() {
        val c = controlFixture()
        val room = RoomId(Uuid.random())
        c.w.emit(
            TAdmin,
            RoomEventPayload.SpaceRoomMetadataSet(room, listOf(meta("name", "a"), meta("name", "b")), emptyList())
        )
        c.w.emit(TMember, RoomEventPayload.SpaceRoomMetadataSet(room, listOf(meta("name", "c")), emptyList()))

        assertEquals(emptyMap(), c.fold().output.space?.roomMetadata)
    }

    @Test
    fun spaceRoomLink_isPermanentAndRejectsControlTypes() {
        val c = controlFixture()
        val room = RoomId(Uuid.random())
        val global = RoomId(Uuid.random())
        val control = RoomId(Uuid.random())
        c.w.emit(TAdmin, RoomEventPayload.SpaceRoomLink(room, RoomType.TEXT_CHANNEL))
        c.w.emit(TAdmin, RoomEventPayload.SpaceRoomLink(room, RoomType.VOICE_CHANNEL))
        c.w.emit(TAdmin, RoomEventPayload.SpaceRoomLink(global, RoomType.GLOBAL_CONTROL))
        c.w.emit(TAdmin, RoomEventPayload.SpaceRoomLink(control, RoomType.SPACE_CONTROL))

        assertEquals(mapOf(room to RoomType.TEXT_CHANNEL), c.fold().output.space?.links)
    }

    @Test
    fun spaceRoomLink_byNonAdmin_isIgnored() {
        val c = controlFixture()
        c.w.emit(TMember, RoomEventPayload.SpaceRoomLink(RoomId(Uuid.random()), RoomType.TEXT_CHANNEL))

        assertEquals(emptyMap(), c.fold().output.space?.links)
    }

    @Test
    fun spaceRoomAccessSet_defaultRole_setsAndEmptyRemovesEntry() {
        val c = controlFixture()
        val room = RoomId(Uuid.random())
        c.w.emit(TAdmin, RoomEventPayload.SpaceRoomAccessSet(room, c.role, bitsOf(AccessBit.READ, AccessBit.WRITE)))
        assertEquals(
            mapOf((room to c.role) to setOf(AccessBit.READ, AccessBit.WRITE)),
            c.fold().output.space?.access,
        )

        c.w.emit(TAdmin, RoomEventPayload.SpaceRoomAccessSet(room, c.role, bitsOf()))
        assertEquals(emptyMap(), c.fold().output.space?.access)
    }

    @Test
    fun spaceRoomAccessSet_otherRoleNonAdminOrNoDefaultRole_isIgnored() {
        val c = controlFixture()
        val room = RoomId(Uuid.random())
        c.w.emit(TAdmin, RoomEventPayload.SpaceRoomAccessSet(room, RoleId(Uuid.random()), bitsOf(AccessBit.READ)))
        c.w.emit(TMember, RoomEventPayload.SpaceRoomAccessSet(room, c.role, bitsOf(AccessBit.READ)))
        assertEquals(emptyMap(), c.fold().output.space?.access)

        c.w.emit(TAdmin, RoomEventPayload.SpaceRoomAccessSet(room, c.role, bitsOf(AccessBit.READ)))
        assertEquals(emptyMap(), c.w.fold(c.g, null).output.space?.access)
    }

    @Test
    fun spaceRoomAccessSet_concurrentDiffsOnDifferentBits_mergePerBit() {
        for (widenFirst in listOf(true, false)) {
            val c = controlFixture()
            val room = RoomId(Uuid.random())
            c.w.emit(TAdmin, RoomEventPayload.SpaceRoomAccessSet(room, c.role, bitsOf(AccessBit.READ, AccessBit.WRITE)))
            val base = c.w.last()
            val widen = {
                c.w.emit(
                    TAdmin,
                    RoomEventPayload.SpaceRoomAccessSet(
                        room,
                        c.role,
                        bitsOf(AccessBit.READ, AccessBit.WRITE, AccessBit.REACT)
                    ),
                    listOf(base)
                )
            }
            val narrow = {
                c.w.emit(
                    TOwner,
                    RoomEventPayload.SpaceRoomAccessSet(room, c.role, bitsOf(AccessBit.READ)),
                    listOf(base)
                )
            }
            if (widenFirst) {
                widen(); narrow()
            } else {
                narrow(); widen()
            }

            assertEquals(
                mapOf((room to c.role) to setOf(AccessBit.READ, AccessBit.REACT)),
                c.fold().output.space?.access,
                "widenFirst=$widenFirst",
            )
        }
    }

    @Test
    fun spaceRoomAccessSet_concurrentWideningOfNarrowedBit_narrowingWins() {
        for (widenFirst in listOf(true, false)) {
            val c = controlFixture()
            val room = RoomId(Uuid.random())
            val initial = c.w.emit(
                TAdmin,
                RoomEventPayload.SpaceRoomAccessSet(room, c.role, bitsOf(AccessBit.READ, AccessBit.WRITE))
            )
            val narrowed = c.w.emit(TAdmin, RoomEventPayload.SpaceRoomAccessSet(room, c.role, bitsOf(AccessBit.READ)))
            val widen = {
                c.w.emit(
                    TAdmin,
                    RoomEventPayload.SpaceRoomAccessSet(room, c.role, bitsOf(AccessBit.READ, AccessBit.WRITE)),
                    listOf(narrowed)
                )
            }
            val narrow = {
                c.w.emit(
                    TOwner,
                    RoomEventPayload.SpaceRoomAccessSet(room, c.role, bitsOf(AccessBit.READ)),
                    listOf(initial)
                )
            }
            if (widenFirst) {
                widen(); narrow()
            } else {
                narrow(); widen()
            }

            assertEquals(
                mapOf((room to c.role) to setOf(AccessBit.READ)),
                c.fold().output.space?.access,
                "widenFirst=$widenFirst",
            )
        }
    }

    @Test
    fun spaceRoomSettingSet_archived_setsAndClearsRoomArchived() {
        val c = controlFixture()
        val room = RoomId(Uuid.random())
        c.w.emit(TAdmin, RoomEventPayload.SpaceRoomSettingSet(room, SettingKeys.ARCHIVED, "true"))
        assertEquals(setOf(room), c.fold().output.space?.roomArchived)

        c.w.emit(TAdmin, RoomEventPayload.SpaceRoomSettingSet(room, SettingKeys.ARCHIVED, null))
        assertEquals(emptySet(), c.fold().output.space?.roomArchived)
    }

    @Test
    fun spaceRoomSettingSet_otherKeyOrNonAdmin_isIgnored() {
        val c = controlFixture()
        val room = RoomId(Uuid.random())
        c.w.emit(TAdmin, RoomEventPayload.SpaceRoomSettingSet(room, SettingKeys.JOIN_POLICY, "open"))
        c.w.emit(TMember, RoomEventPayload.SpaceRoomSettingSet(room, SettingKeys.ARCHIVED, "true"))

        assertEquals(emptySet(), c.fold().output.space?.roomArchived)
    }

    @Test
    fun controlVocabulary_inTextChannelRoom_hasNoEffect() {
        val f = adminFixture()
        val room = RoomId(Uuid.random())
        f.w.emit(TAdmin, RoomEventPayload.SpaceMetadataSet(listOf(meta("name", "x")), emptyList()))
        f.w.emit(TAdmin, RoomEventPayload.SpaceRoomLink(room, RoomType.TEXT_CHANNEL))
        f.w.emit(TAdmin, RoomEventPayload.SpaceRoomAccessSet(room, RoleId(Uuid.random()), bitsOf(AccessBit.READ)))
        f.w.emit(TAdmin, RoomEventPayload.SpaceRoomSettingSet(room, SettingKeys.ARCHIVED, "true"))
        f.w.emit(TAdmin, RoomEventPayload.SpaceRoomMetadataSet(room, listOf(meta("name", "x")), emptyList()))
        val withEvents = f.w.fold(f.g, RoleId(Uuid.random()))

        assertNull(withEvents.output.space)
        assertEquals(adminFixture().let { it.w.fold(it.g) }.output.members.keys, withEvents.output.members.keys)
    }

    @Test
    fun roleCreated_byAdmin_addsRoleWithMetadata() {
        val c = controlFixture()
        val first = RoleId(Uuid.random())
        val second = RoleId(Uuid.random())
        c.w.emit(TAdmin, RoomEventPayload.RoleCreated(first, listOf(meta("name", "mods"), meta("color", "red"))))
        c.w.emit(TOwner, RoomEventPayload.RoleCreated(second, emptyList()))
        val space = c.fold().output.space

        assertEquals(listOf(first, second), space?.roles)
        assertEquals(mapOf(first to mapOf("name" to "mods", "color" to "red")), space?.roleMetadata)
    }

    @Test
    fun roleCreated_duplicateDefaultIdOrDeleted_isIgnored() {
        val c = controlFixture()
        val role = RoleId(Uuid.random())
        c.w.emit(TAdmin, RoomEventPayload.RoleCreated(role, listOf(meta("name", "a"))))
        c.w.emit(TAdmin, RoomEventPayload.RoleCreated(role, listOf(meta("name", "b"))))
        c.w.emit(TAdmin, RoomEventPayload.RoleCreated(c.role, listOf(meta("name", "default"))))
        val gone = RoleId(Uuid.random())
        c.w.emit(TAdmin, RoomEventPayload.RoleCreated(gone, emptyList()))
        c.w.emit(TAdmin, RoomEventPayload.RoleDeleted(gone))
        c.w.emit(TAdmin, RoomEventPayload.RoleCreated(gone, listOf(meta("name", "again"))))
        val space = c.fold().output.space

        assertEquals(listOf(role), space?.roles)
        assertEquals(mapOf(role to mapOf("name" to "a")), space?.roleMetadata)
    }

    @Test
    fun roleCreated_byNonAdminOrShapeInvalid_isIgnored() {
        val c = controlFixture()
        c.w.emit(TMember, RoomEventPayload.RoleCreated(RoleId(Uuid.random()), emptyList()))
        c.w.emit(TAdmin, RoomEventPayload.RoleCreated(RoleId(Uuid.random()), listOf(meta("k", "1"), meta("k", "2"))))

        assertEquals(emptyList(), c.fold().output.space?.roles)
    }

    @Test
    fun roleMetadataSet_liveOrDefaultRole_mergesDiff() {
        val c = controlFixture()
        val role = RoleId(Uuid.random())
        c.w.emit(TAdmin, RoomEventPayload.RoleCreated(role, listOf(meta("name", "a"), meta("color", "red"))))
        c.w.emit(TAdmin, RoomEventPayload.RoleMetadataSet(role, listOf(meta("name", "b"), meta("color", null))))
        c.w.emit(TAdmin, RoomEventPayload.RoleMetadataSet(c.role, listOf(meta("name", "everyone"))))

        assertEquals(
            mapOf(role to mapOf("name" to "b"), c.role to mapOf("name" to "everyone")),
            c.fold().output.space?.roleMetadata,
        )
    }

    @Test
    fun roleMetadataSet_unknownDeletedRoleOrNonAdmin_isIgnored() {
        val c = controlFixture()
        val role = RoleId(Uuid.random())
        val gone = RoleId(Uuid.random())
        c.w.emit(TAdmin, RoomEventPayload.RoleCreated(role, listOf(meta("name", "a"))))
        c.w.emit(TAdmin, RoomEventPayload.RoleCreated(gone, emptyList()))
        c.w.emit(TAdmin, RoomEventPayload.RoleDeleted(gone))
        c.w.emit(TAdmin, RoomEventPayload.RoleMetadataSet(RoleId(Uuid.random()), listOf(meta("name", "x"))))
        c.w.emit(TAdmin, RoomEventPayload.RoleMetadataSet(gone, listOf(meta("name", "x"))))
        c.w.emit(TMember, RoomEventPayload.RoleMetadataSet(role, listOf(meta("name", "x"))))

        assertEquals(mapOf(role to mapOf("name" to "a")), c.fold().output.space?.roleMetadata)
    }

    @Test
    fun roleAssign_activeMember_assigns() {
        val c = controlFixture()
        val role = c.createRole()
        c.w.emit(TAdmin, RoomEventPayload.RoleAssign(TMember, role))

        assertEquals(mapOf(TMember to setOf(role)), c.fold().output.space?.assignments)
    }

    @Test
    fun roleAssign_nonActiveTargetNonAdminOrDuplicate_isIgnoredOrIdempotent() {
        val c = controlFixture()
        val role = c.createRole()
        c.w.emit(TOwner, RoomEventPayload.MemberInvite(TOutsider))
        c.w.emit(TAdmin, RoomEventPayload.RoleAssign(TOutsider, role))
        c.w.emit(TAdmin, RoomEventPayload.RoleAssign(AccountId("t-never"), role))
        c.w.emit(TMember, RoomEventPayload.RoleAssign(TMember, role))
        assertEquals(emptyMap(), c.fold().output.space?.assignments)

        c.w.emit(TAdmin, RoomEventPayload.RoleAssign(TMember, role))
        c.w.emit(TAdmin, RoomEventPayload.RoleAssign(TMember, role))
        assertEquals(mapOf(TMember to setOf(role)), c.fold().output.space?.assignments)
    }

    @Test
    fun roleAssign_unknownDeletedOrDefaultRole_isIgnored() {
        val c = controlFixture()
        val gone = c.createRole()
        c.w.emit(TAdmin, RoomEventPayload.RoleDeleted(gone))
        c.w.emit(TAdmin, RoomEventPayload.RoleAssign(TMember, RoleId(Uuid.random())))
        c.w.emit(TAdmin, RoomEventPayload.RoleAssign(TMember, gone))
        c.w.emit(TAdmin, RoomEventPayload.RoleAssign(TMember, c.role))

        assertEquals(emptyMap(), c.fold().output.space?.assignments)
    }

    @Test
    fun roleUnassign_removesAssignmentAndLaterAssignRestoresIt() {
        val c = controlFixture()
        val role = c.createRole()
        c.w.emit(TAdmin, RoomEventPayload.RoleAssign(TMember, role))
        c.w.emit(TAdmin, RoomEventPayload.RoleUnassign(TMember, role))
        assertEquals(emptyMap(), c.fold().output.space?.assignments)

        c.w.emit(TAdmin, RoomEventPayload.RoleAssign(TMember, role))
        assertEquals(mapOf(TMember to setOf(role)), c.fold().output.space?.assignments)
    }

    @Test
    fun roleUnassign_byNonAdmin_isIgnored() {
        val c = controlFixture()
        val role = c.createRole()
        c.w.emit(TAdmin, RoomEventPayload.RoleAssign(TMember, role))
        c.w.emit(TMember, RoomEventPayload.RoleUnassign(TMember, role))

        assertEquals(mapOf(TMember to setOf(role)), c.fold().output.space?.assignments)
    }

    @Test
    fun roleAssign_concurrentWithUnassign_unassignWinsInBothOrders() {
        for (assignFirst in listOf(true, false)) {
            val c = controlFixture()
            val role = c.createRole()
            val base = c.w.last()
            val assign = { c.w.emit(TAdmin, RoomEventPayload.RoleAssign(TMember, role), listOf(base)) }
            val unassign = { c.w.emit(TOwner, RoomEventPayload.RoleUnassign(TMember, role), listOf(base)) }
            if (assignFirst) {
                assign(); unassign()
            } else {
                unassign(); assign()
            }

            assertEquals(emptyMap(), c.fold().output.space?.assignments, "assignFirst=$assignFirst")
        }
    }

    @Test
    fun roleAssign_afterObservingUnassign_lands() {
        val c = controlFixture()
        val role = c.createRole()
        c.w.emit(TAdmin, RoomEventPayload.RoleAssign(TMember, role))
        c.w.emit(TOwner, RoomEventPayload.RoleUnassign(TMember, role))
        c.w.emit(TAdmin, RoomEventPayload.RoleAssign(TMember, role))

        assertEquals(mapOf(TMember to setOf(role)), c.fold().output.space?.assignments)
    }

    @Test
    fun roleDeleted_dropsAssignmentsAccessAndMetadata() {
        val c = controlFixture()
        val role = c.createRole(meta("name", "mods"))
        val keep = c.createRole(meta("name", "keep"))
        val room = RoomId(Uuid.random())
        c.w.emit(TAdmin, RoomEventPayload.RoleAssign(TMember, role))
        c.w.emit(TAdmin, RoomEventPayload.RoleAssign(TMember, keep))
        c.w.emit(TAdmin, RoomEventPayload.SpaceRoomAccessSet(room, role, bitsOf(AccessBit.READ)))
        c.w.emit(TAdmin, RoomEventPayload.SpaceRoomAccessSet(room, keep, bitsOf(AccessBit.READ)))
        c.w.emit(TAdmin, RoomEventPayload.RoleDeleted(role))
        val space = c.fold().output.space

        assertEquals(listOf(keep), space?.roles)
        assertEquals(mapOf(TMember to setOf(keep)), space?.assignments)
        assertEquals(mapOf((room to keep) to setOf(AccessBit.READ)), space?.access)
        assertEquals(mapOf(keep to mapOf("name" to "keep")), space?.roleMetadata)
    }

    @Test
    fun roleDeleted_laterReferencesAreIgnored() {
        val c = controlFixture()
        val role = c.createRole()
        val room = RoomId(Uuid.random())
        c.w.emit(TAdmin, RoomEventPayload.RoleDeleted(role))
        c.w.emit(TAdmin, RoomEventPayload.RoleAssign(TMember, role))
        c.w.emit(TAdmin, RoomEventPayload.RoleMetadataSet(role, listOf(meta("name", "x"))))
        c.w.emit(TAdmin, RoomEventPayload.SpaceRoomAccessSet(room, role, bitsOf(AccessBit.READ)))
        c.w.emit(TAdmin, RoomEventPayload.RoleDeleted(role))
        val space = c.fold().output.space

        assertEquals(emptyList(), space?.roles)
        assertEquals(emptyMap(), space?.assignments)
        assertEquals(emptyMap(), space?.roleMetadata)
        assertEquals(emptyMap(), space?.access)
    }

    @Test
    fun roleDeleted_unknownDefaultOrByNonAdmin_isIgnored() {
        val c = controlFixture()
        val role = c.createRole()
        c.w.emit(TAdmin, RoomEventPayload.RoleDeleted(c.role))
        c.w.emit(TAdmin, RoomEventPayload.RoleDeleted(RoleId(Uuid.random())))
        c.w.emit(TMember, RoomEventPayload.RoleDeleted(role))

        assertEquals(listOf(role), c.fold().output.space?.roles)
    }

    @Test
    fun memberRemove_clearsAssignmentsAndRejoinStartsClean() {
        val c = controlFixture()
        val role = c.createRole()
        c.w.emit(TAdmin, RoomEventPayload.RoleAssign(TMember, role))
        c.w.emit(TAdmin, RoomEventPayload.MemberRemove(TMember, null))
        assertEquals(emptyMap(), c.fold().output.space?.assignments)

        c.w.emit(TAdmin, RoomEventPayload.MemberInvite(TMember))
        c.w.emit(TMember, RoomEventPayload.MemberJoin())
        assertEquals(RoomMemberStatus.ACTIVE, memberOf(c.fold(), TMember)?.status)
        assertEquals(emptyMap(), c.fold().output.space?.assignments)
    }

    @Test
    fun memberSelfLeave_clearsAssignments() {
        val c = controlFixture()
        val role = c.createRole()
        c.w.emit(TAdmin, RoomEventPayload.RoleAssign(TMember, role))
        c.w.emit(TMember, RoomEventPayload.MemberRemove(TMember, null))

        assertEquals(emptyMap(), c.fold().output.space?.assignments)
    }

    @Test
    fun memberBan_clearsAssignmentsAndUnbanRejoinStartsClean() {
        val c = controlFixture()
        val role = c.createRole()
        c.w.emit(TAdmin, RoomEventPayload.RoleAssign(TMember, role))
        c.w.emit(TAdmin, RoomEventPayload.MemberBan(TMember))
        assertEquals(emptyMap(), c.fold().output.space?.assignments)

        c.w.emit(TAdmin, RoomEventPayload.MemberUnban(TMember))
        c.w.emit(TAdmin, RoomEventPayload.MemberInvite(TMember))
        c.w.emit(TMember, RoomEventPayload.MemberJoin())
        assertEquals(emptyMap(), c.fold().output.space?.assignments)
    }

    @Test
    fun ownerHandover_clearsFormerOwnersAssignments() {
        val c = controlFixture()
        val role = c.createRole()
        c.w.emit(TOwner, RoomEventPayload.RoleAssign(TOwner, role))
        c.w.emit(TOwner, RoomEventPayload.MemberRemove(TOwner, TAdmin))

        assertEquals(emptyMap(), c.fold().output.space?.assignments)
    }

    @Test
    fun roleAssign_concurrentWithRemovalSortedAfterRejoin_isVoid() {
        val c = controlFixture()
        val role = c.createRole()
        val base = c.w.last()
        val removal = c.w.emit(TAdmin, RoomEventPayload.MemberRemove(TMember, null), listOf(base))
        val invite = c.w.emit(TAdmin, RoomEventPayload.MemberInvite(TMember), listOf(removal))
        c.w.emit(TMember, RoomEventPayload.MemberJoin(), listOf(invite))
        c.w.emit(TOwner, RoomEventPayload.RoleAssign(TMember, role), listOf(base))

        assertEquals(emptyMap(), c.fold().output.space?.assignments)
    }

    @Test
    fun spaceRoomAccessSet_liveCustomRole_setsAndEmptyRemovesEntry() {
        val c = controlFixture()
        val role = c.createRole()
        val room = RoomId(Uuid.random())
        c.w.emit(TAdmin, RoomEventPayload.SpaceRoomAccessSet(room, role, bitsOf(AccessBit.READ, AccessBit.PIN)))
        assertEquals(
            mapOf((room to role) to setOf(AccessBit.READ, AccessBit.PIN)),
            c.fold().output.space?.access,
        )

        c.w.emit(TAdmin, RoomEventPayload.SpaceRoomAccessSet(room, role, bitsOf()))
        assertEquals(emptyMap(), c.fold().output.space?.access)
    }

    @Test
    fun roleVocabulary_inTextChannelRoom_hasNoEffect() {
        val f = adminFixture()
        val role = RoleId(Uuid.random())
        f.w.emit(TAdmin, RoomEventPayload.RoleCreated(role, listOf(meta("name", "x"))))
        f.w.emit(TAdmin, RoomEventPayload.RoleMetadataSet(role, listOf(meta("name", "y"))))
        f.w.emit(TAdmin, RoomEventPayload.RoleAssign(TMember, role))
        f.w.emit(TAdmin, RoomEventPayload.RoleUnassign(TMember, role))
        f.w.emit(TAdmin, RoomEventPayload.RoleDeleted(role))
        val withEvents = f.w.fold(f.g, RoleId(Uuid.random()))

        assertNull(withEvents.output.space)
        assertEquals(adminFixture().let { it.w.fold(it.g) }.output.members.keys, withEvents.output.members.keys)
    }

    @Test
    fun space_ownerHandover_recordsFormerOwner() {
        val c = controlFixture()
        c.w.emit(TOwner, RoomEventPayload.MemberRemove(TOwner, TAdmin))
        val result = c.fold()

        assertEquals(TAdmin, result.output.ownerAccountId)
        assertEquals(setOf(TOwner), result.output.space?.formerOwners)
    }

    @Test
    fun space_handoverToNonMember_isIgnored() {
        val c = controlFixture()
        c.w.emit(TOwner, RoomEventPayload.MemberRemove(TOwner, TOutsider))
        val result = c.fold()

        assertEquals(TOwner, result.output.ownerAccountId)
        assertEquals(emptySet(), result.output.space?.formerOwners)
        assertNull(memberOf(result, TOutsider))
    }

    @Test
    fun space_invalidHandover_recordsNoFormerOwner() {
        val c = controlFixture()
        c.w.emit(TOwner, RoomEventPayload.MemberRemove(TOwner, TOutsider))
        c.w.emit(TOwner, RoomEventPayload.MemberRemove(TOwner, null))
        val result = c.fold()

        assertEquals(TOwner, result.output.ownerAccountId)
        assertEquals(emptySet(), result.output.space?.formerOwners)
    }
}

// ----------------------------------------------------------------------
// Fixtures and helpers
// ----------------------------------------------------------------------

/** A text-channel room whose owner granted admin to [TAdmin] and [TAdminB]; [TMember] is a plain member. */
private class Fixture(val w: WorldBuilder, val g: RoomGenesisInfo, val base: MessageId)

private fun adminFixture(
    settings: List<SettingEntry> = emptyList(),
    bans: List<AccountId> = emptyList(),
): Fixture {
    val w = WorldBuilder()
    val g = w.genesis(members = listOf(TAdmin, TAdminB, TMember), settings = settings, bans = bans)
    w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
    w.emit(TOwner, RoomEventPayload.AddAdmin(TAdminB))
    return Fixture(w, g, w.last())
}

/** A control room owned by [TOwner] where [TAdmin] is an admin and [TMember] a plain member, both joined by invitation. */
private class ControlFixture(val w: WorldBuilder, val g: RoomGenesisInfo, val role: RoleId) {
    fun fold(): RoomReplayResult = w.fold(g, role)

    /** Emits a `RoleCreated` by [TAdmin] for a fresh role and returns its id. */
    fun createRole(vararg entries: MetadataEntry): RoleId =
        RoleId(Uuid.random()).also { w.emit(TAdmin, RoomEventPayload.RoleCreated(it, entries.toList())) }
}

private fun controlFixture(): ControlFixture {
    val w = WorldBuilder()
    val g = w.genesis(members = listOf(TOwner), roomType = RoomType.SPACE_CONTROL)
    w.emit(TOwner, RoomEventPayload.MemberInvite(TAdmin))
    w.emit(TAdmin, RoomEventPayload.MemberJoin())
    w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
    w.emit(TOwner, RoomEventPayload.MemberInvite(TMember))
    w.emit(TMember, RoomEventPayload.MemberJoin())
    return ControlFixture(w, g, RoleId(Uuid.random()))
}

private fun removalVsReAdd(removalFirst: Boolean, alreadyRemoved: Boolean): FoldRoomMember? {
    val f = adminFixture()
    if (alreadyRemoved) f.w.emit(TOwner, RoomEventPayload.MemberRemove(TMember, null))
    val base = f.w.last()
    val removal = { f.w.emit(TAdmin, RoomEventPayload.MemberRemove(TMember, null), listOf(base)) }
    val reAdd = { f.w.emit(TAdminB, RoomEventPayload.MemberAdd(TMember), listOf(base)) }
    if (removalFirst) {
        removal(); reAdd()
    } else {
        reAdd(); removal()
    }
    return memberOf(f.w.fold(f.g), TMember)
}

private fun newMessageId(): MessageId = MessageId(Uuid.random())

private fun bitsOf(vararg bits: AccessBit): AccessBits = AccessBits.of(bits.toSet())

private fun defaultBitsSetting(vararg bits: AccessBit): SettingEntry =
    SettingEntry(SettingKeys.DEFAULT_BITS, bitsOf(*bits).toHex())

private fun setDefaultBits(vararg bits: AccessBit, cause: MessageId? = null): RoomEventPayload.SettingSet =
    RoomEventPayload.SettingSet(SettingKeys.DEFAULT_BITS, bitsOf(*bits).toHex(), cause = cause)

private fun meta(key: String, value: String?): MetadataEntry = MetadataEntry(key, value)

private fun mediaRef(): MediaRef = MediaRef(FileId("a".repeat(64)), "image/png", 10L, null)
