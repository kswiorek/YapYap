@file:OptIn(ExperimentalCoroutinesApi::class)

package org.yapyap.gui.state

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.uuid.Uuid
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.gui.copy.RefusalText
import org.yapyap.gui.media.ProfileImageKind
import org.yapyap.gui.session.ToastKind
import org.yapyap.orchestrator.runtime.CreateResult
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.account.ImageRefusal
import org.yapyap.orchestrator.runtime.account.ProfileImageChange
import org.yapyap.orchestrator.runtime.message.PickedFile
import org.yapyap.orchestrator.runtime.space.SpaceEventRefusal
import org.yapyap.orchestrator.runtime.space.SpaceMediaKeys
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.JoinPolicy
import org.yapyap.protocol.RoleId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomType

class SpacesControllerTextTest {

    private fun spacesTest(test: suspend SpacesFixture.() -> Unit) = runTest { SpacesFixture(this).test() }

    @Test
    fun acceptOffer_published_callsTheServiceAndToastsSuccess() = spacesTest {
        val h = harness(fakeSpaces(emptyList(), listOf(offer())), emptyList())

        h.controller.acceptOffer(offer())
        awaitToast(h)

        assertEquals(listOf(spaceId to inviter), h.spaces.accepted)
        assertEquals(ToastKind.Success, h.toasts.value.single().second)
    }

    @Test
    fun acceptOffer_refused_toastsTheRefusalText() = spacesTest {
        val spaces = fakeSpaces(emptyList(), listOf(offer()))
        spaces.acceptOutcome = Outcome.Refused(SpaceEventRefusal.OfferNotFound)
        val h = harness(spaces, emptyList())

        h.controller.acceptOffer(offer())
        awaitToast(h)

        assertEquals(RefusalText.space(SpaceEventRefusal.OfferNotFound) to ToastKind.Error, h.toasts.value.single())
    }

    @Test
    fun createSpace_refused_toastsAndReportsNothing() = spacesTest {
        val spaces = fakeSpaces(emptyList())
        spaces.createSpaceResult = CreateResult.Refused(SpaceEventRefusal.InvalidName)
        val h = harness(spaces, emptyList())
        var reported = false

        h.controller.createSpace(" ") { reported = true }
        awaitToast(h)

        assertFalse(reported)
        assertEquals(RefusalText.space(SpaceEventRefusal.InvalidName) to ToastKind.Error, h.toasts.value.single())
    }

    @Test
    fun createRoom_refused_toastsTheRefusalText() = spacesTest {
        val spaces = fakeSpaces(emptyList())
        spaces.createRoomResult = CreateResult.Refused(SpaceEventRefusal.NotAdmin)
        val h = harness(spaces, emptyList())

        h.controller.createRoom(spaceId, "x", RoomType.TEXT_CHANNEL, emptySet()) { }
        awaitToast(h)

        assertEquals(RefusalText.space(SpaceEventRefusal.NotAdmin) to ToastKind.Error, h.toasts.value.single())
    }

    @Test
    fun saveSpace_pictureRefused_stopsWithTheRestOfTheDraftStillToWrite() = spacesTest {
        val spaces = fakeSpaces(emptyList())
        spaces.mediaOutcome = Outcome.Refused(SpaceEventRefusal.Image(ImageRefusal.TooLarge))
        val h = harness(spaces, emptyList())
        val replace = ProfileImageChange.Replace(picture())
        val draft = SpaceDraft.of(rolesDetails()).withName("Chess").withMedia(SpaceMediaKeys.ICON, replace)

        val stopped = stoppedSave(h, draft)

        assertEquals(listOf("space", "media"), spaces.calls)
        assertEquals(mapOf(SpaceMediaKeys.ICON to replace), stopped.media)
        assertEquals("Chess", stopped.baseline.name)
    }

