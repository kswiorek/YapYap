package org.yapyap.orchestrator.fold.room

import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.envelopes.RoomEventPayload
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.uuid.Uuid

/**
 * Deterministic core tests (§9): hand-built worlds with true transitive closures pin the
 * exact seal semantics the dynamics fuzzer only stresses — the handover matrix, the
 * sealed-add collateral, mutual destruction, re-add, and positional reopening.
 */
private val TOwner = AccountId("t-owner")
private val TAdmin = AccountId("t-admin")
private val TAdminB = AccountId("t-admin-b")
private val TMember = AccountId("t-member")
private val TOutsider = AccountId("t-outsider")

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
        nodes[id] = RoomFoldNode(id = id, authorAccountId = author, event = event, pin = pin)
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
        onWalk: (walkIndex: Int, result: RoomReplayResult) -> Unit = { _, _ -> },
    ): RoomReplayResult = roomFoldToFixpoint(order, nodes, closures(), genesis, {}, onWalk)
}

private fun WorldBuilder.genesis(
    author: AccountId = TOwner,
    members: List<AccountId> = emptyList(),
): RoomGenesisInfo {
    val id = emit(author, created(members), emptyList())
    return RoomGenesisInfo(id, author)
}

private fun memberOf(result: RoomReplayResult, account: AccountId): FoldRoomMember? =
    result.output.members[account]

class RoomFoldTest {

    @Test
    fun genesis_seeds_owner_and_members() {
        val w = WorldBuilder()
        val genesis = w.genesis(members = listOf(TAdmin, TMember))
        val result = w.fold(genesis)

        assertEquals(
            FoldRoomMember(TOwner, RoomMemberRole.OWNER, RoomMemberStatus.ACTIVE),
            memberOf(result, TOwner),
        )
        assertEquals(
            FoldRoomMember(TAdmin, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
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
            FoldRoomMember(TOutsider, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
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
            FoldRoomMember(TAdmin, RoomMemberRole.MEMBER, RoomMemberStatus.REMOVED, removal),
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
            FoldRoomMember(TOutsider, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
            memberOf(vouched, TOutsider),
        )
        assertEquals(
            FoldRoomMember(TAdmin, RoomMemberRole.MEMBER, RoomMemberStatus.REMOVED, removal),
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
            FoldRoomMember(TMember, RoomMemberRole.MEMBER, RoomMemberStatus.REMOVED, removal),
            memberOf(result, TMember),
            "forger stays removed",
        )
        assertEquals(
            FoldRoomMember(TAdmin, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
            memberOf(result, TAdmin),
            "honest admin loses admin too (repairable via the owner)",
        )
        assertEquals(
            FoldRoomMember(TOwner, RoomMemberRole.OWNER, RoomMemberStatus.ACTIVE),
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
            FoldRoomMember(TOwner, RoomMemberRole.OWNER, RoomMemberStatus.ACTIVE),
            memberOf(result, TOwner),
        )
        assertEquals(
            FoldRoomMember(TAdmin, RoomMemberRole.ADMIN, RoomMemberStatus.ACTIVE),
            memberOf(result, TAdmin),
            "owner-targeted forgery causes no collateral",
        )
        assertEquals(
            FoldRoomMember(TMember, RoomMemberRole.MEMBER, RoomMemberStatus.REMOVED, removal),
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
            FoldRoomMember(TAdmin, RoomMemberRole.OWNER, RoomMemberStatus.ACTIVE),
            memberOf(result, TAdmin),
        )
        assertEquals(
            FoldRoomMember(TOwner, RoomMemberRole.MEMBER, RoomMemberStatus.REMOVED, handover),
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
            FoldRoomMember(TMember, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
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
            FoldRoomMember(TOwner, RoomMemberRole.OWNER, RoomMemberStatus.ACTIVE),
            memberOf(result, TOwner),
            "owner stays without a valid successor",
        )
    }

    @Test
    fun handover_to_non_member_or_self_is_ignored() {
        val w = WorldBuilder()
        val g = w.genesis(members = listOf(TAdmin))
        w.emit(TOwner, RoomEventPayload.MemberRemove(TOwner, TOutsider))
        val noMember = w.fold(g)
        assertEquals(
            FoldRoomMember(TOwner, RoomMemberRole.OWNER, RoomMemberStatus.ACTIVE),
            memberOf(noMember, TOwner),
        )

        val w2 = WorldBuilder()
        val g2 = w2.genesis(members = listOf(TAdmin))
        w2.emit(TOwner, RoomEventPayload.MemberRemove(TOwner, TOwner))
        val selfSucc = w2.fold(g2)
        assertEquals(
            FoldRoomMember(TOwner, RoomMemberRole.OWNER, RoomMemberStatus.ACTIVE),
            memberOf(selfSucc, TOwner),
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
            FoldRoomMember(TMember, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
            memberOf(result, TMember),
        )

        val w2 = WorldBuilder()
        val g2 = w2.genesis(members = listOf(TMember))
        w2.emit(TMember, RoomEventPayload.MemberRemove(TMember, TOutsider))
        val selfLeave = w2.fold(g2)
        assertEquals(
            FoldRoomMember(TMember, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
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
            FoldRoomMember(TAdmin, RoomMemberRole.OWNER, RoomMemberStatus.ACTIVE),
            memberOf(result, TAdmin),
        )
        assertEquals(
            FoldRoomMember(TMember, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
            memberOf(result, TMember),
        )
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
            FoldRoomMember(TMember, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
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
            FoldRoomMember(TAdmin, RoomMemberRole.ADMIN, RoomMemberStatus.ACTIVE),
            memberOf(result, TAdmin),
        )
        assertEquals(
            FoldRoomMember(TOutsider, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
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
            FoldRoomMember(TMember, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
            memberOf(revokeWins, TMember),
        )

        val w2 = WorldBuilder()
        val g2 = w2.genesis(members = listOf(TMember))
        w2.emit(TOwner, RoomEventPayload.RemoveAdmin(TMember), prevIds = listOf(g2.nodeId))
        w2.emit(TOwner, RoomEventPayload.AddAdmin(TMember), prevIds = listOf(g2.nodeId))
        val grantWins = w2.fold(g2)
        assertEquals(
            FoldRoomMember(TMember, RoomMemberRole.ADMIN, RoomMemberStatus.ACTIVE),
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

        // removalNodeId differs by construction (random ids in two worlds), so compare without it.
        fun RoomReplayResult.shape() = output.members.mapValues { (_, m) -> m.copy(removalNodeId = null) }
        assertEquals(withoutPins.shape(), withPins.shape())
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

        assertEquals(withoutText.output, withText.output)
        assertEquals(withoutText.seals.keys, withText.seals.keys)
        assertEquals(
            FoldRoomMember(TOutsider, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
            memberOf(withText, TOutsider),
        )
    }
}
