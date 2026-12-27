package org.yapyap.gui.state

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FriendRequestNotifierTextTest {

    private fun TestScope.fixture() = FriendRequestFixture(this).also { it.start() }

    private suspend fun FriendRequestFixture.nextNotification() = awaitSignal { sink.next.receive() }

    @Test
    fun request_arrivingWhileRunning_notifiesWithTheRequesterAndItsDm() = runTest {
        val f = fixture()
        f.receive(f.alice to 10)
        val shown = f.nextNotification()
        assertEquals(f.dm, shown.roomId)
        assertTrue("Alice" in shown.content.body, shown.content.body)
        assertEquals(1, f.sound.plays)
    }

    @Test
    fun request_alreadyListed_isNotNotifiedAgainWhenAnotherArrives() = runTest {
        val f = fixture()
        f.receive(f.alice to 10)
        f.nextNotification()
        f.receive(f.alice to 10, f.bob to 20)
        // Alice comes first in the list: notified again, it would be asked for and shown before Bob.
        assertTrue("Bob" in f.nextNotification().content.body)
        assertEquals(listOf(f.alice, f.bob), f.roomsAsked)
    }
}
