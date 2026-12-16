package org.yapyap.gui.state

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant
import kotlin.uuid.Uuid

@OptIn(ExperimentalCoroutinesApi::class)
class PinnedControllerTest {
    private val room = RoomId(Uuid.random())
    private val messaging = FakeMessagingService()
    private val pinnedId = MessageId(Uuid.random())

    private fun text(id: MessageId) =
        MessageDisplayItem.Text(id, AccountId("a"), Instant.fromEpochMilliseconds(0), "hi", emptyList(), pinned = true)

    private fun TestScope.controller() = PinnedController(backgroundScope, messaging, room) {}

    @Test
    fun refresh_readsThePinnedMessagesOfTheRoom() = runTest {
        messaging.pinnedItems = listOf(text(pinnedId))
        val controller = controller()

        controller.refresh()
        runCurrent()

        assertEquals(listOf(pinnedId), controller.items.value.map { it.messageId })
    }

    @Test
    fun pinsChanged_forTheRoom_readsTheListAgain() = runTest {
        val controller = controller()
        controller.start()
        runCurrent()

        messaging.pinnedItems = listOf(text(pinnedId))
        messaging.pinChanges.emit(room)
        runCurrent()

        assertEquals(1, messaging.pinnedReads)
        assertEquals(listOf(pinnedId), controller.items.value.map { it.messageId })
    }

    @Test
    fun pinsChanged_forAnotherRoomOrAfterDispose_doesNotRead() = runTest {
        val controller = controller()
        controller.start()
        runCurrent()

        messaging.pinChanges.emit(RoomId(Uuid.random()))
        runCurrent()
        controller.dispose()
        messaging.pinChanges.emit(room)
        runCurrent()

        assertEquals(0, messaging.pinnedReads)
    }
}
