package org.yapyap.orchestrator.space

import org.yapyap.orchestrator.store.Room
import org.yapyap.orchestrator.store.RoomMember
import org.yapyap.orchestrator.store.RoomSettings
import org.yapyap.orchestrator.store.SpaceCatalog
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.JoinPolicy
import org.yapyap.protocol.RoleId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

private val OWNER = AccountId("owner")
private val ADMIN = AccountId("admin")
private val ALICE = AccountId("alice")
private val BOB = AccountId("bob")
private val CAROL = AccountId("carol")

private val SPACE = SpaceId(RoomId(Uuid.random()))
private val ROOM_ID = RoomId(Uuid.random())
private val ROLE = RoleId(Uuid.random())

private val READ_WRITE = setOf(AccessBit.READ, AccessBit.WRITE)

private fun row(
    account: AccountId,
    status: RoomMemberStatus = RoomMemberStatus.ACTIVE,
    role: RoomMemberRole = RoomMemberRole.MEMBER,
    extraBits: Set<AccessBit> = emptySet(),
) = RoomMember(account, role, status, extraBits = extraBits)

private fun settings(
    defaultBits: Set<AccessBit> = setOf(AccessBit.WRITE),
    joinPolicy: JoinPolicy = JoinPolicy.CLOSED,
    archived: Boolean = false,
) = RoomSettings(defaultBits, joinPolicy, archived, cause = null)

private fun room(
    spaceId: SpaceId? = SPACE,
    type: RoomType = RoomType.TEXT_CHANNEL,
    settings: RoomSettings = settings(),
) = Room(ROOM_ID, spaceId, type, "room", settings)

private fun roomView(
    vararg members: RoomMember,
    settings: RoomSettings = settings(),
    spaceId: SpaceId? = SPACE,
    type: RoomType = RoomType.TEXT_CHANNEL,
) = RoomView(room(spaceId, type, settings), members.associateBy { it.accountId })

private fun control(
    vararg members: RoomMember,
    access: Set<AccessBit>? = READ_WRITE,
    links: Map<RoomId, RoomType> = mapOf(ROOM_ID to RoomType.TEXT_CHANNEL),
    archivedRooms: Set<RoomId> = emptySet(),
    formerOwners: Set<AccountId> = emptySet(),
    settings: RoomSettings = settings(),
    roleAccess: Map<RoleId, Set<AccessBit>> = emptyMap(),
    assignments: Map<AccountId, Set<RoleId>> = emptyMap(),
) = ControlView(
    spaceId = SPACE,
    defaultRoleId = ROLE,
    members = members.associateBy { it.accountId },
    settings = settings,
    catalog = SpaceCatalog(
        links = links,
        access = (if (access == null) emptyMap() else mapOf((ROOM_ID to ROLE) to access)) +
                roleAccess.mapKeys { (roleId, _) -> ROOM_ID to roleId },
        archivedRooms = archivedRooms,
        formerOwners = formerOwners,
        roles = roleAccess.keys.toList(),
        assignments = assignments,
    ),
)

private fun ownerRow() = row(OWNER, role = RoomMemberRole.OWNER)

private fun adminRow() = row(ADMIN, role = RoomMemberRole.ADMIN)

private fun desired(
    vararg members: Pair<AccountId, DesiredMember>,
    defaultBits: Set<AccessBit> = setOf(AccessBit.WRITE),
    joinPolicy: JoinPolicy = JoinPolicy.CLOSED,
    archived: Boolean = false,
) = DesiredRoom(members.toMap(), defaultBits, joinPolicy, archived)

private fun want(
    status: RoomMemberStatus,
    admin: Boolean = false,
    extraBits: Set<AccessBit> = emptySet(),
) = DesiredMember(status, admin, extraBits)

/** The two accounts every correction test needs in place: the owner and an admin that is also desired as admin. */
private fun baselineWanted(): Array<Pair<AccountId, DesiredMember>> = arrayOf(
    OWNER to want(RoomMemberStatus.ACTIVE, admin = true),
    ADMIN to want(RoomMemberStatus.ACTIVE, admin = true),
)

private fun correctionsAsAdmin(desired: DesiredRoom, actual: RoomView): List<RoomCorrection> =
    SpaceDesiredState.corrections(desired, actual, ADMIN, localInSpace = true, spaceOwner = OWNER)

class SpaceDesiredStateTest {

