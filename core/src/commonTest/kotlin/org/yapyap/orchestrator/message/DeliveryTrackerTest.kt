@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
package org.yapyap.orchestrator.message

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.runtime.message.DeliveryTracker
import org.yapyap.orchestrator.runtime.message.MessageDelivery
import org.yapyap.persistence.ChatWorld
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.routing.router.MessageAck
import org.yapyap.routing.router.PingFrontiers
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.RecordingMessageCarrier
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DeliveryTrackerTest {

    private val world = ChatWorld()
    private val localAccount = world.me
    private val remoteAccount = AccountId("tracker-remote")
    private val roomId = world.room

    private val carrier = RecordingMessageCarrier()
    private val tracker = DeliveryTracker(
        carrier,
        world.messages,
        world.deliveries,
        FakeIdentities(localAccountId = localAccount),
        MutableStateFlow(OrchestratorConfig()),
    )

    @AfterTest
    fun closeDb() = world.close()

    private suspend fun message(sender: AccountId, prevIds: List<MessageId> = emptyList()): DagPayload.Text =
        world.store(world.text(sender, prevIds))

    private fun TestScope.started(): MutableList<MessageDelivery> {
        val updates = mutableListOf<MessageDelivery>()
        tracker.start(backgroundScope)
        backgroundScope.launch { tracker.updates.collect { updates += it } }
        return updates
    }

    @Test
    fun pushAck_forOwnMessage_isRecordedOnce() = runTest(UnconfinedTestDispatcher()) {
        val updates = started()
        val own = message(localAccount)

        repeat(2) { carrier.deliveries.emit(MessageAck(own.messageId, remoteAccount)) }

        assertEquals(setOf(remoteAccount), tracker.deliveredTo(own.messageId))
        assertEquals(listOf(MessageDelivery(roomId, own.messageId, remoteAccount)), updates)
    }

    @Test
    fun pushAck_forSomeoneElsesMessage_orFromOwnAccount_isIgnored() = runTest(UnconfinedTestDispatcher()) {
        val updates = started()
        val theirs = message(remoteAccount)
        val own = message(localAccount)

        carrier.deliveries.emit(MessageAck(theirs.messageId, AccountId("third")))
        carrier.deliveries.emit(MessageAck(own.messageId, localAccount))

        assertTrue(updates.isEmpty())
    }

    @Test
    fun pingFrontier_descendingFromOwnMessages_marksThemDelivered() = runTest(UnconfinedTestDispatcher()) {
        val updates = started()
        val first = message(localAccount)
        val second = message(localAccount, prevIds = listOf(first.messageId))
        val reply = message(remoteAccount, prevIds = listOf(second.messageId))
        val unseen = message(localAccount, prevIds = listOf(second.messageId))

        // The remote's tip is its reply: it holds everything below it, not the sibling it never saw.
        carrier.frontiers.emit(PingFrontiers(remoteAccount, listOf(roomId to listOf(reply.messageId))))

        assertEquals(setOf(first.messageId, second.messageId), updates.map { it.messageId }.toSet())
        assertTrue(tracker.deliveredTo(unseen.messageId).isEmpty())
    }
}
