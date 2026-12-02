package org.yapyap.gui.state

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

@OptIn(ExperimentalCoroutinesApi::class)
class ChatControllerJumpTest {
    private val room = RoomId(Uuid.random())
    private val target = MessageId(Uuid.random())
    private val errors = mutableListOf<String>()

    private fun TestScope.controllerOf(messaging: FakeMessagingService) =
        ChatController(backgroundScope, messaging, room, { AccountId("me") }, { null }) { errors += it }

    private fun TestScope.started(messaging: FakeMessagingService) = controllerOf(messaging).also {
        it.start()
        runCurrent()
    }

    private fun text(id: MessageId) =
        MessageDisplayItem.Text(id, AccountId("bob"), Instant.fromEpochMilliseconds(0), "hi", emptyList())

    @Test
    fun jumpTo_loadedMessage_onlyScrollsAndHighlightsIt() = runTest {
        val messaging = FakeMessagingService()
        val controller = started(messaging)
        messaging.window.items.value = listOf(text(target))
        runCurrent()

        controller.jumpTo(target)
        runCurrent()

        assertEquals(emptyList(), messaging.window.jumps)
        assertEquals(target, controller.state.value.scrollTarget)
        assertEquals(target, controller.state.value.highlighted)
    }

    @Test
    fun jumpTo_messageNotLoaded_reloadsTheWindowAroundIt() = runTest {
        val messaging = FakeMessagingService()
        val controller = started(messaging)

        controller.jumpTo(target)
        runCurrent()

        assertEquals(listOf<MessageId?>(target), messaging.window.jumps)
        assertEquals(target, controller.state.value.scrollTarget)
        assertEquals(emptyList(), errors)
    }

    @Test
    fun jumpTo_messageTheWindowCannotShow_reportsItAndScrollsNowhere() = runTest {
        val messaging = FakeMessagingService()
        messaging.window.jumpResult = false
        val controller = started(messaging)

        controller.jumpTo(target)
        runCurrent()

        assertEquals(1, errors.size)
        assertNull(controller.state.value.scrollTarget)
        assertNull(controller.state.value.highlighted)
    }

    @Test
    fun jumpTo_beforeTheWindowIsOpen_waitsForIt() = runTest {
        val messaging = FakeMessagingService()
        val controller = controllerOf(messaging)

        controller.jumpTo(target)
        runCurrent()
        assertEquals(emptyList(), messaging.window.jumps)

        controller.start()
        runCurrent()

        assertEquals(listOf<MessageId?>(target), messaging.window.jumps)
        assertEquals(target, controller.state.value.scrollTarget)
    }

    @Test
    fun highlight_fadesAfterAFewSeconds_andScrolledClearsTheTarget() = runTest {
        val messaging = FakeMessagingService()
        val controller = started(messaging)
        controller.jumpTo(target)
        runCurrent()

        controller.scrolled()
        advanceTimeBy(4.seconds)
        runCurrent()

        assertNull(controller.state.value.scrollTarget)
        assertNull(controller.state.value.highlighted)
    }

    @Test
    fun jumpToPresent_reloadsTheLatestMessages() = runTest {
        val messaging = FakeMessagingService()
        val controller = started(messaging)

        controller.jumpToPresent()
        runCurrent()

        assertEquals(listOf<MessageId?>(null), messaging.window.jumps)
    }

    @Test
    fun loadNewer_whileNewerMessagesExist_readsAPage() = runTest {
        val messaging = FakeMessagingService()
        val controller = started(messaging)
        messaging.window.moreNewer.value = true
        runCurrent()

        controller.loadNewer()
        runCurrent()

        assertEquals(1, messaging.window.newerLoads)
    }

    @Test
    fun loadNewer_atThePresent_readsNothing() = runTest {
        val messaging = FakeMessagingService()
        val controller = started(messaging)

        controller.loadNewer()
        runCurrent()

        assertEquals(0, messaging.window.newerLoads)
    }
}