    // ------------------------------------------------------------------
    // linkedRooms
    // ------------------------------------------------------------------

    private val spaceControl = control(ownerRow())

    private fun linked(view: RoomView, control: ControlView = spaceControl): Boolean =
        SpaceDesiredState.linkedRooms(control, listOf(view)).isNotEmpty()

    @Test
    fun linkedRooms_genesisNamesSpaceCatalogListsItOwnerIsSpaceOwner_isLinked() {
        assertTrue(linked(roomView(ownerRow())))
    }

    @Test
    fun linkedRooms_genesisNamesAnotherSpace_isBroken() {
        val other = SpaceId(RoomId(Uuid.random()))
        assertEquals(false, linked(roomView(ownerRow(), spaceId = other)))
        assertEquals(false, linked(roomView(ownerRow(), spaceId = null)))
    }

    @Test
    fun linkedRooms_notInCatalog_isBroken() {
        assertEquals(false, linked(roomView(ownerRow()), control(ownerRow(), links = emptyMap())))
    }

    @Test
    fun linkedRooms_catalogTypeMismatch_isBroken() {
        val voiceCatalog = control(ownerRow(), links = mapOf(ROOM_ID to RoomType.VOICE_CHANNEL))
        assertEquals(false, linked(roomView(ownerRow()), voiceCatalog))
    }

    @Test
    fun linkedRooms_roomOwnerIsNotSpaceOwner_isBroken() {
        assertEquals(false, linked(roomView(row(ALICE, role = RoomMemberRole.OWNER))))
    }

    @Test
    fun linkedRooms_roomWithoutOwner_isBroken() {
        assertEquals(false, linked(roomView(row(ALICE))))
    }

    @Test
    fun linkedRooms_roomOwnerIsFormerSpaceOwner_isLinkedPendingHandover() {
        val handedOver = control(ownerRow(), formerOwners = setOf(ALICE))
        assertTrue(linked(roomView(row(ALICE, role = RoomMemberRole.OWNER)), handedOver))
    }

    @Test
    fun linkedRooms_controlWithoutOwner_linksNothing() {
        assertEquals(false, linked(roomView(ownerRow()), control(row(ALICE))))
    }

    // ------------------------------------------------------------------
    // desiredRoom: members
    // ------------------------------------------------------------------

    private class MemberCase(
        val name: String,
        val controlRow: RoomMember,
        val access: Set<AccessBit>?,
        val expected: DesiredMember?,
    )

    @Test
    fun desiredRoom_perControlRowAndDefaultAccess_matchesTheRulesOfC4() {
        val activeMember = want(RoomMemberStatus.ACTIVE)
        val activeAdmin = want(RoomMemberStatus.ACTIVE, admin = true)
        val cases = listOf(
            MemberCase(
                "banned, reading default",
                row(ALICE, RoomMemberStatus.BANNED),
                READ_WRITE,
                want(RoomMemberStatus.BANNED)
            ),
            MemberCase("banned, no access", row(ALICE, RoomMemberStatus.BANNED), null, want(RoomMemberStatus.BANNED)),
            MemberCase("active admin, reading", row(ALICE, role = RoomMemberRole.ADMIN), READ_WRITE, activeAdmin),
            MemberCase(
                "active admin, no READ",
                row(ALICE, role = RoomMemberRole.ADMIN),
                setOf(AccessBit.WRITE),
                activeAdmin
            ),
            MemberCase("active owner, no access", row(ALICE, role = RoomMemberRole.OWNER), null, activeAdmin),
            MemberCase("active member, default role reads", row(ALICE), setOf(AccessBit.READ), activeMember),
            MemberCase("active member, no READ", row(ALICE), setOf(AccessBit.WRITE), null),
            MemberCase("active member, no entry", row(ALICE), null, null),
            MemberCase(
                "invited, default role reads",
                row(ALICE, RoomMemberStatus.INVITED),
                READ_WRITE,
                want(RoomMemberStatus.INVITED)
            ),
            MemberCase("invited, no READ", row(ALICE, RoomMemberStatus.INVITED), setOf(AccessBit.WRITE), null),
            MemberCase("removed, reading", row(ALICE, RoomMemberStatus.REMOVED), READ_WRITE, null),
        )
        for (case in cases) {
            val result =
                SpaceDesiredState.desiredRoom(control(ownerRow(), case.controlRow, access = case.access), room())
            assertEquals(case.expected, result.members[ALICE], case.name)
        }
    }

