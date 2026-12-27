package org.yapyap.orchestrator.message

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import org.yapyap.orchestrator.dag.MessageAuthorization
import org.yapyap.orchestrator.fold.room.RoomStateChange
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.orchestrator.runtime.message.ReactionSummary
import org.yapyap.orchestrator.runtime.message.SendRefusal
import org.yapyap.persistence.FixtureDevicePeerId
import org.yapyap.persistence.maskOf
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MarkOp
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

/** Reactions and pins. */
class DefaultMessagingServiceMarksTest {
    private val controlRoomRoles = listOf(RoomMemberRole.OWNER, RoomMemberRole.ADMIN, RoomMemberRole.MEMBER)

    @Test
    fun reactAndPin_controlRoom_areRefusedNotPermittedForEveryRole() = messagingTest {
        val target = MessageId(Uuid.random())
        for (role in controlRoomRoles) {
            val control = controlRoom(role)

            assertEquals(
                Outcome.Refused(SendRefusal.NotPermitted),
                service.react(control, target, "+1", add = true),
                "react as $role",
            )
            assertEquals(
                Outcome.Refused(SendRefusal.NotPermitted),
                service.pin(control, target, add = true),
                "pin as $role",
            )
        }
        assertTrue(roomEvents.pins.isEmpty())
    }

    @Test
    fun react_localWithoutReact_isRefusedNotPermitted() = messagingTest {
        world.grant(localAccount, maskOf(AccessBit.READ, AccessBit.WRITE))

        val result = service.react(roomId, MessageId(Uuid.random()), "+1", add = true)

        assertEquals(Outcome.Refused(SendRefusal.NotPermitted), result)
        assertTrue(stored().isEmpty())
        assertTrue(sentTargets.isEmpty())
    }

    @Test
    fun pin_memberHoldingPin_publishesThroughProjector() = messagingTest {
        world.grant(localAccount, maskOf(AccessBit.READ, AccessBit.PIN))
        val target = MessageId(Uuid.random())

        val result = service.pin(roomId, target, add = true)

        assertEquals(Outcome.Published, result)
        assertEquals(listOf(Triple(roomId, target, MarkOp.ADD)), roomEvents.pins)
    }

    @Test
    fun react_member_appendsAndFansOut() = messagingTest {
        val target = seedText(remoteAccount, "hi", tick = 1L)

        val result = service.react(roomId, target.messageId, "+1", add = true)

        assertEquals(Outcome.Published, result)
        val reaction =
            stored().filterIsInstance<DagPayload.Reaction>().single()
        assertEquals(target.messageId, reaction.target)
        assertEquals("+1", reaction.key)
        assertEquals(MarkOp.ADD, reaction.op)
        assertEquals(setOf(localAccount, remoteAccount), sentTargets.toSet())
        assertTrue(carrier.sent.none { it.wakePhones }, "a reaction wakes nobody")
    }

    @Test
    fun react_removedMember_isRefusedNotMember() = messagingTest {
        world.rooms.removeMember(roomId, localAccount)

        val result = service.react(roomId, MessageId(Uuid.random()), "+1", add = true)

        assertEquals(Outcome.Refused(SendRefusal.NotMember), result)
        assertTrue(stored().isEmpty())
        assertTrue(sentTargets.isEmpty())
    }

    @Test
    fun react_keyOver64Bytes_isRefusedTooLarge() = messagingTest {
        val result = service.react(roomId, MessageId(Uuid.random()), "x".repeat(65), add = true)

        assertEquals(Outcome.Refused(SendRefusal.TooLarge), result)
        assertTrue(stored().isEmpty())
    }

    @Test
    fun pin_nonAdmin_isRefusedNotPermitted() = messagingTest {
        val result = service.pin(roomId, MessageId(Uuid.random()), add = true)

        assertEquals(Outcome.Refused(SendRefusal.NotPermitted), result)
        assertTrue(roomEvents.pins.isEmpty())
        assertTrue(stored().isEmpty())
        assertTrue(sentTargets.isEmpty())
    }

    @Test
    fun pin_admin_publishesThroughProjector() = messagingTest {
        world.join(localAccount, role = RoomMemberRole.ADMIN, mask = maskOf(*AccessBit.entries.toTypedArray()))
        val target = MessageId(Uuid.random())

        val result = service.pin(roomId, target, add = false)

        assertEquals(Outcome.Published, result)
        assertEquals(listOf(Triple(roomId, target, MarkOp.REMOVE)), roomEvents.pins)
    }

