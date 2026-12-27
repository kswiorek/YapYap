@file:OptIn(ExperimentalCoroutinesApi::class)

package org.yapyap.gui.state

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.protocol.MessageId

class ChatControllerJumpTest {

    private val target = MessageId(Uuid.random())

    private fun TestScope.fixture() = ChatFixture(this)

    @Test
    fun jumpTo_loadedMessage_onlyScrollsAndHighlightsIt() = runTest {
        val f = fixture()
        val controller = f.started()
        f.messaging.window.items.value = listOf(RoomFixtures.text(id = target))
        runCurrent()

        controller.jumpTo(target)
        runCurrent()

        assertEquals(emptyList(), f.messaging.window.jumps)
        assertEquals(target, controller.state.value.scrollTarget)
        assertEquals(target, controller.state.value.highlighted)
    }

    @Test
    fun jumpTo_messageNotLoaded_reloadsTheWindowAroundIt() = runTest {
        val f = fixture()
        val controller = f.started()

        controller.jumpTo(target)
        runCurrent()

        assertEquals(listOf<MessageId?>(target), f.messaging.window.jumps)
        assertEquals(target, controller.state.value.scrollTarget)
        assertEquals(emptyList(), f.errors.all)
    }

    @Test
    fun jumpTo_beforeTheWindowIsOpen_waitsForIt() = runTest {
        val f = fixture()
        val controller = f.controller()

        controller.jumpTo(target)
        runCurrent()
        assertEquals(emptyList(), f.messaging.window.jumps)

        controller.start()
        runCurrent()

        assertEquals(listOf<MessageId?>(target), f.messaging.window.jumps)
        assertEquals(target, controller.state.value.scrollTarget)
    }

    @Test
    fun highlight_fadesAfterAFewSeconds_andScrolledClearsTheTarget() = runTest {
        val f = fixture()
        val controller = f.started()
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
        val f = fixture()
        val controller = f.started()

        controller.jumpToPresent()
        runCurrent()

        assertEquals(listOf<MessageId?>(null), f.messaging.window.jumps)
    }

    @Test
    fun loadNewer_whileNewerMessagesExist_readsAPage() = runTest {
        val f = fixture()
        val controller = f.started()
        f.messaging.window.moreNewer.value = true
        runCurrent()

        controller.loadNewer()
        runCurrent()

        assertEquals(1, f.messaging.window.newerLoads)
    }

    @Test
    fun loadNewer_atThePresent_readsNothing() = runTest {
        val f = fixture()
        val controller = f.started()

        controller.loadNewer()
        runCurrent()

        assertEquals(0, f.messaging.window.newerLoads)
    }
}