    @Test
    fun desiredRoom_roleReadingTheRoom_putsItsHoldersInWithTheRolesGrantableBits() {
        val staff = RoleId(Uuid.random())
        val view = control(
            ownerRow(), row(ALICE), row(BOB),
            access = null,
            roleAccess = mapOf(staff to setOf(AccessBit.READ, AccessBit.WRITE, AccessBit.PIN)),
            assignments = mapOf(ALICE to setOf(staff)),
        )

        val result = SpaceDesiredState.desiredRoom(view, room())

        assertEquals(
            want(RoomMemberStatus.ACTIVE, extraBits = setOf(AccessBit.WRITE, AccessBit.PIN)),
            result.members[ALICE]
        )
        assertEquals(null, result.members[BOB])
    }

    @Test
    fun desiredRoom_defaultReadsAndRoleAddsBits_unionOfHeldRolesWithoutRead() {
        val writers = RoleId(Uuid.random())
        val reactors = RoleId(Uuid.random())
        val view = control(
            ownerRow(), row(ALICE),
            access = setOf(AccessBit.READ),
            roleAccess = mapOf(writers to setOf(AccessBit.WRITE), reactors to setOf(AccessBit.REACT, AccessBit.READ)),
            assignments = mapOf(ALICE to setOf(writers, reactors)),
        )

        assertEquals(
            want(RoomMemberStatus.ACTIVE, extraBits = setOf(AccessBit.WRITE, AccessBit.REACT)),
            SpaceDesiredState.desiredRoom(view, room()).members[ALICE],
        )
    }

    @Test
    fun desiredRoom_roleBitsWithoutRead_neverPutAnAccountInTheRoom() {
        val writers = RoleId(Uuid.random())
        val view = control(
            ownerRow(), row(ALICE),
            access = null,
            roleAccess = mapOf(writers to setOf(AccessBit.WRITE)),
            assignments = mapOf(ALICE to setOf(writers)),
        )

        assertEquals(null, SpaceDesiredState.desiredRoom(view, room()).members[ALICE])
    }

    @Test
    fun desiredRoom_adminsAndInvitees_ignoreCustomRoles() {
        val staff = RoleId(Uuid.random())
        val view = control(
            ownerRow(), adminRow(), row(ALICE, RoomMemberStatus.INVITED),
            access = null,
            roleAccess = mapOf(staff to setOf(AccessBit.READ, AccessBit.WRITE)),
            assignments = mapOf(ADMIN to setOf(staff), ALICE to setOf(staff)),
        )

        val result = SpaceDesiredState.desiredRoom(view, room())

        assertEquals(want(RoomMemberStatus.ACTIVE, admin = true), result.members[ADMIN])
        assertEquals(null, result.members[ALICE])
    }

    @Test
    fun desiredRoom_unassignedOrDeletedRole_narrowsTheMember() {
        val staff = RoleId(Uuid.random())
        val bits = setOf(AccessBit.READ, AccessBit.WRITE)
        val assigned = control(
            ownerRow(), row(ALICE), access = null,
            roleAccess = mapOf(staff to bits), assignments = mapOf(ALICE to setOf(staff)),
        )
        val unassigned = control(ownerRow(), row(ALICE), access = null, roleAccess = mapOf(staff to bits))
        val deleted = control(ownerRow(), row(ALICE), access = null)

        assertEquals(
            want(RoomMemberStatus.ACTIVE, extraBits = setOf(AccessBit.WRITE)),
            SpaceDesiredState.desiredRoom(assigned, room()).members[ALICE],
        )
        assertEquals(null, SpaceDesiredState.desiredRoom(unassigned, room()).members[ALICE])
        assertEquals(null, SpaceDesiredState.desiredRoom(deleted, room()).members[ALICE])
    }

    @Test
    fun desiredRoom_accountsAbsentFromControl_haveNoDesiredRow() {
        val result = SpaceDesiredState.desiredRoom(control(ownerRow()), room())
        assertEquals(setOf(OWNER), result.members.keys)
    }

    // ------------------------------------------------------------------
    // desiredRoom: settings
    // ------------------------------------------------------------------

