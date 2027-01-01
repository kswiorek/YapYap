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
private val TRole = RoleId(Uuid.parse("00000000-0000-4000-8000-0000000000bb"))

private val ALL_BITS = setOf(AccessBit.READ, AccessBit.WRITE, AccessBit.REACT, AccessBit.PIN)
private val MEMBER_BITS = setOf(AccessBit.READ, AccessBit.WRITE, AccessBit.REACT)
private val OPEN_TO_JOIN = SettingEntry(SettingKeys.JOIN_POLICY, SettingKeys.JOIN_POLICY_OPEN)
private val CLOSE_TO_JOIN = RoomEventPayload.SettingSet(SettingKeys.JOIN_POLICY, SettingKeys.JOIN_POLICY_CLOSED)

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

/** The members without the node ids that differ between two worlds by construction (random ids). */
private fun shapeOf(result: RoomReplayResult): Map<AccountId, FoldRoomMember> =
    result.output.members.mapValues { (_, m) -> m.copy(removalNodeId = null, admission = null) }

/** The member without its admission, which the admission tests pin on their own through [admissionOf]. */
private fun memberOf(result: RoomReplayResult, account: AccountId): FoldRoomMember? =
    result.output.members[account]?.copy(admission = null)

private fun admissionOf(result: RoomReplayResult, account: AccountId): MemberAdmission? =
    result.output.members[account]?.admission

private fun created(members: List<AccountId>) =
    RoomEventPayload.RoomCreated(members, "room", RoomType.TEXT_CHANNEL, null)

class RoomFoldTest {

    @Test
    fun genesis_seeds_owner_and_members() {
        val w = world(members = listOf(TAdmin, TMember))
        val result = w.fold()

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
    fun admin_member_add_lands() {
        val w = world(members = listOf(TAdmin))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        w.emit(TAdmin, RoomEventPayload.MemberAdd(TOutsider))
        val result = w.fold()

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
        val w = world(members = listOf(TAdmin, TAdminB))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TAdminB))
        val add = w.emit(TAdmin, RoomEventPayload.MemberAdd(TOutsider), parents = listOf(w.genesisId))
        val removal = w.emit(TAdminB, RoomEventPayload.MemberRemove(TAdmin, null), parents = listOf(w.genesisId))
        assertEquals(listOf(w.genesisId), w.parentsOf(add))
        assertEquals(listOf(w.genesisId), w.parentsOf(removal))

