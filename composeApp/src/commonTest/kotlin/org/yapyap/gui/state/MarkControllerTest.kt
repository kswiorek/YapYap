@file:OptIn(ExperimentalCoroutinesApi::class)

package org.yapyap.gui.state

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

class MarkControllerTest {

    private fun TestScope.fixture() = MarkFixture(this)

    @Test
    fun setReaction_addedThenTakenBackInsideTheWindow_publishesNothing() = runTest {
        val f = fixture()

        f.controller.setReaction(f.target, "a", add = true, published = false)
        advanceTimeBy(1_000)
        f.controller.setReaction(f.target, "a", add = false, published = false)
        f.passWindow()

        assertTrue(f.messaging.markCalls.isEmpty())
        assertTrue(f.controller.marks.value.isEmpty())
    }

    @Test
    fun setReaction_singleAdd_publishesOneAddAfterTheWindowOnly() = runTest {
        val f = fixture()

        f.controller.setReaction(f.target, "a", add = true, published = false)
        advanceTimeBy(2_000)
        runCurrent()
        assertTrue(f.messaging.markCalls.isEmpty())
        f.passWindow()

        assertEquals(listOf(FakeMessagingService.MarkCall(f.target, "a", true)), f.messaging.markCalls)
    }

    @Test
    fun setReaction_ofAnExistingReaction_publishesTheRemoval() = runTest {
        val f = fixture()

        f.controller.setReaction(f.target, "a", add = false, published = true)
        f.passWindow()

        assertEquals(listOf(FakeMessagingService.MarkCall(f.target, "a", false)), f.messaging.markCalls)
    }

    @Test
    fun setReaction_beforeTheWindowEnds_showsTheWishAtOnce() = runTest {
        val f = fixture()

        f.controller.setReaction(f.target, "a", add = true, published = false)

        assertEquals(true, f.controller.marks.value[MarkKey.Reaction(f.target, "a")]?.desired)
    }

    @Test
    fun setReaction_afterBeingPublished_isNotPublishedTwice() = runTest {
        val f = fixture()
        f.controller.setReaction(f.target, "a", add = true, published = false)
        f.passWindow()

        f.controller.flushAll()

        assertEquals(1, f.messaging.markCalls.size)
    }

    @Test
    fun setReaction_afterBeingPublished_dropsTheWishOnceTheCoreCaughtUp() = runTest {
        val f = fixture()
        f.controller.setReaction(f.target, "a", add = true, published = false)

        f.passWindow()
        f.passWindow()

        assertNull(f.controller.marks.value[MarkKey.Reaction(f.target, "a")])
    }

    @Test
    fun setReaction_takenBackWhileBeingSettled_publishesTheRemoval() = runTest {
        val f = fixture()
        f.controller.setReaction(f.target, "a", add = true, published = false)
        f.passWindow()

        f.controller.setReaction(f.target, "a", add = false, published = true)
        f.passWindow()

        assertEquals(
            listOf(FakeMessagingService.MarkCall(f.target, "a", true), FakeMessagingService.MarkCall(f.target, "a", false)),
            f.messaging.markCalls,
        )
    }

    @Test
    fun dispose_publishesWhatIsStillWaiting() = runTest {
        val f = fixture()
        f.controller.setReaction(f.target, "a", add = true, published = false)

        f.controller.dispose()
        runCurrent()

        assertEquals(listOf(FakeMessagingService.MarkCall(f.target, "a", true)), f.messaging.markCalls)
    }

    @Test
    fun dispose_afterAnUndoneChange_publishesNothing() = runTest {
        val f = fixture()
        f.controller.setReaction(f.target, "a", add = true, published = false)
        f.controller.setReaction(f.target, "a", add = false, published = false)

        f.controller.dispose()
        f.passWindow()

        assertTrue(f.messaging.markCalls.isEmpty())
    }

    @Test
    fun setPin_publishesThroughPin() = runTest {
        val f = fixture()

        f.controller.setPin(f.target, add = true, published = false)
        f.passWindow()

        assertEquals(listOf(FakeMessagingService.MarkCall(f.target, null, true)), f.messaging.markCalls)
    }

    @Test
    fun setPin_toggledTwiceInsideTheWindow_publishesNothing() = runTest {
        val f = fixture()

        f.controller.setPin(f.target, add = true, published = false)
        f.controller.setPin(f.target, add = false, published = false)
        f.passWindow()

        assertTrue(f.messaging.markCalls.isEmpty())
    }
}