    @Test
    fun desiredRoom_defaultBits_areTheDefaultRolesBitsWithoutRead() {
        val all = setOf(AccessBit.READ, AccessBit.WRITE, AccessBit.REACT, AccessBit.PIN)
        assertEquals(
            setOf(AccessBit.WRITE, AccessBit.REACT, AccessBit.PIN),
            SpaceDesiredState.desiredRoom(control(ownerRow(), access = all), room()).defaultBits,
        )
        assertEquals(
            emptySet(),
            SpaceDesiredState.desiredRoom(control(ownerRow(), access = setOf(AccessBit.READ)), room()).defaultBits,
        )
        assertEquals(
            emptySet(),
            SpaceDesiredState.desiredRoom(control(ownerRow(), access = null), room()).defaultBits,
        )
    }

    @Test
    fun desiredRoom_joinPolicy_isOpenOnlyWhenSpaceIsOpenAndDefaultRoleReads() {
        val table = listOf(
            Triple(JoinPolicy.OPEN, READ_WRITE, JoinPolicy.OPEN),
            Triple(JoinPolicy.OPEN, setOf(AccessBit.WRITE), JoinPolicy.CLOSED),
            Triple(JoinPolicy.OPEN, null, JoinPolicy.CLOSED),
            Triple(JoinPolicy.CLOSED, READ_WRITE, JoinPolicy.CLOSED),
            Triple(JoinPolicy.CLOSED, null, JoinPolicy.CLOSED),
        )
        for ((spacePolicy, access, expected) in table) {
            val view = control(ownerRow(), access = access, settings = settings(joinPolicy = spacePolicy))
            assertEquals(
                expected,
                SpaceDesiredState.desiredRoom(view, room()).joinPolicy,
                "space $spacePolicy, access $access"
            )
        }
    }

    @Test
    fun desiredRoom_archived_byRoomIntentOrSpaceArchive() {
        assertEquals(false, SpaceDesiredState.desiredRoom(control(ownerRow()), room()).archived)
        assertEquals(
            true,
            SpaceDesiredState.desiredRoom(control(ownerRow(), archivedRooms = setOf(ROOM_ID)), room()).archived,
        )
        assertEquals(
            true,
            SpaceDesiredState.desiredRoom(control(ownerRow(), settings = settings(archived = true)), room()).archived,
        )
        assertEquals(
            false,
            SpaceDesiredState.desiredRoom(
                control(ownerRow(), archivedRooms = setOf(RoomId(Uuid.random()))),
                room()
            ).archived,
        )
    }

    // ------------------------------------------------------------------
    // corrections: authority filter
    // ------------------------------------------------------------------

    @Test
    fun corrections_nonAdmin_getsNoAdminCorrections() {
        val wanted = desired(
            *baselineWanted(),
            BOB to want(RoomMemberStatus.ACTIVE),
            ALICE to want(RoomMemberStatus.ACTIVE),
            defaultBits = setOf(AccessBit.WRITE, AccessBit.REACT),
            joinPolicy = JoinPolicy.OPEN,
            archived = true,
        )
        val actual = roomView(ownerRow(), adminRow(), row(BOB))

        assertEquals(emptyList(), SpaceDesiredState.corrections(wanted, actual, BOB, true, OWNER))
    }

    @Test
    fun corrections_admin_getsEveryCorrection() {
        val wanted = desired(*baselineWanted(), ALICE to want(RoomMemberStatus.ACTIVE), archived = true)
        val actual = roomView(ownerRow(), adminRow())

        assertEquals(
            listOf(RoomCorrection.SetArchived(true), RoomCorrection.Add(ALICE)),
            correctionsAsAdmin(wanted, actual),
        )
    }

    @Test
    fun corrections_removedAdmin_isNotAnAdminAnyMore() {
        val wanted = desired(*baselineWanted(), ALICE to want(RoomMemberStatus.ACTIVE))
        val actual = roomView(ownerRow(), row(ADMIN, RoomMemberStatus.REMOVED, RoomMemberRole.ADMIN))

        assertEquals(emptyList(), correctionsAsAdmin(wanted, actual))
    }

    // ------------------------------------------------------------------
    // corrections: own join
    // ------------------------------------------------------------------

    private fun joinCorrections(
        row: RoomMember?,
        wanted: DesiredMember?,
        policy: JoinPolicy = JoinPolicy.CLOSED,
        localInSpace: Boolean = true,
    ): List<RoomCorrection> {
        val members = listOfNotNull(ownerRow(), row).toTypedArray()
        val wantedMembers = arrayOf(OWNER to want(RoomMemberStatus.ACTIVE, admin = true)) +
                listOfNotNull(wanted?.let { BOB to it })
        return SpaceDesiredState.corrections(
            desired(*wantedMembers, joinPolicy = policy),
            roomView(*members, settings = settings(joinPolicy = policy)),
            BOB,
            localInSpace,
            OWNER,
        )
    }