    @Test
    fun saveSpace_laterWriteStops_doesNotWriteTheWrittenPicturesAgain() = spacesTest {
        val spaces = fakeSpaces(emptyList())
        spaces.roleOutcome = Outcome.Refused(SpaceEventRefusal.NotAdmin)
        val h = harness(spaces, emptyList())
        val role = customRole("1")
        val draft = SpaceDraft.of(rolesDetails(role))
            .withMedia(SpaceMediaKeys.ICON, ProfileImageChange.Replace(picture()))
            .renamed(role.roleId, "Renamed")

        val stopped = stoppedSave(h, draft)

        assertEquals(emptyMap(), stopped.media)
        assertTrue(stopped.diff().media.isEmpty())
    }

    @Test
    fun chooseImage_unreadableFile_toastsAndChoosesNothing() = spacesTest {
        val h = harness(fakeSpaces(emptyList()), emptyList())
        h.images.prepared = null
        var chosen: PickedFile? = null

        h.controller.chooseImage(ProfileImageKind.Background) { chosen = it }
        awaitToast(h)

        assertEquals(null, chosen)
        assertEquals(ToastKind.Error, h.toasts.value.single().second)
    }

    @Test
    fun saveSpace_refusedWrite_stopsAndToastsTheRefusalText() = spacesTest {
        val spaces = fakeSpaces(emptyList())
        spaces.roleOutcome = Outcome.Refused(SpaceEventRefusal.NotAdmin)
        val h = harness(spaces, emptyList())
        val mods = customRole("1")
        val draft = SpaceDraft.of(rolesDetails(mods)).coloured(mods.roleId, "#E74C3C")
            .withBit(mods.roleId, textRoom, AccessBit.READ, true)

        stoppedSave(h, draft)

        assertEquals(listOf("metadata"), spaces.calls)
        assertEquals(RefusalText.space(SpaceEventRefusal.NotAdmin) to ToastKind.Error, h.toasts.value.single())
    }

    @Test
    fun saveSpace_refusedSpaceUpdate_writesNothingElse() = spacesTest {
        val spaces = fakeSpaces(emptyList())
        spaces.metadataOutcome = Outcome.Refused(SpaceEventRefusal.InvalidName)
        val h = harness(spaces, emptyList())
        val mods = customRole("1")
        val draft = SpaceDraft.of(rolesDetails(mods)).withName("x").coloured(mods.roleId, "#E74C3C")

        stoppedSave(h, draft)

        assertEquals(listOf("space"), spaces.calls)
        assertEquals(RefusalText.space(SpaceEventRefusal.InvalidName) to ToastKind.Error, h.toasts.value.single())
    }

    @Test
    fun saveSpace_refusedCreate_stopsBeforeAnyOtherWrite() = spacesTest {
        val spaces = fakeSpaces(emptyList())
        spaces.createRoleResult = CreateResult.Refused(SpaceEventRefusal.NotAdmin)
        val h = harness(spaces, emptyList())
        val mods = customRole("1")
        val draft = SpaceDraft.of(rolesDetails(mods)).withNewRole(RoleId(Uuid.random()), "New")
            .coloured(mods.roleId, "#E74C3C")

        stoppedSave(h, draft)

        assertEquals(listOf("create"), spaces.calls)
        assertEquals(RefusalText.space(SpaceEventRefusal.NotAdmin) to ToastKind.Error, h.toasts.value.single())
    }

    @Test
    fun saveSpace_stoppedAfterCreatingARole_savingAgainWritesOnlyTheRestUnderTheCreatedId() = spacesTest {
        val spaces = fakeSpaces(emptyList())
        val real = RoleId(Uuid.random())
        spaces.createRoleResult = CreateResult.Created(real)
        spaces.roleOutcome = Outcome.Refused(SpaceEventRefusal.NotAdmin)
        val h = harness(spaces, emptyList())
        val temporary = RoleId(Uuid.random())
        val draft = SpaceDraft.of(rolesDetails()).withName("Chess").withNewRole(temporary, "Mods")
            .withBit(temporary, textRoom, AccessBit.READ, true).withHolder(temporary, bob, true)

        val rebased = stoppedSave(h, draft)
        spaces.roleOutcome = Outcome.Published
        spaces.calls.clear()
        val saved = save(h, rebased)

        assertTrue(saved)
        assertEquals(listOf("access", "assign"), spaces.calls)
        assertEquals(1, spaces.createdRoles.size)
        assertEquals(Triple(textRoom, real, setOf(AccessBit.READ)), spaces.accessSets.last())
        assertEquals(listOf(bob to real), spaces.assigned)
    }

