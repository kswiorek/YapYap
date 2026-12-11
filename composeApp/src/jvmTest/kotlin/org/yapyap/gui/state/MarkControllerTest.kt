package org.yapyap.gui.state

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.runtime.message.MarkResult
import org.yapyap.orchestrator.runtime.message.SendRefusal
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

@OptIn(ExperimentalCoroutinesApi::class)
class MarkControllerTest {
    private val room = RoomId(Uuid.random())
    private val target = MessageId(Uuid.random())
    private val errors = mutableListOf<String>()
    private val messaging = FakeMessagingService()

    private fun TestScope.controller() = MarkController(backgroundScope, messaging, room) { errors += it }

    private fun TestScope.passWindow() {
        advanceTimeBy(3_100)
        runCurrent()
    }

    @Test
    fun setReaction_addedThenTakenBackInsideTheWindow_publishesNothing() = runTest {
        val controller = controller()

        controller.setReaction(target, "a", add = true, published = false)
        advanceTimeBy(1_000)
        controller.setReaction(target, "a", add = false, published = false)
        passWindow()

        assertTrue(messaging.markCalls.isEmpty())
        assertTrue(controller.marks.value.isEmpty())
    }

    @Test
    fun setReaction_singleAdd_publishesOneAddAfterTheWindowOnly() = runTest {
        val controller = controller()

        controller.setReaction(target, "a", add = true, published = false)
        advanceTimeBy(2_000)
        runCurrent()
        assertTrue(messaging.markCalls.isEmpty())
        passWindow()

        assertEquals(listOf(FakeMessagingService.MarkCall(target, "a", true)), messaging.markCalls)
    }

    @Test
    fun setReaction_ofAnExistingReaction_publishesTheRemoval() = runTest {
        val controller = controller()

        controller.setReaction(target, "a", add = false, published = true)
        passWindow()

        assertEquals(listOf(FakeMessagingService.MarkCall(target, "a", false)), messaging.markCalls)
    }

    @Test
    fun setReaction_beforeTheWindowEnds_showsTheWishAtOnce() = runTest {
        val controller = controller()

        controller.setReaction(target, "a", add = true, published = false)

        assertEquals(true, controller.marks.value[MarkKey.Reaction(target, "a")]?.desired)
    }

    @Test
    fun setReaction_afterBeingPublished_isNotPublishedTwice() = runTest {
        val controller = controller()
        controller.setReaction(target, "a", add = true, published = false)
        passWindow()

        controller.flushAll()

        assertEquals(1, messaging.markCalls.size)
    }

    @Test
    fun setReaction_afterBeingPublished_dropsTheWishOnceTheCoreCaughtUp() = runTest {
        val controller = controller()
        controller.setReaction(target, "a", add = true, published = false)

        passWindow()
        passWindow()

        assertNull(controller.marks.value[MarkKey.Reaction(target, "a")])
    }

    @Test
    fun setReaction_takenBackWhileBeingSettled_publishesTheRemoval() = runTest {
        val controller = controller()
        controller.setReaction(target, "a", add = true, published = false)
        passWindow()

        controller.setReaction(target, "a", add = false, published = true)
        passWindow()

        assertEquals(
            listOf(FakeMessagingService.MarkCall(target, "a", true), FakeMessagingService.MarkCall(target, "a", false)),
            messaging.markCalls,
        )
    }

    @Test
    fun dispose_publishesWhatIsStillWaiting() = runTest {
        val controller = controller()
        controller.setReaction(target, "a", add = true, published = false)

        controller.dispose()
        runCurrent()

        assertEquals(listOf(FakeMessagingService.MarkCall(target, "a", true)), messaging.markCalls)
    }

    @Test
    fun dispose_afterAnUndoneChange_publishesNothing() = runTest {
        val controller = controller()
        controller.setReaction(target, "a", add = true, published = false)
        controller.setReaction(target, "a", add = false, published = false)

        controller.dispose()
        passWindow()

        assertTrue(messaging.markCalls.isEmpty())
    }

    @Test
    fun setPin_publishesThroughPin() = runTest {
        val controller = controller()

        controller.setPin(target, add = true, published = false)
        passWindow()

        assertEquals(listOf(FakeMessagingService.MarkCall(target, null, true)), messaging.markCalls)
    }

    @Test
    fun setPin_toggledTwiceInsideTheWindow_publishesNothing() = runTest {
        val controller = controller()

        controller.setPin(target, add = true, published = false)
        controller.setPin(target, add = false, published = false)
        passWindow()

        assertTrue(messaging.markCalls.isEmpty())
    }

    @Test
    fun flush_refusedByTheCore_reportsItAndDropsTheWish() = runTest {
        messaging.markResult = MarkResult.Refused(SendRefusal.NotPermitted)
        val controller = controller()

        controller.setPin(target, add = true, published = false)
        passWindow()

        assertEquals(1, errors.size)
        assertNull(controller.marks.value[MarkKey.Pin(target)])
    }
}