    @Test
    fun corrections_join_invitedAndDesiredActive_joins() {
        assertEquals(
            listOf(RoomCorrection.Join),
            joinCorrections(row(BOB, RoomMemberStatus.INVITED), want(RoomMemberStatus.ACTIVE)),
        )
    }

    @Test
    fun corrections_join_openPolicyWithoutRowOrAfterRemoval_joins() {
        assertEquals(listOf(RoomCorrection.Join), joinCorrections(null, want(RoomMemberStatus.ACTIVE), JoinPolicy.OPEN))
        assertEquals(
            listOf(RoomCorrection.Join),
            joinCorrections(row(BOB, RoomMemberStatus.REMOVED), want(RoomMemberStatus.ACTIVE), JoinPolicy.OPEN),
        )
    }

    @Test
    fun corrections_join_bannedRowNeverJoinsEvenWhenOpen() {
        assertEquals(
            emptyList(),
            joinCorrections(row(BOB, RoomMemberStatus.BANNED), want(RoomMemberStatus.ACTIVE), JoinPolicy.OPEN),
        )
    }

    @Test
    fun corrections_join_closedPolicyWithoutInvite_doesNotJoin() {
        assertEquals(emptyList(), joinCorrections(null, want(RoomMemberStatus.ACTIVE)))
        assertEquals(emptyList(), joinCorrections(row(BOB, RoomMemberStatus.REMOVED), want(RoomMemberStatus.ACTIVE)))
    }

    @Test
    fun corrections_join_requiresDesiredActive() {
        val invited = row(BOB, RoomMemberStatus.INVITED)
        assertEquals(emptyList(), joinCorrections(invited, want(RoomMemberStatus.INVITED)))
        assertEquals(emptyList(), joinCorrections(invited, want(RoomMemberStatus.BANNED)))
        assertEquals(emptyList(), joinCorrections(invited, null))
        assertEquals(emptyList(), joinCorrections(null, null, JoinPolicy.OPEN))
    }

    @Test
    fun corrections_join_alreadyActive_doesNothing() {
        assertEquals(emptyList(), joinCorrections(row(BOB), want(RoomMemberStatus.ACTIVE), JoinPolicy.OPEN))
    }

    @Test
    fun corrections_join_outOfTheSpace_doesNotJoin() {
        assertEquals(
            emptyList(),
            joinCorrections(row(BOB, RoomMemberStatus.INVITED), want(RoomMemberStatus.ACTIVE), localInSpace = false),
        )
    }

    // ------------------------------------------------------------------
    // corrections: own leave
    // ------------------------------------------------------------------

    private fun leaveCorrections(row: RoomMember?): List<RoomCorrection> =
        SpaceDesiredState.corrections(
            desired(OWNER to want(RoomMemberStatus.ACTIVE, admin = true)),
            roomView(*listOfNotNull(ownerRow(), row).toTypedArray()),
            BOB,
            localInSpace = false,
            spaceOwner = OWNER,
        )

    @Test
    fun corrections_leave_activeMemberOutOfTheSpace_leavesWithoutSuccessor() {
        assertEquals(listOf(RoomCorrection.Leave(null)), leaveCorrections(row(BOB)))
    }

    @Test
    fun corrections_leave_roomOwnerOutOfTheSpace_handsOverToTheSpaceOwner() {
        val actual = roomView(row(OWNER, role = RoomMemberRole.ADMIN), row(BOB, role = RoomMemberRole.OWNER))
        val result = SpaceDesiredState.corrections(
            desired(OWNER to want(RoomMemberStatus.ACTIVE, admin = true)),
            actual,
            BOB,
            localInSpace = false,
            spaceOwner = OWNER,
        )

        assertEquals(listOf(RoomCorrection.Leave(OWNER)), result)
    }