    @Test
    fun saveSpace_stoppedPartWay_rebasedDraftStaysDirtyWithOnlyTheUnwrittenChanges() = spacesTest {
        val spaces = fakeSpaces(emptyList())
        spaces.roleOutcome = Outcome.Refused(SpaceEventRefusal.NotAdmin)
        val h = harness(spaces, emptyList())
        val mods = customRole("1")
        val draft = SpaceDraft.of(rolesDetails(mods)).withName("Chess").coloured(mods.roleId, "#E74C3C")

        val rebased = stoppedSave(h, draft)

        val diff = rebased.diff()
        assertTrue(diff.space.isEmpty())
        assertEquals(listOf(RoleUpdate(mods.roleId, mapOf(SpaceMetadataKeys.COLOUR to "#E74C3C"))), diff.updated)
    }

    @Test
    fun invite_admin_invitesEachTargetAndToastsTheCount() = spacesTest {
        val spaces = fakeSpaces(emptyList())
        val h = harness(spaces, emptyList())
        var done = false

        h.controller.invite(item(), setOf(bob, carol)) { done = true }
        awaitToast(h)

        assertEquals(setOf(bob, carol), spaces.invited.toSet())
        assertTrue(spaces.shared.isEmpty())
        assertEquals(ToastKind.Success, h.toasts.value.single().second)
        assertTrue(done)
    }

    @Test
    fun invite_memberOfOpenSpace_sharesOffers() = spacesTest {
        val spaces = fakeSpaces(emptyList())
        val h = harness(spaces, emptyList())

        h.controller.invite(item(localRole = RoomMemberRole.MEMBER, joinPolicy = JoinPolicy.OPEN), setOf(bob)) { }
        awaitToast(h)

        assertEquals(listOf(bob), spaces.shared)
        assertTrue(spaces.invited.isEmpty())
    }

    @Test
    fun invite_refused_toastsTheRefusalTextOnly() = spacesTest {
        val spaces = fakeSpaces(emptyList())
        spaces.inviteOutcome = Outcome.Refused(SpaceEventRefusal.TargetNotEligible)
        val h = harness(spaces, emptyList())

        h.controller.invite(item(), setOf(bob)) { }
        awaitToast(h)
        awaitIdle(h.controller)

        assertEquals(listOf(RefusalText.space(SpaceEventRefusal.TargetNotEligible) to ToastKind.Error), h.toasts.value)
    }

    @Test
    fun placeRoom_refused_toastsTheRefusalAndStopsTheWrites() = spacesTest {
        // None has an order key yet, so moving the first to the end writes to more than one room.
        val rooms = listOf(textRoom, voiceRoom, RoomId(Uuid.random())).map { linked(roomSpec(it, "room")) }
        val spaces = fakeSpaces(rooms)
        spaces.roomOutcome = Outcome.Refused(SpaceEventRefusal.NotAdmin)
        val h = harness(spaces, rooms)
        runCurrent()
        val space = h.controller.spaces.value.single()
        val slot = RoomSlot(null, rooms.last().item.details.roomId)
        assertTrue(SpaceRoomTree.of(space).place(textRoom, slot).size > 1)
        var settled = false

        h.controller.placeRoom(space, textRoom, slot) { settled = true }
        awaitToast(h)
        awaitIdle(h.controller)

        assertEquals(1, spaces.roomMetadataSets.size)
        assertEquals(listOf(RefusalText.space(SpaceEventRefusal.NotAdmin) to ToastKind.Error), h.toasts.value)
        assertTrue(settled)
    }

    @Test
    fun moveRoomToCategory_refused_doesNotReportDone() = spacesTest {
        val rooms = treeRooms()
        val spaces = fakeSpaces(rooms)
        spaces.roomOutcome = Outcome.Refused(SpaceEventRefusal.NotAdmin)
        val h = harness(spaces, rooms)
        runCurrent()
        var done = false

        h.controller.moveRoomToCategory(h.controller.spaces.value.single(), textRoom, "Games") { done = true }
        awaitToast(h)
        awaitIdle(h.controller)

        assertFalse(done)
    }

