package org.yapyap.gui.screens.shell

import kotlinx.coroutines.Job
import org.yapyap.gui.state.Mark
import org.yapyap.gui.state.MarkKey
import org.yapyap.orchestrator.runtime.message.ReactionSummary
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

class ReactionChipsTest {
    private val me = AccountId("me")
    private val other = AccountId("other")
    private val target = MessageId(Uuid.random())

    private fun mark(key: String, desired: Boolean) =
        MarkKey.Reaction(target, key) to Mark(baseline = !desired, desired = desired, timer = Job())

    @Test
    fun reactionsWithMarks_aPendingAdd_countsMeIn() {
        val shown = reactionsWithMarks(
            listOf(ReactionSummary("a", listOf(other), includesMe = false)),
            mapOf(mark("a", true)), target, me,
        )

        assertEquals(ReactionSummary("a", listOf(other, me), includesMe = true), shown.single())
    }

    @Test
    fun reactionsWithMarks_aPendingAddOfANewKey_appendsAChip() {
        val shown = reactionsWithMarks(emptyList(), mapOf(mark("b", true)), target, me)

        assertEquals(listOf(ReactionSummary("b", listOf(me), includesMe = true)), shown)
    }

    @Test
    fun reactionsWithMarks_aPendingRemovalOfTheLastReaction_dropsTheChip() {
        val shown = reactionsWithMarks(
            listOf(ReactionSummary("a", listOf(me), includesMe = true)),
            mapOf(mark("a", false)), target, me,
        )

        assertTrue(shown.isEmpty())
    }

    @Test
    fun reactionsWithMarks_aMarkOfAnotherMessage_changesNothing() {
        val reactions = listOf(ReactionSummary("a", listOf(other), includesMe = false))
        val foreign = MarkKey.Reaction(MessageId(Uuid.random()), "a") to Mark(false, true, Job())

        assertEquals(reactions, reactionsWithMarks(reactions, mapOf(foreign), target, me))
    }
}