    @Test
    fun corrections_leave_roomOwnerWhileSpaceOwnerNotInTheRoom_handsOverAnyway() {
        val actual = roomView(row(BOB, role = RoomMemberRole.OWNER), row(OWNER, RoomMemberStatus.INVITED))
        val result = SpaceDesiredState.corrections(
            desired(OWNER to want(RoomMemberStatus.INVITED)),
            actual,
            BOB,
            localInSpace = false,
            spaceOwner = OWNER,
        )

        assertEquals(listOf(RoomCorrection.Leave(OWNER)), result)
    }

    @Test
    fun corrections_leave_roomOwnerStillInTheSpace_handsOverToTheSpaceOwner() {
        val actual = roomView(row(OWNER, role = RoomMemberRole.ADMIN), row(BOB, role = RoomMemberRole.OWNER))
        val result = SpaceDesiredState.corrections(
            desired(OWNER to want(RoomMemberStatus.ACTIVE, admin = true), BOB to want(RoomMemberStatus.ACTIVE)),
            actual,
            BOB,
            localInSpace = true,
            spaceOwner = OWNER,
        )

        assertEquals(listOf(RoomCorrection.Leave(OWNER)), result)
    }

    @Test
    fun corrections_leave_roomOwnerWhoseSpaceOwnerIsBannedInTheRoom_unbansFirstAndPlansNoLeave() {
        val actual = roomView(row(BOB, role = RoomMemberRole.OWNER), row(OWNER, RoomMemberStatus.BANNED))
        val result = SpaceDesiredState.corrections(
            desired(OWNER to want(RoomMemberStatus.ACTIVE, admin = true)),
            actual,
            BOB,
            localInSpace = false,
            spaceOwner = OWNER,
        )

        assertEquals(listOf(RoomCorrection.Unban(OWNER)), result)
    }

    @Test
    fun corrections_leave_notActiveInTheRoom_hasNothingToLeave() {
        assertEquals(emptyList(), leaveCorrections(null))
        assertEquals(emptyList(), leaveCorrections(row(BOB, RoomMemberStatus.INVITED)))
        assertEquals(emptyList(), leaveCorrections(row(BOB, RoomMemberStatus.REMOVED)))
        assertEquals(emptyList(), leaveCorrections(row(BOB, RoomMemberStatus.BANNED)))
    }

    @Test
    fun corrections_adminOutOfTheSpace_getsNoAdminCorrectionAgainstItself() {
        val wanted =
            desired(OWNER to want(RoomMemberStatus.ACTIVE, admin = true), ALICE to want(RoomMemberStatus.ACTIVE))
        val actual = roomView(ownerRow(), adminRow())

        val result = SpaceDesiredState.corrections(wanted, actual, ADMIN, localInSpace = false, spaceOwner = OWNER)

        assertEquals(listOf(RoomCorrection.Leave(null), RoomCorrection.Add(ALICE)), result)
    }

    @Test
    fun corrections_adminInTheSpaceWithoutDesiredRow_isRemovedLikeAnyoneElse() {
        val wanted = desired(OWNER to want(RoomMemberStatus.ACTIVE, admin = true))
        val actual = roomView(ownerRow(), adminRow())

        val result = SpaceDesiredState.corrections(wanted, actual, ADMIN, localInSpace = true, spaceOwner = OWNER)

        assertEquals(listOf(RoomCorrection.Remove(ADMIN)), result)
    }

    // ------------------------------------------------------------------
    // corrections: the owner
    // ------------------------------------------------------------------

    @Test
    fun corrections_roomOwner_isNeverTargeted() {
        val wantedOut = desired(ADMIN to want(RoomMemberStatus.ACTIVE, admin = true))
        val wantedBanned =
            desired(OWNER to want(RoomMemberStatus.BANNED), ADMIN to want(RoomMemberStatus.ACTIVE, admin = true))
        val wantedDemoted =
            desired(OWNER to want(RoomMemberStatus.ACTIVE), ADMIN to want(RoomMemberStatus.ACTIVE, admin = true))
        val actual = roomView(ownerRow(), adminRow())

        for (wanted in listOf(wantedOut, wantedBanned, wantedDemoted)) {
            assertEquals(emptyList(), correctionsAsAdmin(wanted, actual))
        }
    }

    // ------------------------------------------------------------------
    // corrections: ordering
    // ------------------------------------------------------------------