    @Test
    fun setRoomArchived_refused_toastsTheRefusal() = spacesTest {
        val rooms = treeRooms()
        val spaces = fakeSpaces(rooms)
        spaces.roomOutcome = Outcome.Refused(SpaceEventRefusal.NotAdmin)
        val h = harness(spaces, rooms)

        h.controller.setRoomArchived(spaceId, textRoom, archived = false)
        awaitToast(h)

        assertEquals(listOf(RefusalText.space(SpaceEventRefusal.NotAdmin) to ToastKind.Error), h.toasts.value)
    }

    @Test
    fun manageMember_resendOffer_invitesAgainAndToastsSuccess() = spacesTest {
        val spaces = fakeSpaces(emptyList())
        val h = harness(spaces, emptyList())

        h.controller.manageMember(spaceId, bob, MemberAction.RESEND_OFFER)
        awaitToast(h)

        assertEquals(listOf(bob), spaces.invited)
        assertTrue(spaces.shared.isEmpty())
        assertEquals(ToastKind.Success, h.toasts.value.single().second)
    }

    @Test
    fun manageMember_refused_toastsTheRefusalText() = spacesTest {
        val spaces = fakeSpaces(emptyList())
        spaces.memberOutcome = Outcome.Refused(SpaceEventRefusal.OwnerIrrevocable)
        val h = harness(spaces, emptyList())

        h.controller.manageMember(spaceId, bob, MemberAction.KICK)
        awaitToast(h)

        assertEquals(
            RefusalText.space(SpaceEventRefusal.OwnerIrrevocable) to ToastKind.Error,
            h.toasts.value.single(),
        )
    }

    @Test
    fun manageMember_refusedResend_doesNotToastSuccess() = spacesTest {
        val spaces = fakeSpaces(emptyList())
        spaces.inviteOutcome = Outcome.Refused(SpaceEventRefusal.TargetNotEligible)
        val h = harness(spaces, emptyList())

        h.controller.manageMember(spaceId, bob, MemberAction.RESEND_OFFER)
        awaitToast(h)

        assertEquals(ToastKind.Error, h.toasts.value.single().second)
    }

    @Test
    fun setSpaceArchived_refused_toastsTheRefusalText() = spacesTest {
        val spaces = fakeSpaces(emptyList())
        spaces.memberOutcome = Outcome.Refused(SpaceEventRefusal.NotOwner)
        val h = harness(spaces, emptyList())

        h.controller.setSpaceArchived(spaceId, true)
        awaitToast(h)

        assertEquals(RefusalText.space(SpaceEventRefusal.NotOwner) to ToastKind.Error, h.toasts.value.single())
    }

    @Test
    fun leaveSpace_refusedWithoutASuccessor_toastsAndDoesNotReportLeft() = spacesTest {
        val spaces = fakeSpaces(emptyList())
        spaces.memberOutcome = Outcome.Refused(SpaceEventRefusal.InvalidSuccessor)
        val h = harness(spaces, emptyList())
        var left = false

        h.controller.leaveSpace(spaceId, null) { left = true }
        awaitToast(h)
        awaitIdle(h.controller)

        assertFalse(left)
        assertEquals(RefusalText.space(SpaceEventRefusal.InvalidSuccessor) to ToastKind.Error, h.toasts.value.single())
    }

    @Test
    fun saveSpace_refusedJoinPolicy_stopsWithItStillToWrite() = spacesTest {
        val spaces = fakeSpaces(emptyList())
        spaces.policyOutcome = Outcome.Refused(SpaceEventRefusal.NotAdmin)
        val h = harness(spaces, emptyList())
        val draft = SpaceDraft.of(rolesDetails()).withName("Chess").withJoinPolicy(JoinPolicy.CLOSED)

        val stopped = stoppedSave(h, draft)

        assertEquals(JoinPolicy.CLOSED, stopped.diff().joinPolicy)
        assertEquals(RefusalText.space(SpaceEventRefusal.NotAdmin) to ToastKind.Error, h.toasts.value.single())
    }
}
