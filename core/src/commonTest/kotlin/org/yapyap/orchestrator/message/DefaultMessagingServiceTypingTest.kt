package org.yapyap.orchestrator.message

import kotlinx.coroutines.test.advanceUntilIdle
import org.yapyap.persistence.maskOf
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.routing.router.TypingIndicatorEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/** Typing indicators, both directions. */
class DefaultMessagingServiceTypingTest {
    private val controlRoomRoles = listOf(RoomMemberRole.OWNER, RoomMemberRole.ADMIN, RoomMemberRole.MEMBER)

    @Test
    fun typingIndicator_fromRemovedOrStranger_ignored() = messagingTest {
        // Sanity: an ACTIVE member's typing registers (then expires via idle-timeout).
        carrier.typingIndicators.emit(TypingIndicatorEvent(remoteAccount, roomId, 3600.seconds, clock.now()))
        passTime(7201.seconds)
        assertTrue(service.typingState.value[roomId].isNullOrEmpty())

        // A removed member's typing is ignored — never registers (its idle-timeout
        // would only fire 2h after receipt, so absence here means ignored, not expired).
        world.remove(remoteAccount, at = MessageId(Uuid.random()))
        carrier.typingIndicators.emit(TypingIndicatorEvent(remoteAccount, roomId, 3600.seconds, clock.now()))
        passTime(1.seconds)
        assertTrue(service.typingState.value[roomId].isNullOrEmpty())

        // A never-member's typing is ignored too.
        carrier.typingIndicators.emit(TypingIndicatorEvent(stranger, roomId, 3600.seconds, clock.now()))
        passTime(1.seconds)
        assertTrue(service.typingState.value[roomId].isNullOrEmpty())
    }

    @Test
    fun setTyping_controlRoom_announcesNothingForEveryRole() = messagingTest {
        for (role in controlRoomRoles) {
            val control = controlRoom(role)

            service.setTyping(control, true)
            advanceUntilIdle()

            assertTrue(carrier.typing.isEmpty(), "role $role")
        }
    }

    @Test
    fun typingIndicator_inControlRoom_isDropped() = messagingTest {
        val control = controlRoom(RoomMemberRole.OWNER)

        carrier.typingIndicators.emit(TypingIndicatorEvent(remoteAccount, control, 3600.seconds, clock.now()))
        passTime(1.seconds)

        assertTrue(service.typingState.value[control].isNullOrEmpty())
    }

    @Test
    fun setTyping_withWrite_announcesToTheRoom() = messagingTest {
        service.setTyping(roomId, true)
        advanceUntilIdle()

        assertEquals(listOf(roomId), carrier.typing.map { it.second })
        service.setTyping(roomId, false)
    }

    @Test
    fun setTyping_withoutWrite_announcesNothing() = messagingTest {
        world.grant(localAccount, maskOf(AccessBit.READ, AccessBit.REACT))

        service.setTyping(roomId, true)
        advanceUntilIdle()

        assertTrue(carrier.typing.isEmpty())
    }

    @Test
    fun typingIndicator_fromSenderWithoutWrite_isDropped() = messagingTest {
        world.grant(remoteAccount, maskOf(AccessBit.READ, AccessBit.REACT))

        carrier.typingIndicators.emit(TypingIndicatorEvent(remoteAccount, roomId, 3600.seconds, clock.now()))
        passTime(1.seconds)

        assertTrue(service.typingState.value[roomId].isNullOrEmpty())
    }

    @Test
    fun typingIndicator_fromSenderWithWrite_isShown() = messagingTest {
        carrier.typingIndicators.emit(TypingIndicatorEvent(remoteAccount, roomId, 3600.seconds, clock.now()))
        passTime(1.seconds)

        assertEquals(setOf(remoteAccount), service.typingState.value[roomId])
    }
}