    @Test
    fun corrections_narrowingsComeBeforeWidenings() {
        val wanted = desired(
            *baselineWanted(),
            ALICE to want(RoomMemberStatus.ACTIVE),
            joinPolicy = JoinPolicy.OPEN,
            defaultBits = setOf(AccessBit.WRITE, AccessBit.REACT),
        )
        val actual =
            roomView(ownerRow(), adminRow(), row(BOB), settings = settings(defaultBits = setOf(AccessBit.WRITE)))

        val result = correctionsAsAdmin(wanted, actual)

        assertEquals(
            listOf(
                RoomCorrection.Remove(BOB),
                RoomCorrection.Add(ALICE),
                RoomCorrection.SetDefaultBits(setOf(AccessBit.WRITE, AccessBit.REACT), narrowing = false),
                RoomCorrection.SetJoinPolicy(JoinPolicy.OPEN),
            ),
            result,
        )
        assertEquals(result.map { it.narrowing }.sortedDescending(), result.map { it.narrowing })
    }

    // ------------------------------------------------------------------
    // corrections: status transitions
    // ------------------------------------------------------------------

    private enum class Wanted { ACTIVE, INVITED, BANNED, OUT }

    private fun transition(actual: RoomMemberStatus?, wanted: Wanted): List<RoomCorrection> {
        val wantedMember = when (wanted) {
            Wanted.ACTIVE -> want(RoomMemberStatus.ACTIVE)
            Wanted.INVITED -> want(RoomMemberStatus.INVITED)
            Wanted.BANNED -> want(RoomMemberStatus.BANNED)
            Wanted.OUT -> null
        }
        val rows = listOfNotNull(ownerRow(), adminRow(), actual?.let { row(ALICE, it) })
        return correctionsAsAdmin(
            desired(*baselineWanted(), *listOfNotNull(wantedMember?.let { ALICE to it }).toTypedArray()),
            roomView(*rows.toTypedArray()),
        )
    }

    @Test
    fun corrections_statusTransitions_coverEveryActualAndDesiredPair() {
        val a = RoomCorrection.Add(ALICE)
        val invite = RoomCorrection.Invite(ALICE)
        val remove = RoomCorrection.Remove(ALICE)
        val ban = RoomCorrection.Ban(ALICE)
        val unban = RoomCorrection.Unban(ALICE)
        val none = emptyList<RoomCorrection>()
        val table: Map<RoomMemberStatus?, Map<Wanted, List<RoomCorrection>>> = mapOf(
            null to mapOf(
                Wanted.ACTIVE to listOf(a),
                Wanted.INVITED to listOf(invite),
                Wanted.BANNED to listOf(ban),
                Wanted.OUT to none
            ),
            RoomMemberStatus.REMOVED to mapOf(
                Wanted.ACTIVE to listOf(a),
                Wanted.INVITED to listOf(invite),
                Wanted.BANNED to listOf(ban),
                Wanted.OUT to none
            ),
            RoomMemberStatus.INVITED to mapOf(
                Wanted.ACTIVE to listOf(a),
                Wanted.INVITED to none,
                Wanted.BANNED to listOf(ban),
                Wanted.OUT to listOf(remove)
            ),
            RoomMemberStatus.BANNED to mapOf(
                Wanted.ACTIVE to listOf(unban),
                Wanted.INVITED to listOf(unban),
                Wanted.BANNED to none,
                Wanted.OUT to listOf(unban)
            ),
            RoomMemberStatus.ACTIVE to mapOf(
                Wanted.ACTIVE to none,
                Wanted.INVITED to listOf(remove),
                Wanted.BANNED to listOf(ban),
                Wanted.OUT to listOf(remove)
            ),
        )
        for ((actual, row) in table) {
            for ((wanted, expected) in row) {
                assertEquals(expected, transition(actual, wanted), "actual $actual, desired $wanted")
            }
        }
    }

    // ------------------------------------------------------------------
    // corrections: admin flag, extra bits, settings
    // ------------------------------------------------------------------

    @Test
    fun corrections_adminFlag_grantsAndRevokes() {
        val promote = correctionsAsAdmin(
            desired(*baselineWanted(), ALICE to want(RoomMemberStatus.ACTIVE, admin = true)),
            roomView(ownerRow(), adminRow(), row(ALICE)),
        )
        val demote = correctionsAsAdmin(
            desired(*baselineWanted(), ALICE to want(RoomMemberStatus.ACTIVE)),
            roomView(ownerRow(), adminRow(), row(ALICE, role = RoomMemberRole.ADMIN)),
        )

        assertEquals(listOf(RoomCorrection.GrantAdmin(ALICE)), promote)
        assertEquals(listOf(RoomCorrection.RevokeAdmin(ALICE)), demote)
        assertEquals(false, promote.single().narrowing)
        assertEquals(true, demote.single().narrowing)
    }