        val result = w.fold()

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
        val w = world(members = listOf(TAdmin, TAdminB))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TAdminB))
        w.emit(TAdmin, RoomEventPayload.MemberAdd(TOutsider), parents = listOf(w.genesisId))
        val result = w.fold()
        // The removal references the full frontier, vouching the add.
        val removal = w.emit(TAdminB, RoomEventPayload.MemberRemove(TAdmin, null))

        val vouched = w.fold()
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
        val w = world(members = listOf(TAdmin, TMember))
        val grant = w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        // Forged counter-demotion, positionally before the honest removal and concurrent
        // with it (neither in the other's ancestry).
        w.emit(TMember, RoomEventPayload.RemoveAdmin(TAdmin), parents = listOf(w.genesisId))
        val removal = w.emit(
            TAdmin,
            RoomEventPayload.MemberRemove(TMember, null),
            parents = listOf(w.genesisId, grant),
        )
        var walks = 0
        val result = w.fold(onWalk = { _, _ -> walks++ })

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
        val w = world(members = listOf(TAdmin, TMember))
        val grantA = w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TMember))
        w.emit(TMember, RoomEventPayload.RemoveAdmin(TOwner), parents = listOf(w.genesisId, grantA))
        val removal = w.emit(
            TAdmin,
            RoomEventPayload.MemberRemove(TMember, null),
            parents = listOf(w.genesisId, grantA),
        )
        val result = w.fold()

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
        val w = world(members = listOf(TAdmin, TMember))
        val handover = w.emit(TOwner, RoomEventPayload.MemberRemove(TOwner, TAdmin))
        val result = w.fold()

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
        val w = world(members = listOf(TAdmin, TMember))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TMember), parents = listOf(w.genesisId))
        w.emit(TOwner, RoomEventPayload.MemberRemove(TOwner, TAdmin), parents = listOf(w.genesisId))
        val result = w.fold()

        assertEquals(
            row(TMember, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
            memberOf(result, TMember),
            "backdated grant sealed by the handover self-leave",
        )
        assertEquals(TAdmin, result.output.ownerAccountId)
    }

    @Test
    fun handover_to_non_member_makes_successor_active_owner() {
        val w = world(members = listOf(TAdmin))
        val handover = w.emit(TOwner, RoomEventPayload.MemberRemove(TOwner, TOutsider))
        val result = w.fold()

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
        val w = world(members = listOf(TAdmin))
        w.emit(TOwner, RoomEventPayload.MemberRemove(TAdmin, null))
        w.emit(TOwner, RoomEventPayload.MemberRemove(TOwner, TAdmin))
        val result = w.fold()

        assertEquals(TAdmin, result.output.ownerAccountId)
        assertEquals(RoomMemberStatus.ACTIVE, memberOf(result, TAdmin)?.status)
    }

    @Test
    fun handover_to_banned_successor_is_ignored() {
        val w = world(members = listOf(TAdmin), bans = listOf(TOutsider))
        w.emit(TOwner, RoomEventPayload.MemberRemove(TOwner, TOutsider))
        val result = w.fold()

        assertEquals(TOwner, result.output.ownerAccountId)
        assertEquals(RoomMemberStatus.BANNED, memberOf(result, TOutsider)?.status)
    }

    @Test
    fun handover_concurrentBanOfSuccessor_leavesOldOwner() {
        val w = world(members = listOf(TAdmin))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        val base = w.frontier()
        val ban = w.emit(TAdmin, RoomEventPayload.MemberBan(TOutsider), base)
        val handover = w.emit(TOwner, RoomEventPayload.MemberRemove(TOwner, TOutsider), base)

        for ((order, result) in w.foldBothOrders(ban, handover)) {
            assertEquals(TOwner, result.output.ownerAccountId, order)
            assertEquals(RoomMemberStatus.BANNED, memberOf(result, TOutsider)?.status, order)
        }
    }

    @Test
    fun handover_concurrentRemovalOfSuccessor_leavesOldOwner() {
        val w = world(members = listOf(TAdmin, TMember))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        val base = w.frontier()
        val handover = w.emit(TOwner, RoomEventPayload.MemberRemove(TOwner, TMember), base)
        val removal = w.emit(TAdmin, RoomEventPayload.MemberRemove(TMember, null), base)

        for ((order, result) in w.foldBothOrders(handover, removal)) {
            assertEquals(TOwner, result.output.ownerAccountId, order)
            assertEquals(RoomMemberStatus.REMOVED, memberOf(result, TMember)?.status, order)
        }
    }

    @Test
    fun competing_handovers_first_in_canonical_order_wins() {
        val w = world(members = listOf(TAdmin, TMember))
        val base = w.frontier()
        val toAdmin = w.emit(TOwner, RoomEventPayload.MemberRemove(TOwner, TAdmin), base)
        val toMember = w.emit(TOwner, RoomEventPayload.MemberRemove(TOwner, TMember), base)

        val (asEmitted, swapped) = w.foldBothOrders(toAdmin, toMember).map { it.second }

        for ((result, winner, loser) in listOf(Triple(asEmitted, TAdmin, TMember), Triple(swapped, TMember, TAdmin))) {
            assertEquals(winner, result.output.ownerAccountId)
            assertEquals(row(winner, RoomMemberRole.OWNER, RoomMemberStatus.ACTIVE), memberOf(result, winner))
            assertEquals(row(loser, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE), memberOf(result, loser))
        }
    }

    @Test
    fun genesis_admitsTheOwnerAndTheInitialMembersAtTheGenesisNode() {
        val w = world(members = listOf(TMember))
        val result = w.fold()

        val expected = MemberAdmission(w.genesisId, setOf(TOwner))
        assertEquals(expected, admissionOf(result, TOwner))
        assertEquals(expected, admissionOf(result, TMember))
    }

    @Test
    fun memberAdd_activeResult_isAdmittedByTheAddAuthor() {
        val w = world(members = listOf(TAdmin))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        val add = w.emit(TAdmin, RoomEventPayload.MemberAdd(TOutsider))
        val result = w.fold()

        assertEquals(MemberAdmission(add, setOf(TAdmin)), admissionOf(result, TOutsider))
    }

    @Test
    fun memberJoin_invitedByTwoAdmins_isAuthorisedByBothInviters() {
        val w = world(members = listOf(TAdmin))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        w.emit(TOwner, RoomEventPayload.MemberInvite(TOutsider))
        w.emit(TAdmin, RoomEventPayload.MemberInvite(TOutsider))
        val join = w.emit(TOutsider, RoomEventPayload.MemberJoin())
        val result = w.fold()

        assertEquals(MemberAdmission(join, setOf(TOwner, TAdmin)), admissionOf(result, TOutsider))
    }

    @Test
    fun memberJoin_invitedByANonAdmin_ignoresThatInviter() {
        val w = world(members = listOf(TMember))
        w.emit(TOwner, RoomEventPayload.MemberInvite(TOutsider))
        w.emit(TMember, RoomEventPayload.MemberInvite(TOutsider))
        val join = w.emit(TOutsider, RoomEventPayload.MemberJoin())
        val result = w.fold()

        assertEquals(MemberAdmission(join, setOf(TOwner)), admissionOf(result, TOutsider))
    }

    @Test
    fun memberJoin_openPolicy_isAuthorisedByTheOwner() {
        val w = world(
            settings = listOf(SettingEntry(SettingKeys.JOIN_POLICY, SettingKeys.JOIN_POLICY_OPEN)),
        )
        val join = w.emit(TOutsider, RoomEventPayload.MemberJoin())
        val result = w.fold()

        assertEquals(MemberAdmission(join, setOf(TOwner)), admissionOf(result, TOutsider))
    }

    @Test
    fun memberAdd_afterARemoval_replacesTheAdmission() {
        val w = world(members = listOf(TMember))
        w.emit(TOwner, RoomEventPayload.MemberRemove(TMember, null))
        val add = w.emit(TOwner, RoomEventPayload.MemberAdd(TMember))
        val result = w.fold()

        assertEquals(MemberAdmission(add, setOf(TOwner)), admissionOf(result, TMember))
    }

    @Test
    fun memberRemove_activeMember_clearsTheAdmission() {
        val w = world(members = listOf(TMember))
        w.emit(TOwner, RoomEventPayload.MemberRemove(TMember, null))
        val result = w.fold()

        assertNull(admissionOf(result, TMember))
    }

    @Test
    fun memberInvite_targetAlreadyActive_keepsTheAdmission() {
        val w = world(members = listOf(TMember))
        w.emit(TOwner, RoomEventPayload.MemberInvite(TMember))
        val result = w.fold()

        assertEquals(MemberAdmission(w.genesisId, setOf(TOwner)), admissionOf(result, TMember))
    }

    @Test
    fun memberJoin_afterAnInviteWasWithdrawnAndRenewed_isAuthorisedByTheRenewingInviterOnly() {
        val w = world(members = listOf(TAdmin))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        w.emit(TOwner, RoomEventPayload.MemberInvite(TOutsider))
        w.emit(TOwner, RoomEventPayload.MemberRemove(TOutsider, null))
        w.emit(TAdmin, RoomEventPayload.MemberInvite(TOutsider))
        val join = w.emit(TOutsider, RoomEventPayload.MemberJoin())
        val result = w.fold()

        assertEquals(MemberAdmission(join, setOf(TAdmin)), admissionOf(result, TOutsider))
    }

    @Test
    fun readded_member_starts_plain() {
        val w = world(members = listOf(TAdmin, TMember))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TMember))
        w.emit(TAdmin, RoomEventPayload.MemberRemove(TMember, null))
        w.emit(TAdmin, RoomEventPayload.MemberAdd(TMember))
        val result = w.fold()

        assertEquals(
            row(TMember, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
            memberOf(result, TMember),
            "admin never resurrects on MemberAdd",
        )
    }

    @Test
    fun demote_regrant_reopens_post_grant_acts() {
        val w = world(members = listOf(TAdmin, TMember))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        w.emit(TOwner, RoomEventPayload.RemoveAdmin(TAdmin))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        w.emit(TAdmin, RoomEventPayload.MemberAdd(TOutsider))
        val result = w.fold()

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
        val w = world(members = listOf(TMember))
        val base = w.frontier()
        val grant = w.emit(TOwner, RoomEventPayload.AddAdmin(TMember), base)
        val revoke = w.emit(TOwner, RoomEventPayload.RemoveAdmin(TMember), base)

        // Neither is in the other's ancestry: the canonical position decides.
        val (revokeLast, grantLast) = w.foldBothOrders(grant, revoke).map { it.second }

        assertEquals(row(TMember, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE), memberOf(revokeLast, TMember))
        assertEquals(row(TMember, RoomMemberRole.ADMIN, RoomMemberStatus.ACTIVE), memberOf(grantLast, TMember))
    }

    @Test
    fun replay_pinByAdmin_isValid() {
        val w = world(members = listOf(TAdmin))
        val ownerPin = w.emit(TOwner, null, pin = true)
        w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        val adminPin = w.emit(TAdmin, null, pin = true)
        val result = w.fold()

        assertEquals(setOf(ownerPin, adminPin), result.validPins)
    }

    @Test
    fun replay_pinByMember_isInvalid() {
        val w = world(members = listOf(TMember))
        w.emit(TMember, null, pin = true)
        w.emit(TOutsider, null, pin = true)
        val result = w.fold()

        assertEquals(emptySet(), result.validPins)
    }

    @Test
    fun replay_pinByRemovedMember_isInvalid() {
        val w = world(members = listOf(TAdmin))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        w.emit(TOwner, RoomEventPayload.MemberRemove(TAdmin, null))
        w.emit(TAdmin, null, pin = true)
        val result = w.fold()

        assertEquals(emptySet(), result.validPins)
    }

    @Test
    fun replay_pinByConcurrentlyDemotedAdmin_isInvalidOutsideDemotionAncestry() {
        val w = world(members = listOf(TAdmin))
        val grant = w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        w.emit(TOwner, RoomEventPayload.RemoveAdmin(TAdmin), parents = listOf(w.genesisId, grant))
        w.emit(TAdmin, null, parents = listOf(w.genesisId, grant), pin = true)
        val result = w.fold()

        assertEquals(emptySet(), result.validPins)
    }

    @Test
    fun replay_pinInsideDemotionAncestry_isValid() {
        val w = world(members = listOf(TAdmin))
        val grant = w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        val pin = w.emit(TAdmin, null, parents = listOf(w.genesisId, grant), pin = true)
        w.emit(TOwner, RoomEventPayload.RemoveAdmin(TAdmin), parents = listOf(w.genesisId, grant, pin))
        val result = w.fold()

        assertEquals(setOf(pin), result.validPins)
    }

    @Test
    fun replay_pinAfterRegrant_isValid() {
        val w = world(members = listOf(TAdmin))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        w.emit(TOwner, RoomEventPayload.RemoveAdmin(TAdmin))
        val regrant = w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        val pin = w.emit(TAdmin, null, parents = listOf(regrant), pin = true)
        val result = w.fold()

        assertEquals(setOf(pin), result.validPins)
    }

    @Test
    fun replay_pins_neverChangeMembersOwnerOrSeals() {
        val w = world(members = listOf(TAdmin, TMember))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        w.emit(TOwner, null, pin = true)
        w.emit(TMember, null, pin = true)
        w.emit(TAdmin, RoomEventPayload.MemberRemove(TMember, null))
        w.emit(TAdmin, null, pin = true)
        w.emit(TMember, null, pin = true)
        val withPins = w.fold()

        val v = world(members = listOf(TAdmin, TMember))
        v.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        v.emit(TAdmin, RoomEventPayload.MemberRemove(TMember, null))
        val withoutPins = v.fold()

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
        val w = world(members = listOf(TAdmin, TMember))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        w.emit(TMember, null)
        w.emit(TOutsider, null, parents = listOf(w.genesisId))
        w.emit(TAdmin, RoomEventPayload.MemberAdd(TOutsider))
        val withText = w.fold()

        val v = world(members = listOf(TAdmin, TMember))
        v.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        v.emit(TAdmin, RoomEventPayload.MemberAdd(TOutsider))
        val withoutText = v.fold()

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
        val w = world(author = TAdmin, members = listOf(TOwner, TMember), owner = TOwner, spaceId = TSpace)
        val result = w.fold()

        assertEquals(TOwner, result.output.ownerAccountId)
        assertEquals(row(TOwner, RoomMemberRole.OWNER, RoomMemberStatus.ACTIVE), memberOf(result, TOwner))
        assertEquals(row(TAdmin, RoomMemberRole.ADMIN, RoomMemberStatus.ACTIVE), memberOf(result, TAdmin))
        assertEquals(row(TMember, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE), memberOf(result, TMember))
    }

    @Test
    fun genesis_standaloneForeignOwner_authorOwns() {
        val w = world(author = TAdmin, members = listOf(TOwner, TMember), owner = TOwner)
        val result = w.fold()

        assertEquals(TAdmin, result.output.ownerAccountId)
        assertEquals(row(TOwner, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE), memberOf(result, TOwner))
    }

    @Test
    fun genesis_ownerOutsideInitialMembers_authorOwns() {
        val w = world(author = TAdmin, members = listOf(TMember), owner = TOwner, spaceId = TSpace)
        val result = w.fold()

        assertEquals(TAdmin, result.output.ownerAccountId)
        assertEquals(null, memberOf(result, TOwner))
    }

    @Test
    fun genesis_spaceControl_onlyAuthorIsMemberAndOwner() {
        val w = world(
            author = TAdmin,
            members = listOf(TOwner, TMember),
            owner = TOwner,
            roomType = RoomType.SPACE_CONTROL,
        )
        val result = w.fold()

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
        val w = world(members = listOf(TMember), bans = listOf(TOutsider, TOwner))
        val result = w.fold()

        assertEquals(row(TOutsider, RoomMemberRole.MEMBER, RoomMemberStatus.BANNED), memberOf(result, TOutsider))
        assertEquals(row(TOwner, RoomMemberRole.OWNER, RoomMemberStatus.ACTIVE), memberOf(result, TOwner))
    }

    @Test
    fun genesis_settings_seedDefaultBitsJoinPolicyAndArchived() {
        val w = world(
            members = listOf(TMember),
            settings = listOf(
                defaultBitsSetting(AccessBit.WRITE, AccessBit.PIN),
                SettingEntry(SettingKeys.JOIN_POLICY, SettingKeys.JOIN_POLICY_OPEN),
                SettingEntry(SettingKeys.ARCHIVED, SettingKeys.ARCHIVED_TRUE),
            ),
        )
        val result = w.fold()

        assertEquals(
            RoomSettings(setOf(AccessBit.WRITE, AccessBit.PIN), JoinPolicy.OPEN, true, null),
            result.output.settings,
        )
        assertEquals(setOf(AccessBit.READ), memberOf(result, TMember)?.accessBits)
        assertEquals(setOf(AccessBit.READ), memberOf(result, TOwner)?.accessBits)
    }

    @Test
    fun genesis_noSettings_standaloneDefaults() {
        val w = world(members = listOf(TMember))
        val result = w.fold()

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
        val w = textRoom()
        w.emit(TAdmin, RoomEventPayload.MemberInvite(TOutsider))
        val result = w.fold()

        assertEquals(row(TOutsider, RoomMemberRole.MEMBER, RoomMemberStatus.INVITED), memberOf(result, TOutsider))
    }

    @Test
    fun memberInvite_ofFormerMember_keepsRemovalNode() {
        val w = textRoom()
        val removal = w.emit(TAdmin, RoomEventPayload.MemberRemove(TMember, null))
        w.emit(TAdmin, RoomEventPayload.MemberInvite(TMember))

        assertEquals(
            row(TMember, RoomMemberRole.MEMBER, RoomMemberStatus.INVITED, removal),
            memberOf(w.fold(), TMember),
        )
    }

    @Test
    fun memberJoin_invited_becomesActive() {
        val w = textRoom()
        w.emit(TAdmin, RoomEventPayload.MemberInvite(TOutsider))
        w.emit(TOutsider, RoomEventPayload.MemberJoin())

        assertEquals(
            row(TOutsider, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
            memberOf(w.fold(), TOutsider),
        )
    }

    @Test
    fun memberJoin_openPolicyUninvited_becomesActive() {
        val w = textRoom(settings = listOf(SettingEntry(SettingKeys.JOIN_POLICY, SettingKeys.JOIN_POLICY_OPEN)))
        w.emit(TOutsider, RoomEventPayload.MemberJoin())

        assertEquals(
            row(TOutsider, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
            memberOf(w.fold(), TOutsider),
        )
    }

    @Test
    fun memberBan_activeAdmin_becomesBannedWithBoundaryRoleResetAndSeal() {
        val w = textRoom()
        val ban = w.emit(TOwner, RoomEventPayload.MemberBan(TAdmin))
        val result = w.fold()

        assertEquals(row(TAdmin, RoomMemberRole.MEMBER, RoomMemberStatus.BANNED, ban), memberOf(result, TAdmin))
        assertEquals(setOf(ban), result.seals[TAdmin])
    }

    @Test
    fun removal_isNotReplacedByTheAdminsOwnEarlierLeave() {
        val removals = listOf(
            RoomEventPayload.MemberRemove(TAdmin, null),
            RoomEventPayload.MemberBan(TAdmin),
            RoomEventPayload.RemoveAdmin(TAdmin),
        )
        for (removal in removals) {
            val w = textRoom()
            val base = w.frontier()
            val add = w.emit(TAdmin, RoomEventPayload.MemberAdd(TOutsider), base)
            w.emit(TAdmin, RoomEventPayload.MemberRemove(TAdmin, null), base + add)
            w.emit(TOwner, removal, base)

            assertNull(memberOf(w.fold(), TOutsider), removal.toString())
        }
    }

    @Test
    fun removeAdmin_ofAReappointedAdmin_sealsAgain() {
        val w = textRoom()
        w.emit(TOwner, RoomEventPayload.RemoveAdmin(TAdmin))
        w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
        val base = w.frontier()
        w.emit(TAdmin, RoomEventPayload.MemberAdd(TOutsider), base)
        w.emit(TOwner, RoomEventPayload.RemoveAdmin(TAdmin), base)

        assertNull(memberOf(w.fold(), TOutsider))
    }

    @Test
    fun memberBan_bannedAdminConcurrentAct_isVoidOnEitherSideOfTheBan() {
        val w = textRoom()
        val base = w.frontier()
        val add = w.emit(TAdmin, RoomEventPayload.MemberAdd(TOutsider), base)
        val ban = w.emit(TOwner, RoomEventPayload.MemberBan(TAdmin), base)

        for ((order, result) in w.foldBothOrders(add, ban)) assertNull(memberOf(result, TOutsider), order)
    }

    @Test
    fun memberBan_removedAccount_keepsOldRemovalNodeId() {
        val w = textRoom()
        val removal = w.emit(TAdmin, RoomEventPayload.MemberRemove(TMember, null))
        w.emit(TAdmin, RoomEventPayload.MemberBan(TMember))

        assertEquals(
            row(TMember, RoomMemberRole.MEMBER, RoomMemberStatus.BANNED, removal),
            memberOf(w.fold(), TMember),
        )
    }

    @Test
    fun memberBan_neverMember_isBannedWithNullRemovalNode() {
        val w = textRoom()
        w.emit(TAdmin, RoomEventPayload.MemberBan(TOutsider))

        assertEquals(
            row(TOutsider, RoomMemberRole.MEMBER, RoomMemberStatus.BANNED),
            memberOf(w.fold(), TOutsider),
        )
    }

    @Test
    fun memberUnban_bannedWithBoundary_becomesRemovedKeepingBoundary() {
        val w = textRoom()
        val ban = w.emit(TAdmin, RoomEventPayload.MemberBan(TMember))
        w.emit(TAdminB, RoomEventPayload.MemberUnban(TMember))

        assertEquals(
            row(TMember, RoomMemberRole.MEMBER, RoomMemberStatus.REMOVED, ban),
            memberOf(w.fold(), TMember),
        )
    }

    @Test
    fun memberUnban_bannedWithoutBoundary_dropsRow() {
        val w = textRoom(bans = listOf(TOutsider))
        w.emit(TAdmin, RoomEventPayload.MemberUnban(TOutsider))

        assertNull(memberOf(w.fold(), TOutsider))
    }

    @Test
    fun memberAdd_afterUnban_reactivates() {
        val w = textRoom()
        w.emit(TAdmin, RoomEventPayload.MemberBan(TMember))
        w.emit(TAdmin, RoomEventPayload.MemberUnban(TMember))
        w.emit(TAdmin, RoomEventPayload.MemberAdd(TMember))

        assertEquals(
            row(TMember, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
            memberOf(w.fold(), TMember),
        )
    }

    @Test
    fun memberRemove_invitedByAdminWithoutBoundary_dropsRow() {
        val w = textRoom()
        w.emit(TAdmin, RoomEventPayload.MemberInvite(TOutsider))
        w.emit(TAdmin, RoomEventPayload.MemberRemove(TOutsider, null))

        assertNull(memberOf(w.fold(), TOutsider))
    }

    @Test
    fun memberRemove_invitedByInviteeItself_dropsRow() {
        val w = textRoom()
        w.emit(TAdmin, RoomEventPayload.MemberInvite(TOutsider))
        w.emit(TOutsider, RoomEventPayload.MemberRemove(TOutsider, null))

        assertNull(memberOf(w.fold(), TOutsider))
    }

    @Test
    fun memberRemove_invitedFormerMember_restoresRemovedWithPriorBoundary() {
        val w = textRoom()
        val removal = w.emit(TAdmin, RoomEventPayload.MemberRemove(TMember, null))
        w.emit(TAdmin, RoomEventPayload.MemberInvite(TMember))
        w.emit(TAdmin, RoomEventPayload.MemberRemove(TMember, null))

        assertEquals(
            row(TMember, RoomMemberRole.MEMBER, RoomMemberStatus.REMOVED, removal),
            memberOf(w.fold(), TMember),
        )
    }

    @Test
    fun memberAdd_invitedAccount_becomesActive() {
        val w = textRoom()
        w.emit(TAdmin, RoomEventPayload.MemberInvite(TOutsider))
        w.emit(TAdmin, RoomEventPayload.MemberAdd(TOutsider))

        assertEquals(
            row(TOutsider, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
            memberOf(w.fold(), TOutsider),
        )
    }

    // ------------------------------------------------------------------
    // Events that change nothing: stored, but not authorised or not well formed
    // ------------------------------------------------------------------

    @Test
    fun membershipEvent_notAuthorisedOrMalformed_changesNothing() {
        val openWithBan = { textRoom(settings = listOf(OPEN_TO_JOIN), bans = listOf(TOutsider)) }
        val withBan = { textRoom(bans = listOf(TOutsider)) }
        val withInvite = { textRoom().also { it.emit(TAdmin, RoomEventPayload.MemberInvite(TOutsider)) } }
        val withRemoval = {
            textRoom().also {
                it.emit(TAdmin, RoomEventPayload.SetAccess(TMember, bitsOf(AccessBit.PIN)))
                it.emit(TAdmin, RoomEventPayload.MemberRemove(TMember, null))
            }
        }

        assertIgnored(
            listOf(
                Ignored("second genesis", TOwner, created(listOf(TOutsider))),
                Ignored("member add by a non-admin", TMember, RoomEventPayload.MemberAdd(TOutsider)),
                Ignored("member add of a banned account", TAdmin, RoomEventPayload.MemberAdd(TOutsider), withBan),
                Ignored("owner leaving without a successor", TOwner, RoomEventPayload.MemberRemove(TOwner, null)),
                Ignored("owner handing over to itself", TOwner, RoomEventPayload.MemberRemove(TOwner, TOwner)),
                Ignored(
                    "handover to a banned successor",
                    TOwner,
                    RoomEventPayload.MemberRemove(TOwner, TOutsider),
                    withBan,
                ),
                Ignored(
                    "removal by an admin carrying a successor",
                    TAdmin,
                    RoomEventPayload.MemberRemove(TMember, TAdmin),
                ),
                Ignored(
                    "self-leave of a non-owner carrying a successor",
                    TMember,
                    RoomEventPayload.MemberRemove(TMember, TOutsider),
                ),
                Ignored("invite by a non-admin", TMember, RoomEventPayload.MemberInvite(TOutsider)),
                Ignored("invite of an active member", TAdmin, RoomEventPayload.MemberInvite(TMember)),
                Ignored("invite of a banned account", TAdmin, RoomEventPayload.MemberInvite(TOutsider), withBan),
                Ignored("join of a closed room uninvited", TOutsider, RoomEventPayload.MemberJoin()),
                Ignored("join of an open room while banned", TOutsider, RoomEventPayload.MemberJoin(), openWithBan),
                Ignored("ban of the owner", TAdmin, RoomEventPayload.MemberBan(TOwner)),
                Ignored("ban by a non-admin", TMember, RoomEventPayload.MemberBan(TAdminB)),
                Ignored("unban of an account not banned", TAdmin, RoomEventPayload.MemberUnban(TMember), withBan),
                Ignored("unban by a non-admin", TMember, RoomEventPayload.MemberUnban(TOutsider), withBan),
                Ignored(
                    "access set by a non-admin",
                    TMember,
                    RoomEventPayload.SetAccess(TMember, bitsOf(AccessBit.PIN)),
                ),
                Ignored(
                    "access set for an invited account",
                    TAdmin,
                    RoomEventPayload.SetAccess(TOutsider, bitsOf(AccessBit.PIN)),
                    withInvite,
                ),
                Ignored(
                    "access set for a removed member",
                    TAdmin,
                    RoomEventPayload.SetAccess(TMember, bitsOf(AccessBit.PIN)),
                    withRemoval,
                ),
            ),
        )
    }

    @Test
    fun settingSet_unknownKeyOrByNonAdmin_changesNothing() = assertIgnored(
        listOf(
            Ignored("unknown key", TAdmin, RoomEventPayload.SettingSet("color", "red", cause = newMessageId())),
            Ignored("default bits by a non-admin", TMember, setDefaultBits()),
            Ignored("archive by a non-admin", TMember, RoomEventPayload.SettingSet(SettingKeys.ARCHIVED, "true")),
        ),
    )

    @Test
    fun controlVocabulary_inTextChannelRoom_changesNothing() {
        val room = RoomId(Uuid.random())
        val role = RoleId(Uuid.random())
        val w = textRoom()
        val before = w.fold(TRole).output
        assertNull(before.space)

        // One history, each event building on the earlier ones: in a control room every one of them would count.
        for (event in listOf(
            RoomEventPayload.SpaceMetadataSet(listOf(meta("name", "x")), emptyList()),
            RoomEventPayload.SpaceRoomLink(room, RoomType.TEXT_CHANNEL),
            access(room, AccessBit.READ),
            RoomEventPayload.SpaceRoomSettingSet(room, SettingKeys.ARCHIVED, "true"),
            RoomEventPayload.SpaceRoomMetadataSet(room, listOf(meta("name", "x")), emptyList()),
            RoomEventPayload.RoleCreated(role, listOf(meta("name", "x"))),
            RoomEventPayload.RoleMetadataSet(role, listOf(meta("name", "y"))),
            RoomEventPayload.RoleAssign(TMember, role),
            RoomEventPayload.RoleUnassign(TMember, role),
            RoomEventPayload.RoleDeleted(role),
        )) {
            w.emit(TAdmin, event)
            assertEquals(before, w.fold(TRole).output, "$event")
        }
    }

    @Test
    fun controlRoomEvent_notAuthorisedOrMalformed_changesNothing() {
        val room = RoomId(Uuid.random())
        val role = RoleId(Uuid.random())
        val gone = RoleId(Uuid.random())
        val withRole = {
            controlRoom().also {
                it.emit(TAdmin, RoomEventPayload.RoleCreated(role, listOf(meta("name", "a"))))
                it.emit(TAdmin, RoomEventPayload.RoleCreated(gone, emptyList()))
                it.emit(TAdmin, RoomEventPayload.RoleDeleted(gone))
            }
        }
        val withName = {
            controlRoom().also {
                it.emit(TAdmin, RoomEventPayload.SpaceMetadataSet(listOf(meta("name", "One")), emptyList()))
            }
        }
        val withAssignment = { withRole().also { it.emit(TAdmin, RoomEventPayload.RoleAssign(TMember, role)) } }
        val withInvite = { withRole().also { it.emit(TOwner, RoomEventPayload.MemberInvite(TOutsider)) } }

        fun ignored(name: String, author: AccountId, event: RoomEventPayload, world: () -> RoomWorld = withRole) =
            Ignored(name, author, event, world)

        fun metadata(vararg entries: MetadataEntry) = RoomEventPayload.SpaceMetadataSet(entries.toList(), emptyList())
        fun roomMetadata(vararg entries: MetadataEntry) =
            RoomEventPayload.SpaceRoomMetadataSet(room, entries.toList(), emptyList())

        assertIgnored(
            listOf(
                ignored("member add in a control room", TOwner, RoomEventPayload.MemberAdd(TOutsider)),
                ignored("handover to a non-member", TOwner, RoomEventPayload.MemberRemove(TOwner, TOutsider)),
                ignored("owner leaving without a successor", TOwner, RoomEventPayload.MemberRemove(TOwner, null)),
                ignored("metadata by a non-admin", TMember, metadata(meta("name", "Mine")), withName),
                ignored(
                    "metadata with a key twice",
                    TAdmin,
                    metadata(meta("name", "Two"), meta("topic", "a"), meta("topic", "b")),
                    withName,
                ),
                ignored(
                    "metadata with a bad key",
                    TAdmin,
                    metadata(meta("name", "Three"), meta("Bad Key", "x")),
                    withName,
                ),
                ignored("room metadata with a key twice", TAdmin, roomMetadata(meta("name", "a"), meta("name", "b"))),
                ignored("room metadata by a non-admin", TMember, roomMetadata(meta("name", "c"))),
                ignored(
                    "room link by a non-admin",
                    TMember,
                    RoomEventPayload.SpaceRoomLink(room, RoomType.TEXT_CHANNEL),
                ),
                ignored(
                    "room access for an unknown role",
                    TAdmin,
                    RoomEventPayload.SpaceRoomAccessSet(room, RoleId(Uuid.random()), bitsOf(AccessBit.READ)),
                ),
                ignored("room access by a non-admin", TMember, access(room, AccessBit.READ)),
                ignored(
                    "room setting of another key",
                    TAdmin,
                    RoomEventPayload.SpaceRoomSettingSet(room, SettingKeys.JOIN_POLICY, "open"),
                ),
                ignored(
                    "room setting by a non-admin",
                    TMember,
                    RoomEventPayload.SpaceRoomSettingSet(room, SettingKeys.ARCHIVED, "true"),
                ),
                ignored("role created twice", TAdmin, RoomEventPayload.RoleCreated(role, listOf(meta("name", "b")))),
                ignored(
                    "role created with the default role's id",
                    TAdmin,
                    RoomEventPayload.RoleCreated(TRole, listOf(meta("name", "default"))),
                ),
                ignored(
                    "deleted role created again",
                    TAdmin,
                    RoomEventPayload.RoleCreated(gone, listOf(meta("name", "x"))),
                ),
                ignored(
                    "role created by a non-admin",
                    TMember,
                    RoomEventPayload.RoleCreated(RoleId(Uuid.random()), emptyList()),
                ),
                ignored(
                    "role created with a key twice",
                    TAdmin,
                    RoomEventPayload.RoleCreated(RoleId(Uuid.random()), listOf(meta("k", "1"), meta("k", "2"))),
                ),
                ignored(
                    "metadata of an unknown role",
                    TAdmin,
                    RoomEventPayload.RoleMetadataSet(RoleId(Uuid.random()), listOf(meta("name", "x"))),
                ),
                ignored(
                    "metadata of a deleted role",
                    TAdmin,
                    RoomEventPayload.RoleMetadataSet(gone, listOf(meta("name", "x"))),
                ),
                ignored(
                    "role metadata by a non-admin",
                    TMember,
                    RoomEventPayload.RoleMetadataSet(role, listOf(meta("name", "x"))),
                ),
                ignored(
                    "assign to an invited account",
                    TAdmin,
                    RoomEventPayload.RoleAssign(TOutsider, role),
                    withInvite,
                ),
                ignored("assign to a never-member", TAdmin, RoomEventPayload.RoleAssign(AccountId("t-never"), role)),
                ignored("assign by a non-admin", TMember, RoomEventPayload.RoleAssign(TMember, role)),
                ignored(
                    "assign of an unknown role",
                    TAdmin,
                    RoomEventPayload.RoleAssign(TMember, RoleId(Uuid.random())),
                ),
                ignored("assign of a deleted role", TAdmin, RoomEventPayload.RoleAssign(TMember, gone)),
                ignored("assign of the default role", TAdmin, RoomEventPayload.RoleAssign(TMember, TRole)),
                ignored(
                    "unassign by a non-admin",
                    TMember,
                    RoomEventPayload.RoleUnassign(TMember, role),
                    withAssignment,
                ),
                ignored(
                    "access for a deleted role",
                    TAdmin,
                    RoomEventPayload.SpaceRoomAccessSet(room, gone, bitsOf(AccessBit.READ)),
                ),
                ignored("deleted role deleted again", TAdmin, RoomEventPayload.RoleDeleted(gone)),
                ignored("default role deleted", TAdmin, RoomEventPayload.RoleDeleted(TRole)),
                ignored("unknown role deleted", TAdmin, RoomEventPayload.RoleDeleted(RoleId(Uuid.random()))),
                ignored("role deleted by a non-admin", TMember, RoomEventPayload.RoleDeleted(role)),
            ),
            defaultRoleId = TRole,
        )
    }

    // ------------------------------------------------------------------
    // Access bits and settings
    // ------------------------------------------------------------------

    @Test
    fun setAccess_adminOnActiveMember_setsExtraBitsAndEffectiveBits() {
        val w = textRoom()
        w.emit(TAdmin, RoomEventPayload.SetAccess(TMember, bitsOf(AccessBit.PIN)))

        assertEquals(
            row(TMember, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE, extraBits = setOf(AccessBit.PIN)),
            memberOf(w.fold(), TMember),
        )
    }

    @Test
    fun setAccess_thenRemoval_clearsTheExtraBits() {
        val w = textRoom()
        w.emit(TAdmin, RoomEventPayload.SetAccess(TMember, bitsOf(AccessBit.PIN)))
        w.emit(TAdmin, RoomEventPayload.MemberRemove(TMember, null))

        assertEquals(emptySet(), memberOf(w.fold(), TMember)?.extraBits)
    }

    @Test
    fun setAccess_memberBitsAreReadUnionDefaultUnionExtra() {
        val w = textRoom(settings = listOf(defaultBitsSetting(AccessBit.PIN)))
        w.emit(TAdmin, RoomEventPayload.SetAccess(TMember, bitsOf(AccessBit.WRITE)))
        val member = memberOf(w.fold(), TMember)

        assertEquals(setOf(AccessBit.READ, AccessBit.PIN, AccessBit.WRITE), member?.accessBits)
        assertEquals(setOf(AccessBit.WRITE), member?.extraBits)
    }

    @Test
    fun setAccess_adminsAndOwnerHoldAllGrantableBitsRegardlessOfDefaultBits() {
        val w = textRoom(settings = listOf(defaultBitsSetting()))
        val result = w.fold()

        assertEquals(ALL_BITS, memberOf(result, TOwner)?.accessBits)
        assertEquals(ALL_BITS, memberOf(result, TAdmin)?.accessBits)
        assertEquals(setOf(AccessBit.READ), memberOf(result, TMember)?.accessBits)
    }

    @Test
    fun setAccess_removingExtraBit_clearsItAndRecordsBoundary() {
        val w = textRoom()
        w.emit(TAdmin, RoomEventPayload.SetAccess(TMember, bitsOf(AccessBit.PIN)))
        val revoke = w.emit(TAdmin, RoomEventPayload.SetAccess(TMember, bitsOf()))
        val result = w.fold()

        assertEquals(row(TMember, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE), memberOf(result, TMember))
        assertEquals(mapOf((TMember to AccessBit.PIN) to revoke), result.output.boundaries)
    }

    @Test
    fun settingSet_defaultBits_appliesHexOfAccessBits() {
        val w = textRoom()
        w.emit(TAdmin, setDefaultBits(AccessBit.WRITE, AccessBit.REACT, AccessBit.PIN))
        val result = w.fold()

        assertEquals(
            RoomSettings(setOf(AccessBit.WRITE, AccessBit.REACT, AccessBit.PIN), JoinPolicy.CLOSED, false, null),
            result.output.settings,
        )
        assertEquals(ALL_BITS, memberOf(result, TMember)?.accessBits)
    }

    @Test
    fun settingSet_defaultBitsWithReadBit_readIsNeverADefaultBit() {
        val w = textRoom()
        w.emit(TAdmin, setDefaultBits(AccessBit.READ, AccessBit.WRITE))

        assertEquals(setOf(AccessBit.WRITE), w.fold().output.settings.defaultBits)
    }

    @Test
    fun settingSet_unparseableDefaultBits_grantsNoDefaultBits() {
        for (junk in listOf("zz", "abc", null)) {
            val w = textRoom()
            w.emit(TAdmin, RoomEventPayload.SettingSet(SettingKeys.DEFAULT_BITS, junk))
            val result = w.fold()

            assertEquals(emptySet(), result.output.settings.defaultBits, "value $junk")
            assertEquals(setOf(AccessBit.READ), memberOf(result, TMember)?.accessBits, "value $junk")
        }
    }

    @Test
    fun settingSet_joinPolicy_openOpensAnythingElseCloses() {
        val w = textRoom()
        w.emit(TAdmin, RoomEventPayload.SettingSet(SettingKeys.JOIN_POLICY, SettingKeys.JOIN_POLICY_OPEN))
        assertEquals(JoinPolicy.OPEN, w.fold().output.settings.joinPolicy)

        w.emit(TAdmin, RoomEventPayload.SettingSet(SettingKeys.JOIN_POLICY, "nonsense"))
        assertEquals(JoinPolicy.CLOSED, w.fold().output.settings.joinPolicy)
    }

    @Test
    fun settingSet_archived_nullIsNotArchivedAnyValueArchives() {
        val w = textRoom()
        w.emit(TAdmin, RoomEventPayload.SettingSet(SettingKeys.ARCHIVED, "whatever"))
        assertTrue(w.fold().output.settings.archived)

        w.emit(TAdmin, RoomEventPayload.SettingSet(SettingKeys.ARCHIVED, null))
        assertEquals(false, w.fold().output.settings.archived)
    }

    @Test
    fun settingSet_archiveInOrdinaryRoom_removesGrantableBitsFromEveryoneAndRecordsBoundaries() {
        val w = textRoom()
        val archive = w.emit(TAdmin, RoomEventPayload.SettingSet(SettingKeys.ARCHIVED, "true"))
        val result = w.fold()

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
        val w = textRoom()
        w.emit(TAdmin, RoomEventPayload.SettingSet(SettingKeys.ARCHIVED, "true"))
        w.emit(TAdmin, RoomEventPayload.SettingSet(SettingKeys.ARCHIVED, null))
        val result = w.fold()

        assertEquals(ALL_BITS, memberOf(result, TOwner)?.accessBits)
        assertEquals(MEMBER_BITS, memberOf(result, TMember)?.accessBits)
        assertEquals(emptyMap(), result.output.boundaries)
    }

    @Test
    fun settingSet_archiveInSpaceControlRoom_isOwnerOnlyAndMasksNothing() {
        val w = controlRoom()
        w.emit(TAdmin, RoomEventPayload.SettingSet(SettingKeys.ARCHIVED, "true"))
        assertEquals(false, w.fold(TRole).output.settings.archived)

        w.emit(TOwner, RoomEventPayload.SettingSet(SettingKeys.ARCHIVED, "true"))
        val result = w.fold(TRole)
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
        val w = textRoom()
        val narrow = w.emit(TAdmin, setDefaultBits(AccessBit.WRITE))
        val result = w.fold()

        assertEquals(mapOf((TMember to AccessBit.REACT) to narrow), result.output.boundaries)
    }

    @Test
    fun boundaries_regrant_clearsTheBoundary() {
        val w = textRoom()
        w.emit(TAdmin, setDefaultBits(AccessBit.WRITE))
        w.emit(TAdmin, setDefaultBits(AccessBit.WRITE, AccessBit.REACT))

        assertEquals(emptyMap(), w.fold().output.boundaries)
    }

    @Test
    fun boundaries_removalAndBan_recordNodeForNonReadBitsOnly() {
        val w = textRoom()
        val removal = w.emit(TAdmin, RoomEventPayload.MemberRemove(TMember, null))
        val ban = w.emit(TAdmin, RoomEventPayload.MemberBan(TAdminB))
        val result = w.fold()

        assertEquals(removal, result.output.boundaries[TMember to AccessBit.WRITE])
        assertEquals(removal, result.output.boundaries[TMember to AccessBit.REACT])
        assertEquals(ban, result.output.boundaries[TAdminB to AccessBit.PIN])
        assertTrue(result.output.boundaries.keys.none { it.second == AccessBit.READ })
    }

    @Test
    fun boundaries_reAddAfterRemoval_clearsBoundaries() {
        val w = textRoom()
        w.emit(TAdmin, RoomEventPayload.MemberRemove(TMember, null))
        w.emit(TAdmin, RoomEventPayload.MemberAdd(TMember))

        assertEquals(emptyMap(), w.fold().output.boundaries)
    }

    // ------------------------------------------------------------------
    // Pins
    // ------------------------------------------------------------------

    @Test
    fun pin_memberWithPinViaSetAccess_isValid() {
        val w = textRoom()
        w.emit(TAdmin, RoomEventPayload.SetAccess(TMember, bitsOf(AccessBit.PIN)))
        val pin = w.emit(TMember, null, pin = true)

        assertEquals(setOf(pin), w.fold().validPins)
    }

    @Test
    fun pin_memberWithPinViaDefaultBits_isValid() {
        val w = textRoom(settings = listOf(defaultBitsSetting(AccessBit.WRITE, AccessBit.PIN)))
        val pin = w.emit(TMember, null, pin = true)

        assertEquals(setOf(pin), w.fold().validPins)
    }

    @Test
    fun pin_afterPinBitRevoked_isInvalid() {
        val w = textRoom()
        w.emit(TAdmin, RoomEventPayload.SetAccess(TMember, bitsOf(AccessBit.PIN)))
        w.emit(TAdmin, RoomEventPayload.SetAccess(TMember, bitsOf()))
        w.emit(TMember, null, pin = true)

        assertEquals(emptySet(), w.fold().validPins)
    }

    @Test
    fun pin_adminInArchivedRoom_isInvalidButEarlierPinStands() {
        val w = textRoom()
        val before = w.emit(TAdmin, null, pin = true)
        w.emit(TAdmin, RoomEventPayload.SettingSet(SettingKeys.ARCHIVED, "true"))
        w.emit(TAdmin, null, pin = true)
        w.emit(TOwner, null, pin = true)

        assertEquals(setOf(before), w.fold().validPins)
    }

    // ------------------------------------------------------------------
    // Causes
    // ------------------------------------------------------------------

    @Test
    fun cause_memberEventsAndSettingSet_carryTheEventsCause() {
        val w = textRoom()
        val inviteCause = newMessageId()
        val accessCause = newMessageId()
        val settingCause = newMessageId()
        w.emit(TAdmin, RoomEventPayload.MemberInvite(TOutsider, cause = inviteCause))
        w.emit(TAdmin, RoomEventPayload.SetAccess(TMember, bitsOf(AccessBit.PIN), cause = accessCause))
        w.emit(TAdmin, setDefaultBits(AccessBit.WRITE, cause = settingCause))
        val result = w.fold()

        assertEquals(inviteCause, memberOf(result, TOutsider)?.cause)
        assertEquals(accessCause, memberOf(result, TMember)?.cause)
        assertEquals(settingCause, result.output.settings.cause)
    }

    @Test
    fun cause_settingSetThatChangesNothing_keepsEarlierCause() {
        val w = textRoom()
        val first = newMessageId()
        w.emit(TAdmin, setDefaultBits(AccessBit.WRITE, cause = first))
        w.emit(TAdmin, setDefaultBits(AccessBit.WRITE, cause = newMessageId()))

        assertEquals(first, w.fold().output.settings.cause)
    }

    // ------------------------------------------------------------------
    // Concurrency rule: narrowing beats widening
    // ------------------------------------------------------------------

    @Test
    fun concurrency_removalVersusReAdd_targetStaysRemovedInEveryOrder() {
        for (alreadyRemoved in listOf(false, true)) {
            val w = textRoom()
            if (alreadyRemoved) w.emit(TOwner, RoomEventPayload.MemberRemove(TMember, null))
            val base = w.frontier()
            val removal = w.emit(TAdmin, RoomEventPayload.MemberRemove(TMember, null), base)
            val reAdd = w.emit(TAdminB, RoomEventPayload.MemberAdd(TMember), base)

            for ((order, result) in w.foldBothOrders(removal, reAdd)) {
                assertEquals(
                    RoomMemberStatus.REMOVED,
                    memberOf(result, TMember)?.status,
                    "alreadyRemoved=$alreadyRemoved $order",
                )
            }
        }
    }

    @Test
    fun concurrency_banVersusInvite_targetIsNotInvited() {
        val w = textRoom()
        val base = w.frontier()
        val ban = w.emit(TAdmin, RoomEventPayload.MemberBan(TOutsider), base)
        val invite = w.emit(TAdminB, RoomEventPayload.MemberInvite(TOutsider), base)

        for ((order, result) in w.foldBothOrders(ban, invite)) {
            assertEquals(RoomMemberStatus.BANNED, memberOf(result, TOutsider)?.status, order)
        }
    }

    @Test
    fun concurrency_banVersusUnban_staysBanned() {
        val w = textRoom()
        w.emit(TOwner, RoomEventPayload.MemberBan(TMember))
        val base = w.frontier()
        val unban = w.emit(TAdminB, RoomEventPayload.MemberUnban(TMember), base)
        val ban = w.emit(TAdmin, RoomEventPayload.MemberBan(TMember), base)

        for ((order, result) in w.foldBothOrders(unban, ban)) {
            assertEquals(RoomMemberStatus.BANNED, memberOf(result, TMember)?.status, order)
        }
    }

    @Test
    fun concurrency_joinVersusWithdrawalOfItsInvite_joinIsVoid() {
        val w = textRoom()
        w.emit(TAdmin, RoomEventPayload.MemberInvite(TOutsider))
        val base = w.frontier()
        val join = w.emit(TOutsider, RoomEventPayload.MemberJoin(), base)
        val withdraw = w.emit(TAdmin, RoomEventPayload.MemberRemove(TOutsider, null), base)

        for ((order, result) in w.foldBothOrders(join, withdraw)) assertNull(memberOf(result, TOutsider), order)
    }

    @Test
    fun concurrency_openPolicyJoinVersusClose_joinIsVoid() {
        val w = textRoom(settings = listOf(OPEN_TO_JOIN))
        val base = w.frontier()
        val join = w.emit(TOutsider, RoomEventPayload.MemberJoin(), base)
        val close = w.emit(TAdmin, CLOSE_TO_JOIN, base)

        for ((order, result) in w.foldBothOrders(join, close)) {
            assertNull(memberOf(result, TOutsider), order)
            assertEquals(JoinPolicy.CLOSED, result.output.settings.joinPolicy, order)
        }
    }

    @Test
    fun concurrency_inviteBackedJoinVersusPolicyClose_joinStands() {
        val w = textRoom(settings = listOf(OPEN_TO_JOIN))
        w.emit(TAdmin, RoomEventPayload.MemberInvite(TOutsider))
        val base = w.frontier()
        val join = w.emit(TOutsider, RoomEventPayload.MemberJoin(), base)
        val close = w.emit(TAdmin, CLOSE_TO_JOIN, base)

        for ((order, result) in w.foldBothOrders(join, close)) {
            assertEquals(RoomMemberStatus.ACTIVE, memberOf(result, TOutsider)?.status, order)
        }
    }

    @Test
    fun concurrency_defaultBitsDiffs_eachAdminOnlyTouchesItsOwnBit() {
        val w = textRoom()
        val base = w.frontier()
        val widen = w.emit(TAdmin, setDefaultBits(AccessBit.WRITE, AccessBit.REACT, AccessBit.PIN), base)
        val narrow = w.emit(TAdminB, setDefaultBits(AccessBit.WRITE), base)

        for ((order, result) in w.foldBothOrders(widen, narrow)) {
            assertEquals(setOf(AccessBit.WRITE, AccessBit.PIN), result.output.settings.defaultBits, order)
        }
    }

    @Test
    fun concurrency_extraBitDiffs_eachAdminOnlyTouchesItsOwnBit() {
        val w = textRoom()
        w.emit(TAdmin, RoomEventPayload.SetAccess(TMember, bitsOf(AccessBit.WRITE, AccessBit.REACT)))
        val base = w.frontier()
        val widen = w.emit(
            TAdmin,
            RoomEventPayload.SetAccess(TMember, bitsOf(AccessBit.WRITE, AccessBit.REACT, AccessBit.PIN)),
            base,
        )
        val narrow = w.emit(TAdminB, RoomEventPayload.SetAccess(TMember, bitsOf(AccessBit.WRITE)), base)

        for ((order, result) in w.foldBothOrders(widen, narrow)) {
            val member = memberOf(result, TMember)
            assertEquals(setOf(AccessBit.WRITE, AccessBit.PIN), member?.extraBits, order)
            assertEquals(ALL_BITS, member?.accessBits, order)
        }
    }

    @Test
    fun concurrency_defaultBitWideningVersusNarrowing_narrowingWinsInEveryOrder() {
        val w = textRoom()
        val base = w.frontier()
        val narrowed = w.emit(TAdmin, setDefaultBits(AccessBit.WRITE))
        val widen = w.emit(TAdmin, setDefaultBits(AccessBit.WRITE, AccessBit.REACT), base + narrowed)
        val narrow = w.emit(TAdminB, setDefaultBits(AccessBit.WRITE), base)

        for ((order, result) in w.foldBothOrders(widen, narrow)) {
            assertEquals(setOf(AccessBit.WRITE), result.output.settings.defaultBits, order)
        }
    }

    @Test
    fun concurrency_staleAdminRestatingOldValue_doesNotUndoNewerChange() {
        val w = textRoom()
        val base = w.frontier()
        val change = w.emit(TAdmin, setDefaultBits(AccessBit.WRITE), base)
        val stale = w.emit(TAdminB, setDefaultBits(AccessBit.WRITE, AccessBit.REACT), base)

        for ((order, result) in w.foldBothOrders(change, stale)) {
            assertEquals(setOf(AccessBit.WRITE), result.output.settings.defaultBits, order)
        }
    }

    @Test
    fun concurrency_narrowingBySealedAuthor_voidsNothing() {
        // TAdmin's concurrent removal of TMember is sorted before the demotion that seals TAdmin; once the
        // seal is carried the removal is void, so TAdminB's concurrent re-add must stand.
        val w = textRoom()
        w.emit(TOwner, RoomEventPayload.MemberRemove(TMember, null))
        val base = w.frontier()
        w.emit(TAdmin, RoomEventPayload.MemberRemove(TMember, null), base)
        w.emit(TOwner, RoomEventPayload.RemoveAdmin(TAdmin), base)
        w.emit(TAdminB, RoomEventPayload.MemberAdd(TMember), base)

        assertEquals(
            row(TMember, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
            memberOf(w.fold(), TMember),
        )
    }

    // ------------------------------------------------------------------
    // Control vocabulary (SPACE_CONTROL rooms)
    // ------------------------------------------------------------------

    @Test
    fun space_isNullForOrdinaryRoomsAndEmptyForControlRooms() {
        assertNull(textRoom().fold().output.space)

        val space = controlRoom().fold(TRole).output.space
        assertNotNull(space)
        assertEquals(emptyMap(), space.metadata)
        assertEquals(emptyMap(), space.links)
        assertEquals(emptyMap(), space.access)
        assertEquals(emptySet(), space.roomArchived)
        assertEquals(emptySet(), space.formerOwners)
    }

    @Test
    fun effectiveBits_controlRoom_giveOwnerAdminAndMemberOnlyRead() {
        val result = controlRoom().fold(TRole)

        assertEquals(setOf(AccessBit.READ), memberOf(result, TOwner)?.accessBits)
        assertEquals(setOf(AccessBit.READ), memberOf(result, TAdmin)?.accessBits)
        assertEquals(setOf(AccessBit.READ), memberOf(result, TMember)?.accessBits)
    }

    @Test
    fun spaceMetadataSet_perKeyLastWriterWins() {
        val w = controlRoom()
        w.emit(
            TAdmin,
            RoomEventPayload.SpaceMetadataSet(listOf(meta("name", "One"), meta("topic", "t")), emptyList())
        )
        w.emit(TOwner, RoomEventPayload.SpaceMetadataSet(listOf(meta("name", "Two")), emptyList()))

        assertEquals(mapOf("name" to "Two", "topic" to "t"), w.fold(TRole).output.space?.metadata)
    }

    @Test
    fun spaceMetadataSet_nullValue_deletesKey() {
        val w = controlRoom()
        w.emit(
            TAdmin,
            RoomEventPayload.SpaceMetadataSet(listOf(meta("name", "One"), meta("topic", "t")), emptyList())
        )
        w.emit(TAdmin, RoomEventPayload.SpaceMetadataSet(listOf(meta("topic", null)), emptyList()))

        assertEquals(mapOf("name" to "One"), w.fold(TRole).output.space?.metadata)
    }

    @Test
    fun spaceMetadataSet_media_setsAndNullRemoves() {
        val w = controlRoom()
        w.emit(TAdmin, RoomEventPayload.SpaceMetadataSet(emptyList(), listOf(MediaEntry("avatar", mediaRef()))))
        assertEquals(mapOf("avatar" to mediaRef()), w.fold(TRole).output.space?.media)

        w.emit(TAdmin, RoomEventPayload.SpaceMetadataSet(emptyList(), listOf(MediaEntry("avatar", null))))
        assertEquals(emptyMap(), w.fold(TRole).output.space?.media)
    }

    @Test
    fun spaceRoomMetadataSet_perKeyLastWriterWinsAndEmptyRoomDisappears() {
        val w = controlRoom()
        val room = RoomId(Uuid.random())
        w.emit(
            TAdmin,
            RoomEventPayload.SpaceRoomMetadataSet(room, listOf(meta("name", "One"), meta("topic", "t")), emptyList())
        )
        w.emit(TAdmin, RoomEventPayload.SpaceRoomMetadataSet(room, listOf(meta("name", "Two")), emptyList()))
        assertEquals(mapOf(room to mapOf("name" to "Two", "topic" to "t")), w.fold(TRole).output.space?.roomMetadata)

        w.emit(
            TAdmin,
            RoomEventPayload.SpaceRoomMetadataSet(room, listOf(meta("name", null), meta("topic", null)), emptyList())
        )
        assertEquals(emptyMap(), w.fold(TRole).output.space?.roomMetadata)
    }

    @Test
    fun spaceRoomLink_isPermanentAndRejectsControlTypes() {
        val w = controlRoom()
        val room = RoomId(Uuid.random())
        val global = RoomId(Uuid.random())
        val control = RoomId(Uuid.random())
        w.emit(TAdmin, RoomEventPayload.SpaceRoomLink(room, RoomType.TEXT_CHANNEL))
        w.emit(TAdmin, RoomEventPayload.SpaceRoomLink(room, RoomType.VOICE_CHANNEL))
        w.emit(TAdmin, RoomEventPayload.SpaceRoomLink(global, RoomType.GLOBAL_CONTROL))
        w.emit(TAdmin, RoomEventPayload.SpaceRoomLink(control, RoomType.SPACE_CONTROL))

        assertEquals(mapOf(room to RoomType.TEXT_CHANNEL), w.fold(TRole).output.space?.links)
    }

    @Test
    fun spaceRoomAccessSet_defaultRole_setsAndEmptyRemovesEntry() {
        val w = controlRoom()
        val room = RoomId(Uuid.random())
        w.emit(TAdmin, RoomEventPayload.SpaceRoomAccessSet(room, TRole, bitsOf(AccessBit.READ, AccessBit.WRITE)))
        assertEquals(
            mapOf((room to TRole) to setOf(AccessBit.READ, AccessBit.WRITE)),
            w.fold(TRole).output.space?.access,
        )

        w.emit(TAdmin, RoomEventPayload.SpaceRoomAccessSet(room, TRole, bitsOf()))
        assertEquals(emptyMap(), w.fold(TRole).output.space?.access)
    }

    @Test
    fun spaceRoomAccessSet_controlRoomFoldedWithoutADefaultRole_isIgnored() {
        val w = controlRoom()
        w.emit(TAdmin, RoomEventPayload.SpaceRoomAccessSet(RoomId(Uuid.random()), TRole, bitsOf(AccessBit.READ)))

        assertEquals(1, w.fold(TRole).output.space?.access?.size)
        assertEquals(emptyMap(), w.fold().output.space?.access)
    }

    @Test
    fun spaceRoomAccessSet_concurrentDiffsOnDifferentBits_mergePerBit() {
        val w = controlRoom()
        val room = RoomId(Uuid.random())
        w.emit(TAdmin, access(room, AccessBit.READ, AccessBit.WRITE))
        val base = w.frontier()
        val widen = w.emit(TAdmin, access(room, AccessBit.READ, AccessBit.WRITE, AccessBit.REACT), base)
        val narrow = w.emit(TOwner, access(room, AccessBit.READ), base)

        for ((order, result) in w.foldBothOrders(widen, narrow, TRole)) {
            assertEquals(
                mapOf((room to TRole) to setOf(AccessBit.READ, AccessBit.REACT)),
                result.output.space?.access,
                order,
            )
        }
    }

    @Test
    fun spaceRoomAccessSet_concurrentWideningOfNarrowedBit_narrowingWins() {
        val w = controlRoom()
        val room = RoomId(Uuid.random())
        w.emit(TAdmin, access(room, AccessBit.READ, AccessBit.WRITE))
        val initial = w.frontier()
        w.emit(TAdmin, access(room, AccessBit.READ))
        val narrowed = w.frontier()
        val widen = w.emit(TAdmin, access(room, AccessBit.READ, AccessBit.WRITE), narrowed)
        val narrow = w.emit(TOwner, access(room, AccessBit.READ), initial)

        for ((order, result) in w.foldBothOrders(widen, narrow, TRole)) {
            assertEquals(mapOf((room to TRole) to setOf(AccessBit.READ)), result.output.space?.access, order)
        }
    }

    @Test
    fun spaceRoomSettingSet_archived_setsAndClearsRoomArchived() {
        val w = controlRoom()
        val room = RoomId(Uuid.random())
        w.emit(TAdmin, RoomEventPayload.SpaceRoomSettingSet(room, SettingKeys.ARCHIVED, "true"))
        assertEquals(setOf(room), w.fold(TRole).output.space?.roomArchived)

        w.emit(TAdmin, RoomEventPayload.SpaceRoomSettingSet(room, SettingKeys.ARCHIVED, null))
        assertEquals(emptySet(), w.fold(TRole).output.space?.roomArchived)
    }

    @Test
    fun roleCreated_byAdmin_addsRoleWithMetadata() {
        val w = controlRoom()
        val first = RoleId(Uuid.random())
        val second = RoleId(Uuid.random())
        w.emit(TAdmin, RoomEventPayload.RoleCreated(first, listOf(meta("name", "mods"), meta("color", "red"))))
        w.emit(TOwner, RoomEventPayload.RoleCreated(second, emptyList()))
        val space = w.fold(TRole).output.space

        assertEquals(listOf(first, second), space?.roles)
        assertEquals(mapOf(first to mapOf("name" to "mods", "color" to "red")), space?.roleMetadata)
    }

    @Test
    fun roleMetadataSet_liveOrDefaultRole_mergesDiff() {
        val w = controlRoom()
        val role = RoleId(Uuid.random())
        w.emit(TAdmin, RoomEventPayload.RoleCreated(role, listOf(meta("name", "a"), meta("color", "red"))))
        w.emit(TAdmin, RoomEventPayload.RoleMetadataSet(role, listOf(meta("name", "b"), meta("color", null))))
        w.emit(TAdmin, RoomEventPayload.RoleMetadataSet(TRole, listOf(meta("name", "everyone"))))

        assertEquals(
            mapOf(role to mapOf("name" to "b"), TRole to mapOf("name" to "everyone")),
            w.fold(TRole).output.space?.roleMetadata,
        )
    }

    @Test
    fun roleAssign_activeMember_assigns() {
        val w = controlRoom()
        val role = createRole(w)
        w.emit(TAdmin, RoomEventPayload.RoleAssign(TMember, role))

        assertEquals(mapOf(TMember to setOf(role)), w.fold(TRole).output.space?.assignments)
    }

    @Test
    fun roleAssign_twice_isHeldOnce() {
        val w = controlRoom()
        val role = createRole(w)
        w.emit(TAdmin, RoomEventPayload.RoleAssign(TMember, role))
        w.emit(TAdmin, RoomEventPayload.RoleAssign(TMember, role))

        assertEquals(mapOf(TMember to setOf(role)), w.fold(TRole).output.space?.assignments)
    }

    @Test
    fun roleUnassign_removesAssignmentAndLaterAssignRestoresIt() {
        val w = controlRoom()
        val role = createRole(w)
        w.emit(TAdmin, RoomEventPayload.RoleAssign(TMember, role))
        w.emit(TOwner, RoomEventPayload.RoleUnassign(TMember, role))
        assertEquals(emptyMap(), w.fold(TRole).output.space?.assignments)

        w.emit(TAdmin, RoomEventPayload.RoleAssign(TMember, role))
        assertEquals(mapOf(TMember to setOf(role)), w.fold(TRole).output.space?.assignments)
    }

    @Test
    fun roleAssign_concurrentWithUnassign_unassignWinsInBothOrders() {
        val w = controlRoom()
        val role = createRole(w)
        val base = w.frontier()
        val assign = w.emit(TAdmin, RoomEventPayload.RoleAssign(TMember, role), base)
        val unassign = w.emit(TOwner, RoomEventPayload.RoleUnassign(TMember, role), base)

        for ((order, result) in w.foldBothOrders(assign, unassign, TRole)) {
            assertEquals(emptyMap(), result.output.space?.assignments, order)
        }
    }

    @Test
    fun roleDeleted_dropsAssignmentsAccessAndMetadata() {
        val w = controlRoom()
        val role = createRole(w, meta("name", "mods"))
        val keep = createRole(w, meta("name", "keep"))
        val room = RoomId(Uuid.random())
        w.emit(TAdmin, RoomEventPayload.RoleAssign(TMember, role))
        w.emit(TAdmin, RoomEventPayload.RoleAssign(TMember, keep))
        w.emit(TAdmin, RoomEventPayload.SpaceRoomAccessSet(room, role, bitsOf(AccessBit.READ)))
        w.emit(TAdmin, RoomEventPayload.SpaceRoomAccessSet(room, keep, bitsOf(AccessBit.READ)))
        w.emit(TAdmin, RoomEventPayload.RoleDeleted(role))
        val space = w.fold(TRole).output.space

        assertEquals(listOf(keep), space?.roles)
        assertEquals(mapOf(TMember to setOf(keep)), space?.assignments)
        assertEquals(mapOf((room to keep) to setOf(AccessBit.READ)), space?.access)
        assertEquals(mapOf(keep to mapOf("name" to "keep")), space?.roleMetadata)
    }

    @Test
    fun memberRemove_clearsAssignmentsAndRejoinStartsClean() {
        val w = controlRoom()
        val role = createRole(w)
        w.emit(TAdmin, RoomEventPayload.RoleAssign(TMember, role))
        w.emit(TAdmin, RoomEventPayload.MemberRemove(TMember, null))
        assertEquals(emptyMap(), w.fold(TRole).output.space?.assignments)

        w.emit(TAdmin, RoomEventPayload.MemberInvite(TMember))
        w.emit(TMember, RoomEventPayload.MemberJoin())
        assertEquals(RoomMemberStatus.ACTIVE, memberOf(w.fold(TRole), TMember)?.status)
        assertEquals(emptyMap(), w.fold(TRole).output.space?.assignments)
    }

    @Test
    fun memberSelfLeave_clearsAssignments() {
        val w = controlRoom()
        val role = createRole(w)
        w.emit(TAdmin, RoomEventPayload.RoleAssign(TMember, role))
        w.emit(TMember, RoomEventPayload.MemberRemove(TMember, null))

        assertEquals(emptyMap(), w.fold(TRole).output.space?.assignments)
    }

    @Test
    fun memberBan_clearsAssignmentsAndUnbanRejoinStartsClean() {
        val w = controlRoom()
        val role = createRole(w)
        w.emit(TAdmin, RoomEventPayload.RoleAssign(TMember, role))
        w.emit(TAdmin, RoomEventPayload.MemberBan(TMember))
        assertEquals(emptyMap(), w.fold(TRole).output.space?.assignments)

        w.emit(TAdmin, RoomEventPayload.MemberUnban(TMember))
        w.emit(TAdmin, RoomEventPayload.MemberInvite(TMember))
        w.emit(TMember, RoomEventPayload.MemberJoin())
        assertEquals(emptyMap(), w.fold(TRole).output.space?.assignments)
    }

    @Test
    fun ownerHandover_clearsFormerOwnersAssignments() {
        val w = controlRoom()
        val role = createRole(w)
        w.emit(TOwner, RoomEventPayload.RoleAssign(TOwner, role))
        w.emit(TOwner, RoomEventPayload.MemberRemove(TOwner, TAdmin))

        assertEquals(emptyMap(), w.fold(TRole).output.space?.assignments)
    }

    @Test
    fun roleAssign_concurrentWithRemovalSortedAfterRejoin_isVoid() {
        val w = controlRoom()
        val role = createRole(w)
        val base = w.frontier()
        val removal = w.emit(TAdmin, RoomEventPayload.MemberRemove(TMember, null), base)
        val invite = w.emit(TAdmin, RoomEventPayload.MemberInvite(TMember), listOf(removal))
        w.emit(TMember, RoomEventPayload.MemberJoin(), listOf(invite))
        w.emit(TOwner, RoomEventPayload.RoleAssign(TMember, role), base)

        assertEquals(emptyMap(), w.fold(TRole).output.space?.assignments)
    }

    @Test
    fun spaceRoomAccessSet_liveCustomRole_setsAndEmptyRemovesEntry() {
        val w = controlRoom()
        val role = createRole(w)
        val room = RoomId(Uuid.random())
        w.emit(TAdmin, RoomEventPayload.SpaceRoomAccessSet(room, role, bitsOf(AccessBit.READ, AccessBit.PIN)))
        assertEquals(
            mapOf((room to role) to setOf(AccessBit.READ, AccessBit.PIN)),
            w.fold(TRole).output.space?.access,
        )

        w.emit(TAdmin, RoomEventPayload.SpaceRoomAccessSet(room, role, bitsOf()))
        assertEquals(emptyMap(), w.fold(TRole).output.space?.access)
    }

    @Test
    fun space_ownerHandover_recordsFormerOwner() {
        val w = controlRoom()
        w.emit(TOwner, RoomEventPayload.MemberRemove(TOwner, TAdmin))
        val result = w.fold(TRole)

        assertEquals(TAdmin, result.output.ownerAccountId)
        assertEquals(setOf(TOwner), result.output.space?.formerOwners)
    }

}

// ----------------------------------------------------------------------
// Fixtures and helpers
// ----------------------------------------------------------------------

/** A room whose genesis is by [author]. */
private fun world(
    members: List<AccountId> = emptyList(),
    author: AccountId = TOwner,
    owner: AccountId? = null,
    roomType: RoomType = RoomType.TEXT_CHANNEL,
    settings: List<SettingEntry> = emptyList(),
    bans: List<AccountId> = emptyList(),
    spaceId: SpaceId? = null,
): RoomWorld = RoomWorld().also {
    it.genesis(author, members, owner, roomType, settings, bans, spaceId)
}

/** A text-channel room whose owner granted admin to [TAdmin] and [TAdminB]; [TMember] is a plain member. */
private fun textRoom(
    settings: List<SettingEntry> = emptyList(),
    bans: List<AccountId> = emptyList(),
): RoomWorld {
    val w = world(members = listOf(TAdmin, TAdminB, TMember), settings = settings, bans = bans)
    w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
    w.emit(TOwner, RoomEventPayload.AddAdmin(TAdminB))
    return w
}

/**
 * A control room owned by [TOwner] where [TAdmin] is an admin and [TMember] a plain member, both joined by invitation.
 * It is folded with [TRole] as its default role.
 */
private fun controlRoom(): RoomWorld {
    val w = world(members = listOf(TOwner), roomType = RoomType.SPACE_CONTROL)
    w.emit(TOwner, RoomEventPayload.MemberInvite(TAdmin))
    w.emit(TAdmin, RoomEventPayload.MemberJoin())
    w.emit(TOwner, RoomEventPayload.AddAdmin(TAdmin))
    w.emit(TOwner, RoomEventPayload.MemberInvite(TMember))
    w.emit(TMember, RoomEventPayload.MemberJoin())
    return w
}

/** Emits a `RoleCreated` by [TAdmin] for a fresh role and returns its id. */
private fun createRole(w: RoomWorld, vararg entries: MetadataEntry): RoleId =
    RoleId(Uuid.random()).also { w.emit(TAdmin, RoomEventPayload.RoleCreated(it, entries.toList())) }

private fun access(room: RoomId, vararg bits: AccessBit): RoomEventPayload.SpaceRoomAccessSet =
    RoomEventPayload.SpaceRoomAccessSet(room, TRole, bitsOf(*bits))

/** An event that must leave the fold of [world] as it was. */
private class Ignored(
    val name: String,
    val author: AccountId,
    val event: RoomEventPayload,
    val world: () -> RoomWorld = { textRoom() },
)

private fun assertIgnored(cases: List<Ignored>, defaultRoleId: RoleId? = null) {
    for (case in cases) {
        val w = case.world()
        val before = w.fold(defaultRoleId).output
        w.emit(case.author, case.event)

        assertEquals(before, w.fold(defaultRoleId).output, case.name)
    }
}

private fun newMessageId(): MessageId = MessageId(Uuid.random())

private fun bitsOf(vararg bits: AccessBit): AccessBits = AccessBits.of(bits.toSet())

private fun defaultBitsSetting(vararg bits: AccessBit): SettingEntry =
    SettingEntry(SettingKeys.DEFAULT_BITS, bitsOf(*bits).toHex())

private fun setDefaultBits(vararg bits: AccessBit, cause: MessageId? = null): RoomEventPayload.SettingSet =
    RoomEventPayload.SettingSet(SettingKeys.DEFAULT_BITS, bitsOf(*bits).toHex(), cause = cause)

private fun meta(key: String, value: String?): MetadataEntry = MetadataEntry(key, value)

private fun mediaRef(): MediaRef = MediaRef(FileId("a".repeat(64)), "image/png", 10L, null)
