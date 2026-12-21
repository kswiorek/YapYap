package org.yapyap.gui.copy

import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.runtime.friend.FriendRefusal
import org.yapyap.orchestrator.runtime.globalevent.GlobalEventRefusal
import org.yapyap.orchestrator.runtime.message.SendRefusal
import org.yapyap.orchestrator.runtime.onboarding.InviteDefect
import org.yapyap.orchestrator.runtime.onboarding.SponsorRefusal
import org.yapyap.orchestrator.runtime.push.PushGatewayConfigRefusal
import org.yapyap.orchestrator.runtime.room.CreateRoomRefusal
import org.yapyap.orchestrator.runtime.room.RoomEventRefusal
import org.yapyap.orchestrator.runtime.space.SpaceEventRefusal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RefusalTextTest {
    @Test
    fun send_everyRefusal_hasText() = runTest {
        listOf(
            SendRefusal.NotMember,
            SendRefusal.TooLarge,
            SendRefusal.HistoryIncomplete,
            SendRefusal.FileUnreadable,
            SendRefusal.NoSpace,
            SendRefusal.SendFailed,
            SendRefusal.NotPermitted,
        ).forEach { assertTrue(RefusalText.send(it).isNotBlank(), "$it") }
    }

    @Test
    fun send_tooLarge_namesTheOverage() = runTest {
        assertTrue("42" in RefusalText.send(SendRefusal.TooLarge, overBy = 42))
    }

    @Test
    fun createRoom_everyRefusal_hasText() = runTest {
        CreateRoomRefusal.entries.forEach { assertTrue(RefusalText.createRoom(it).isNotBlank(), "$it") }
    }

    @Test
    fun roomEvent_everyRefusal_hasText() = runTest {
        listOf(
            RoomEventRefusal.RoomNotFound,
            RoomEventRefusal.NotAdmin,
            RoomEventRefusal.NotMember,
            RoomEventRefusal.UnknownMember,
            RoomEventRefusal.InvalidSuccessor,
            RoomEventRefusal.OwnerIrrevocable,
            RoomEventRefusal.SpaceRoom,
            RoomEventRefusal.NotReady,
        ).forEach { assertTrue(RefusalText.roomEvent(it).isNotBlank(), "$it") }
    }

    @Test
    fun friend_everyRefusal_hasText() = runTest {
        FriendRefusal.entries.forEach { assertTrue(RefusalText.friend(it).isNotBlank(), "$it") }
    }

    @Test
    fun space_everyRefusal_hasText() = runTest {
        listOf(
            SpaceEventRefusal.SpaceNotFound,
            SpaceEventRefusal.RoomNotFound,
            SpaceEventRefusal.RoleNotFound,
            SpaceEventRefusal.NotMember,
            SpaceEventRefusal.Banned,
            SpaceEventRefusal.NotAdmin,
            SpaceEventRefusal.NotOwner,
            SpaceEventRefusal.UnknownAccount,
            SpaceEventRefusal.TargetNotEligible,
            SpaceEventRefusal.OwnerIrrevocable,
            SpaceEventRefusal.InvalidSuccessor,
            SpaceEventRefusal.InvalidName,
            SpaceEventRefusal.InvalidMetadata,
            SpaceEventRefusal.InvalidRoomType,
            SpaceEventRefusal.SpaceClosed,
            SpaceEventRefusal.OfferNotFound,
            SpaceEventRefusal.HistoryIncomplete,
        ).forEach { assertTrue(RefusalText.space(it).isNotBlank(), "$it") }
    }

    @Test
    fun global_everyRefusal_hasText() = runTest {
        listOf(
            GlobalEventRefusal.NotAdmin,
            GlobalEventRefusal.NotReady,
            GlobalEventRefusal.TargetNotFound,
            GlobalEventRefusal.NotOwnDevice,
            GlobalEventRefusal.OnboardingActive,
            GlobalEventRefusal.InvalidSuccessor,
            GlobalEventRefusal.OwnerIrrevocable,
            GlobalEventRefusal.RecoveryKeyRequired,
            GlobalEventRefusal.TargetNotEligible,
            GlobalEventRefusal.SelfServiceRequired,
        ).forEach { assertTrue(RefusalText.global(it).isNotBlank(), "$it") }
    }

    @Test
    fun pushGateway_everyRefusal_hasText_aPublishRefusalTheGlobalOne() = runTest {
        listOf(
            PushGatewayConfigRefusal.NotOnboarded,
            PushGatewayConfigRefusal.InvalidFcmConfig,
            PushGatewayConfigRefusal.InvalidServiceAccountJson,
            PushGatewayConfigRefusal.ProjectIdMismatch,
            PushGatewayConfigRefusal.KeyringUnavailable,
        ).forEach { assertTrue(RefusalText.pushGateway(it).isNotBlank(), "$it") }
        assertEquals(
            RefusalText.global(GlobalEventRefusal.NotReady),
            RefusalText.pushGateway(PushGatewayConfigRefusal.PublishFailed(GlobalEventRefusal.NotReady)),
        )
    }

    @Test
    fun sponsor_everyRefusal_hasText() = runTest {
        listOf(
            SponsorRefusal.SponsorNotAdmin,
            SponsorRefusal.SponsorNotReady,
            SponsorRefusal.MalformedInvite(InviteDefect.entries.first()),
        ).forEach { assertTrue(RefusalText.sponsor(it).isNotBlank(), "$it") }
    }

    @Test
    fun roomEvent_notAdmin_matchesGlobalNotAdmin() = runTest {
        assertEquals(RefusalText.roomEvent(RoomEventRefusal.NotAdmin), RefusalText.global(GlobalEventRefusal.NotAdmin))
    }
}