    @Test
    fun corrections_extraBits_narrowingOnlyWhenABitIsDropped() {
        fun extra(actualBits: Set<AccessBit>, wantedBits: Set<AccessBit>): List<RoomCorrection> =
            correctionsAsAdmin(
                desired(*baselineWanted(), ALICE to want(RoomMemberStatus.ACTIVE, extraBits = wantedBits)),
                roomView(ownerRow(), adminRow(), row(ALICE, extraBits = actualBits)),
            )

        val pin = setOf(AccessBit.PIN)
        val react = setOf(AccessBit.REACT)

        assertEquals(listOf(RoomCorrection.SetExtraBits(ALICE, emptySet(), narrowing = true)), extra(pin, emptySet()))
        assertEquals(listOf(RoomCorrection.SetExtraBits(ALICE, pin, narrowing = false)), extra(emptySet(), pin))
        assertEquals(
            listOf(RoomCorrection.SetExtraBits(ALICE, pin + react, narrowing = false)),
            extra(pin, pin + react)
        )
        assertEquals(listOf(RoomCorrection.SetExtraBits(ALICE, react, narrowing = true)), extra(pin, react))
        assertEquals(emptyList(), extra(pin, pin))
    }

    @Test
    fun corrections_defaultBits_narrowingWhenAnyCurrentBitIsNotDesired() {
        fun defaults(actualBits: Set<AccessBit>, wantedBits: Set<AccessBit>): List<RoomCorrection> =
            correctionsAsAdmin(
                desired(*baselineWanted(), defaultBits = wantedBits),
                roomView(ownerRow(), adminRow(), settings = settings(defaultBits = actualBits)),
            )

        val write = setOf(AccessBit.WRITE)
        val react = setOf(AccessBit.REACT)

        assertEquals(listOf(RoomCorrection.SetDefaultBits(write, narrowing = true)), defaults(write + react, write))
        assertEquals(
            listOf(RoomCorrection.SetDefaultBits(write + react, narrowing = false)),
            defaults(write, write + react)
        )
        assertEquals(listOf(RoomCorrection.SetDefaultBits(react, narrowing = true)), defaults(write, react))
        assertEquals(emptyList(), defaults(write, write))
    }

    @Test
    fun corrections_joinPolicy_closingIsANarrowing() {
        val open = correctionsAsAdmin(
            desired(*baselineWanted(), joinPolicy = JoinPolicy.OPEN),
            roomView(ownerRow(), adminRow()),
        )
        val closed = correctionsAsAdmin(
            desired(*baselineWanted(), joinPolicy = JoinPolicy.CLOSED),
            roomView(ownerRow(), adminRow(), settings = settings(joinPolicy = JoinPolicy.OPEN)),
        )

        assertEquals(listOf(RoomCorrection.SetJoinPolicy(JoinPolicy.OPEN)), open)
        assertEquals(false, open.single().narrowing)
        assertEquals(listOf(RoomCorrection.SetJoinPolicy(JoinPolicy.CLOSED)), closed)
        assertEquals(true, closed.single().narrowing)
    }

    @Test
    fun corrections_archive_archivingIsANarrowing() {
        val archive = correctionsAsAdmin(
            desired(*baselineWanted(), archived = true),
            roomView(ownerRow(), adminRow()),
        )
        val restore = correctionsAsAdmin(
            desired(*baselineWanted()),
            roomView(ownerRow(), adminRow(), settings = settings(archived = true)),
        )

        assertEquals(listOf(RoomCorrection.SetArchived(true)), archive)
        assertEquals(true, archive.single().narrowing)
        assertEquals(listOf(RoomCorrection.SetArchived(false)), restore)
        assertEquals(false, restore.single().narrowing)
    }

    @Test
    fun corrections_roomAlreadyAtDesiredState_needsNothing() {
        val wanted =
            desired(*baselineWanted(), ALICE to want(RoomMemberStatus.ACTIVE), CAROL to want(RoomMemberStatus.INVITED))
        val actual = roomView(ownerRow(), adminRow(), row(ALICE), row(CAROL, RoomMemberStatus.INVITED))

        assertEquals(emptyList(), correctionsAsAdmin(wanted, actual))
    }
}