    @Test
    fun openRoom_page_carriesReactionSummaries() = messagingTest {
        val target = seedText(remoteAccount, "hi", tick = 1L)
        seedReaction(remoteAccount, target.messageId, "+1", tick = 2L)
        seedReaction(localAccount, target.messageId, "+1", tick = 3L)
        seedReaction(remoteAccount, target.messageId, "heart", tick = 4L)

        val window = service.openRoom(roomId, initialPageSize = 10)
        advanceUntilIdle()

        val item = window.displayItems.value.single() as MessageDisplayItem.Text
        assertEquals(
            listOf(
                ReactionSummary("+1", listOf(remoteAccount, localAccount), includesMe = true),
                ReactionSummary("heart", listOf(remoteAccount), includesMe = false),
            ),
            item.reactions,
        )
        assertFalse(item.pinned)
        window.close()
    }

    @Test
    fun window_reactionIngest_updatesTargetItem() = messagingTest {
        val target = seedText(localAccount, "hi", tick = 1L)
        val window = service.openRoom(roomId, initialPageSize = 10)
        advanceUntilIdle()
        assertTrue((window.displayItems.value.single() as MessageDisplayItem.Text).reactions.isEmpty())

        val reaction = DagPayload.Reaction(
            messageId = MessageId(Uuid.random()),
            roomId = roomId,
            senderAccountId = remoteAccount,
            authorDeviceId = FixtureDevicePeerId,
            prevIds = listOf(target.messageId),
            createdAt = epochSeconds(1_000_500L),
            target = target.messageId,
            key = "+1",
            op = MarkOp.ADD,
            authorSignature = byteArrayOf(0x01, 0x02, 0x03),
        )
        receive(reaction)
        advanceUntilIdle()

        val items = window.displayItems.value
        assertEquals(1, items.size)
        assertEquals(
            listOf(ReactionSummary("+1", listOf(remoteAccount), includesMe = false)),
            (items.single() as MessageDisplayItem.Text).reactions,
        )
        window.close()
    }

    @Test
    fun window_authorizationChanged_updatesPinnedFlag() = messagingTest {
        val target = seedText(remoteAccount, "hi", tick = 1L)
        val pin = seedPin(localAccount, target.messageId, tick = 2L)
        val window = service.openRoom(roomId, initialPageSize = 10)
        advanceUntilIdle()
        assertFalse((window.displayItems.value.single() as MessageDisplayItem.Text).pinned)

        world.messages.updateAuthorizationNow(listOf(pin.messageId), MessageAuthorization.VALID)
        roomEvents.stateChanges.emit(RoomStateChange.AuthorizationChanged(roomId))
        advanceUntilIdle()

        assertTrue((window.displayItems.value.single() as MessageDisplayItem.Text).pinned)
        window.close()
    }

    @Test
    fun pinsChanged_authorizationChanged_emitsTheRoom() = messagingTest {
        val changed = mutableListOf<RoomId>()
        val collector = backgroundScope.launch { service.pinsChanged.collect { changed += it } }

        roomEvents.stateChanges.emit(RoomStateChange.AuthorizationChanged(roomId))
        advanceUntilIdle()

        assertEquals(listOf(roomId), changed)
        collector.cancel()
    }

    @Test
    fun pinned_listsOnlyValidPins() = messagingTest {
        val first = seedText(remoteAccount, "first", tick = 1L)
        val second = seedText(remoteAccount, "second", tick = 2L)
        val third = seedText(remoteAccount, "third", tick = 3L)
        val validPin = seedPin(localAccount, third.messageId, tick = 4L)
        seedPin(remoteAccount, second.messageId, tick = 5L)
        val olderValidPin = seedPin(localAccount, first.messageId, tick = 6L)
        world.messages.updateAuthorizationNow(listOf(validPin.messageId, olderValidPin.messageId), MessageAuthorization.VALID)

        val pinned = service.pinned(roomId)

        assertEquals(listOf("third", "first"), pinned.map { (it as MessageDisplayItem.Text).text })
        assertTrue(pinned.all { (it as MessageDisplayItem.Text).pinned })
    }
}
